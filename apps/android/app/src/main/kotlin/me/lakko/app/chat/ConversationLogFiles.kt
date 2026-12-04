// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.chat

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

/**
 * The message log of one account, stored one sealed file per conversation
 * (`docs/ux/storage.md` section 8, ADR-0064 amendment of 2026-12-03 item 2).
 *
 * Before this the log was one sealed blob per account, read and rewritten
 * whole on every change and read whole by the background decrypt on every
 * push wake. Here a change to one conversation writes that conversation's
 * file (and the small index), and a wake reads one file.
 *
 * ## Layout (under the store's root, `noBackupFilesDir/lakko-message-logs/`)
 *
 * ```text
 *   <account>.bin               the old whole-account file (converted, then deleted)
 *   <account>/c/<group hex>.bin  one sealed [ConversationLogFile] per conversation
 *   <account>/index.bin          sealed [ConversationLogIndex]: a summary per conversation
 * ```
 *
 * `<account>` is the account id with `/` replaced (the old file's naming).
 *
 * ## What is authoritative
 *
 * The conversation files are. Each carries its own group id, so [readAll]
 * lists the directory and needs no index: a write interrupted between a
 * conversation file and the index loses nothing. The index is a cache of
 * what each file holds (a digest, used to skip writing an unchanged
 * conversation, and the few numbers a list row needs); when it is missing or
 * unreadable every file is written on the next [putAll] and [summaries]
 * rebuilds it from the files.
 *
 * ## The conversion of the old file
 *
 * [convertLegacy] splits the old whole-account file into conversation files,
 * reads every one back, and only then deletes the old file. A conversation
 * that already has a file keeps it (that file was written by this code after
 * the old file, so it is newer). Interrupted at any point it is simply run
 * again; run twice it does nothing. Until it has run, [readAll] and [readOne]
 * also read the old file, so no conversation disappears in the window.
 *
 * Not thread-safe by itself: [MessageLogStore] serialises every call on one
 * instance, except [readOne], which only reads files that are replaced by
 * rename.
 */
internal class ConversationLogFiles(
    root: File,
    accountIdB64: String,
    private val sealer: LogSealer,
) {
    private val safe = accountIdB64.replace("/", "_")
    internal val legacyFile: File = File(root, "$safe.bin")
    internal val accountDir: File = File(root, safe)
    internal val conversationDir: File = File(accountDir, CONVERSATION_DIR)
    internal val indexFile: File = File(accountDir, INDEX_FILE)

    /** The index as last read or written; `null` until then, or when it
     *  could not be read. */
    private var index: ConversationLogIndex? = null

    // ---------------------------------------------------------------
    // Reads
    // ---------------------------------------------------------------

    /**
     * Every conversation of the account: the conversation files, and, while
     * the old file has not been converted, the old file's conversations that
     * have no file yet. `null` when the account has no log at all (or only
     * an old file that cannot be read), as the old store answered.
     */
    fun readAll(): MessageLogPayload? {
        val files = conversationDir.listFiles { f -> f.isFile && f.name.endsWith(FILE_SUFFIX) }
        val groups = LinkedHashMap<String, PersistedGroup>()
        for (file in files.orEmpty().sortedBy { it.name }) {
            val stored = readConversationFile(file) ?: continue
            groups[stored.groupIdHex] = stored.group
        }
        val legacy = if (legacyFile.exists()) readLegacy() else null
        if (legacy is LegacyRead.Opened) {
            val held = groups.keys.mapTo(HashSet()) { it.lowercase() }
            for ((hex, group) in legacy.payload.groups) {
                if (hex.lowercase() !in held) groups[hex] = group
            }
        }
        if (groups.isEmpty() && files == null && legacy !is LegacyRead.Opened && !indexFile.exists()) return null
        return MessageLogPayload(groups = groups)
    }

    /**
     * One conversation, reading its file only; while the old file has not
     * been converted and the conversation has no file, the old file.
     * Writes nothing (the background decrypt's read, C-59).
     */
    fun readOne(groupIdHex: String): PersistedGroup? {
        val file = conversationFile(groupIdHex)
        if (file.exists()) return readConversationFile(file)?.group
        if (legacyFile.exists()) {
            val legacy = readLegacy()
            if (legacy is LegacyRead.Opened) return legacy.payload.groupFor(groupIdHex)
        }
        // A conversion may have just moved it out of the old file.
        return if (file.exists()) readConversationFile(file)?.group else null
    }

    /**
     * What a conversation list row needs, per conversation, without opening
     * the conversation files: the index. Rebuilt from the files (in memory;
     * the next write stores it) when it is missing or unreadable.
     */
    fun summaries(): Map<String, ConversationSummary> {
        val loaded = loadIndex()
        if (loaded != null) return loaded.conversations
        val rebuilt = LinkedHashMap<String, ConversationSummary>()
        for (file in conversationDir.listFiles { f -> f.isFile && f.name.endsWith(FILE_SUFFIX) }.orEmpty()) {
            val plaintext = openFile(file) ?: continue
            val stored = decodeConversation(plaintext) ?: continue
            rebuilt[stored.groupIdHex] = summaryOf(file.name, stored.group, digestOf(plaintext))
        }
        return rebuilt
    }

    // ---------------------------------------------------------------
    // Writes
    // ---------------------------------------------------------------

    /**
     * Make the log exactly [groups] (the old store's whole-log write): write
     * the file of each conversation whose content changed, delete the files
     * of conversations not in [groups], then the index. The old file is not
     * touched; only [convertLegacy] removes it. `false` when a file could not
     * be written (the next write tries again).
     */
    fun putAll(groups: Map<String, PersistedGroup>): PutResult {
        val previous = loadIndex()?.conversations.orEmpty()
        val next = LinkedHashMap<String, ConversationSummary>()
        var ok = true
        var written = 0
        var cursorOnly = 0
        var deleted = 0
        for ((hex, group) in groups) {
            val name = fileNameOf(hex)
            val plaintext = encodeConversation(hex, group)
            val digest = digestOf(plaintext)
            val prior = previous[hex]
            val file = File(conversationDir, name)
            val summary = summaryOf(name, group, digest)
            if (prior == null || prior.digest != digest || prior.file != name || !file.exists()) {
                if (!writeSealed(file, plaintext)) {
                    ok = false
                    // Keep what the index said about the file still on disk.
                    prior?.let { next[hex] = it }
                    continue
                }
                written++
                if (prior != null && prior.copy(cursor = summary.cursor, digest = summary.digest) == summary) {
                    cursorOnly++
                }
            }
            next[hex] = summary
        }
        val keep = groups.keys.mapTo(HashSet()) { fileNameOf(it) }
        for (file in conversationDir.listFiles { f -> f.isFile && f.name.endsWith(FILE_SUFFIX) }.orEmpty()) {
            if (file.name !in keep) {
                if (file.delete()) deleted++ else ok = false
            }
        }
        if (previous != next || !indexFile.exists()) {
            if (!writeIndex(ConversationLogIndex(conversations = next))) ok = false
        }
        return PutResult(ok = ok, total = groups.size, written = written, cursorOnly = cursorOnly, deleted = deleted)
    }

    /** What [putAll] did, in counts (for a log line with no identifiers). */
    data class PutResult(
        val ok: Boolean,
        val total: Int,
        val written: Int,
        /** Of [written], the conversations whose only visible change is the
         *  journal cursor (the messages, counts and newest row unchanged). */
        val cursorOnly: Int,
        val deleted: Int,
    )

    /**
     * Drop one conversation: its file and its index entry. `false` when it
     * had no file. The old file is converted first by the caller, so a
     * conversation still only in it does not come back.
     */
    fun deleteOne(groupIdHex: String): Boolean {
        val file = conversationFile(groupIdHex)
        val existed = file.exists()
        if (existed) file.delete()
        val current = loadIndex()
        if (current != null) {
            val kept = current.conversations.filterKeys { !it.equals(groupIdHex, ignoreCase = true) }
            if (kept.size != current.conversations.size) writeIndex(ConversationLogIndex(conversations = kept))
        }
        return existed
    }

    /** Erase the account's log: the old file and every conversation file. */
    fun deleteAll() {
        legacyFile.delete()
        accountDir.deleteRecursively()
        index = null
    }

    /**
     * Split the old whole-account file into conversation files. Idempotent
     * and safe to interrupt; see the class comment.
     */
    fun convertLegacy(): LegacyConversion {
        if (!legacyFile.exists()) return LegacyConversion.NOTHING
        val legacy = when (val read = readLegacy()) {
            is LegacyRead.Opened -> read.payload
            // The old file can never be opened (its key is gone, or it is not
            // a log): the old store overwrote such a file at its next write.
            LegacyRead.Unreadable -> {
                legacyFile.delete()
                return LegacyConversion.DROPPED_UNREADABLE
            }
            LegacyRead.Unavailable -> return LegacyConversion.KEPT
        }
        val previous = loadIndex()?.conversations.orEmpty()
        val next = LinkedHashMap(previous)
        val written = LinkedHashMap<String, PersistedGroup>()
        val existing = HashSet<String>()
        for ((hex, group) in legacy.groups) {
            val name = fileNameOf(hex)
            val file = File(conversationDir, name)
            // A file written by this code after the old one is newer.
            if (file.exists()) {
                existing += hex
                continue
            }
            val plaintext = encodeConversation(hex, group)
            if (!writeSealed(file, plaintext)) return LegacyConversion.KEPT
            written[hex] = group
            next[hex] = summaryOf(name, group, digestOf(plaintext))
        }
        if (next != previous && !writeIndex(ConversationLogIndex(conversations = next))) {
            return LegacyConversion.KEPT
        }
        // Verify: every conversation of the old file now opens from its own
        // file, and the ones written now hold exactly what the old file did.
        for ((hex, group) in written) {
            val back = readConversationFile(File(conversationDir, fileNameOf(hex)))
            if (back == null || back.group != group) return LegacyConversion.KEPT
        }
        for (hex in existing) {
            if (readConversationFile(File(conversationDir, fileNameOf(hex))) == null) return LegacyConversion.KEPT
        }
        if (!legacyFile.delete() && legacyFile.exists()) return LegacyConversion.KEPT
        return LegacyConversion.CONVERTED
    }

    // ---------------------------------------------------------------
    // Internal
    // ---------------------------------------------------------------

    private fun conversationFile(groupIdHex: String): File = File(conversationDir, fileNameOf(groupIdHex))

    private fun readConversationFile(file: File): ConversationLogFile? {
        val plaintext = openFile(file) ?: return null
        return decodeConversation(plaintext)
    }

    private fun openFile(file: File): ByteArray? {
        val blob = try {
            file.readBytes()
        } catch (_: Throwable) {
            return null
        }
        return try {
            sealer.open(blob)
        } catch (_: Throwable) {
            null
        }
    }

    private fun readLegacy(): LegacyRead {
        val blob = try {
            legacyFile.readBytes()
        } catch (_: Throwable) {
            return LegacyRead.Unavailable
        }
        val plaintext = try {
            sealer.open(blob)
        } catch (e: LogOpenException) {
            return if (e.permanent) LegacyRead.Unreadable else LegacyRead.Unavailable
        } catch (_: Throwable) {
            return LegacyRead.Unavailable
        }
        val payload = MessageLogStore.decodeLogPayload(String(plaintext, Charsets.UTF_8))
            ?: return LegacyRead.Unreadable
        return LegacyRead.Opened(payload)
    }

    private fun loadIndex(): ConversationLogIndex? {
        index?.let { return it }
        if (!indexFile.exists()) return null
        val plaintext = openFile(indexFile) ?: return null
        val decoded = try {
            messageLogJson.decodeFromString(ConversationLogIndex.serializer(), String(plaintext, Charsets.UTF_8))
        } catch (_: Throwable) {
            null
        }
        index = decoded
        return decoded
    }

    private fun writeIndex(next: ConversationLogIndex): Boolean {
        val plaintext = messageLogJson.encodeToString(ConversationLogIndex.serializer(), next)
            .toByteArray(Charsets.UTF_8)
        val ok = writeSealed(indexFile, plaintext)
        // Written or not, the next read goes to the disk.
        index = if (ok) next else null
        return ok
    }

    /** Seal [plaintext] and put it at [file] by a rename, so a reader sees
     *  the old content or the new, never part of one. */
    private fun writeSealed(file: File, plaintext: ByteArray): Boolean {
        val sealed = try {
            sealer.seal(plaintext)
        } catch (_: Throwable) {
            return false
        }
        val dir = file.parentFile ?: return false
        if (!dir.exists() && !dir.mkdirs() && !dir.exists()) return false
        val tmp = File(dir, file.name + TMP_SUFFIX)
        return try {
            tmp.writeBytes(sealed)
            if (!tmp.renameTo(file)) {
                tmp.delete()
                false
            } else {
                true
            }
        } catch (_: Throwable) {
            tmp.delete()
            false
        }
    }

    private sealed interface LegacyRead {
        data class Opened(val payload: MessageLogPayload) : LegacyRead

        /** Will never open: wrong key, or not a log. */
        data object Unreadable : LegacyRead

        /** Could not be read now (storage or key store error); try again. */
        data object Unavailable : LegacyRead
    }

    internal companion object {
        const val CONVERSATION_DIR: String = "c"
        const val INDEX_FILE: String = "index.bin"
        const val FILE_SUFFIX: String = ".bin"
        const val TMP_SUFFIX: String = ".tmp"
        private val HEX = Regex("^[0-9a-fA-F]{1,256}$")

        /** The file of a conversation: its group id hex, lower case; any
         *  other key (none is expected) by its digest. */
        fun fileNameOf(groupIdHex: String): String =
            if (HEX.matches(groupIdHex)) {
                groupIdHex.lowercase() + FILE_SUFFIX
            } else {
                "x" + hexOf(sha256(groupIdHex.toByteArray(Charsets.UTF_8))) + FILE_SUFFIX
            }

        fun encodeConversation(groupIdHex: String, group: PersistedGroup): ByteArray =
            messageLogJson.encodeToString(
                ConversationLogFile.serializer(),
                ConversationLogFile(groupIdHex = groupIdHex, group = group),
            ).toByteArray(Charsets.UTF_8)

        fun decodeConversation(plaintext: ByteArray): ConversationLogFile? =
            try {
                messageLogJson.decodeFromString(ConversationLogFile.serializer(), String(plaintext, Charsets.UTF_8))
            } catch (_: Throwable) {
                null
            }

        fun digestOf(plaintext: ByteArray): String = hexOf(sha256(plaintext))

        fun summaryOf(fileName: String, group: PersistedGroup, digest: String): ConversationSummary {
            val newest = group.messages.lastOrNull()
            return ConversationSummary(
                file = fileName,
                digest = digest,
                cursor = group.cursor,
                messageCount = group.messages.size,
                newestMessageId = group.messages.maxOfOrNull { it.messageId }?.takeIf { it > 0L },
                newestCreatedAt = newest?.createdAt,
                savedThroughMessageId = group.savedThroughMessageId,
            )
        }

        private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

        private fun hexOf(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
    }
}

/** The conversation of [groupIdHex] in this log, matched without case. */
internal fun MessageLogPayload.groupFor(groupIdHex: String): PersistedGroup? =
    groups[groupIdHex] ?: groups.entries.firstOrNull { it.key.equals(groupIdHex, ignoreCase = true) }?.value

/** Seals and opens the bytes of one log file. */
internal interface LogSealer {
    fun seal(plaintext: ByteArray): ByteArray

    /** Throws [LogOpenException] when the bytes do not open. */
    fun open(blob: ByteArray): ByteArray
}

/** A file that did not open; [permanent] when it never will (wrong key,
 *  damaged bytes), not when the key store or storage failed for now. */
internal class LogOpenException(val permanent: Boolean, cause: Throwable? = null) : Exception(cause)

/** What [ConversationLogFiles.convertLegacy] did. */
internal enum class LegacyConversion {
    /** There was no old file. */
    NOTHING,

    /** Split, verified, old file deleted. */
    CONVERTED,

    /** Not done now (a read, write or check failed); the old file stays and
     *  the next call tries again. */
    KEPT,

    /** The old file can never be opened and was deleted. */
    DROPPED_UNREADABLE,
}

/** One conversation file: the conversation's group id and its log. */
@Serializable
public data class ConversationLogFile(
    val version: Int = 1,
    val groupIdHex: String,
    val group: PersistedGroup,
)

/**
 * The index entry of one conversation: what its file holds, so a write can
 * skip an unchanged conversation and a list row can be drawn without opening
 * the file.
 */
@Serializable
public data class ConversationSummary(
    /** The conversation file's name under `c/`. */
    val file: String,
    /** SHA-256 (hex) of the file's plaintext. */
    val digest: String,
    val cursor: Long,
    val messageCount: Int,
    /** The highest server message id held, `null` when none. */
    val newestMessageId: Long?,
    /** The time of the last row held, `null` when there is none. */
    val newestCreatedAt: String?,
    /** [PersistedGroup.savedThroughMessageId]; `null` until saving is built. */
    val savedThroughMessageId: Long? = null,
)

/** The index of an account's conversation files. */
@Serializable
public data class ConversationLogIndex(
    val version: Int = 1,
    val conversations: Map<String, ConversationSummary>,
)

/** The JSON settings of every log file (see [MessageLogStore]'s comment on
 *  `ignoreUnknownKeys`). */
internal val messageLogJson: Json = Json {
    ignoreUnknownKeys = true
    prettyPrint = false
    explicitNulls = true
}
