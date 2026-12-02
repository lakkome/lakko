// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.export

import java.io.OutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.yield
import me.lakko.app.export.ExportModel.Part
import uniffi.lakko_ffi_uniffi.AttachmentRef
import uniffi.lakko_ffi_uniffi.ExportArchive
import uniffi.lakko_ffi_uniffi.ExportParts
import uniffi.lakko_ffi_uniffi.exportChatEntryStem
import uniffi.lakko_ffi_uniffi.exportReadme
import uniffi.lakko_ffi_uniffi.exportRenderChatHtml
import uniffi.lakko_ffi_uniffi.exportSafeFileName

/**
 * `docs/ux/settings.md` section 9 — what this device holds, as the export
 * reads it. Built by the composition root from the stores the app keeps;
 * nothing here touches a server except [accountJson] and [fetchAttachment].
 */
public interface DataExportSource {
    /** One conversation, in the order the archive numbers them. */
    public data class Conversation(
        val id: String,
        val kind: ExportModel.ChatKind,
        val title: String,
        val rows: List<ExportModel.SourceMessage>,
        /** The attachment refs of each row, aligned with [rows]. */
        val refs: List<List<AttachmentRef>>,
    )

    /** `GET /account/export`, as the text of `account.json`. */
    public suspend fun accountJson(): String
    public fun ownName(): String
    public fun username(): String?
    /** The profile photo as this device holds it, `null` when it holds none. */
    public suspend fun photo(): ByteArray?
    public fun contacts(): List<ExportModel.Contact>
    public fun settings(): ExportModel.Settings
    public fun conversations(): List<Conversation>
    /** The display name of an author key. */
    public fun authorName(keyB64: String?): String
    /** A file's plaintext; `null` when the server answers that it is gone. */
    public suspend fun fetchAttachment(ref: AttachmentRef): ByteArray?
    public fun appVersion(): String
}

/** The ZIP writer the runner drives: the core's [ExportArchive] in the app. */
public interface ExportSink {
    public fun beginEntry(path: String, modifiedUnixMs: Long): ByteArray
    public fun update(chunk: ByteArray)
    public fun endEntry(): ByteArray
    public fun finish(): ByteArray
}

/** [ExportSink] over the core's streaming writer. */
public class CoreExportSink : ExportSink, AutoCloseable {
    private val archive = ExportArchive()
    override fun beginEntry(path: String, modifiedUnixMs: Long): ByteArray = archive.beginEntry(path, modifiedUnixMs)
    override fun update(chunk: ByteArray) {
        archive.update(chunk)
    }
    override fun endEntry(): ByteArray = archive.endEntry()
    override fun finish(): ByteArray = archive.finish()
    override fun close() {
        archive.close()
    }
}

/** The sizes the export page shows, worked out on the device (spec 9.1). */
public data class DataExportSizes(val bytes: Map<Part, Long>) {
    public fun total(parts: Set<Part>): Long = parts.sumOf { bytes[it] ?: 0L }

    public companion object {
        /**
         * Each part's size: the JSON (and for chats the readable pages) as
         * they would be written, the photo as held, and for media the sizes
         * the stored attachment refs name. Files the server has deleted are
         * only known while exporting, so they are counted here.
         */
        public suspend fun estimate(
            source: DataExportSource,
            renderHtml: (String, Int) -> String = { json, n -> exportRenderChatHtml(json, n.toUInt(), false) },
        ): DataExportSizes {
            val profile = ExportModel.encodeProfile(ExportModel.Profile(source.ownName(), source.username())).length +
                (source.photo()?.size ?: 0)
            val contacts = ExportModel.encodeContacts(ExportModel.Contacts(source.contacts())).length
            val settings = ExportModel.encodeSettings(source.settings()).length
            var chats = 0L
            var media = 0L
            source.conversations().forEachIndexed { i, c ->
                currentCoroutineContext().ensureActive()
                val messages = ExportModel.messages(c.rows, source.ownName(), source::authorName)
                val json = ExportModel.encodeChat(ExportModel.Chat(c.title, c.kind, messages))
                chats += json.toByteArray().size
                chats += runCatching { renderHtml(json, i + 1).toByteArray().size.toLong() }.getOrDefault(0L)
                for (row in c.rows) if (ExportModel.isExported(row)) media += row.attachments.sumOf { it.size }
            }
            return DataExportSizes(
                mapOf(
                    Part.PROFILE to profile.toLong(),
                    Part.CONTACTS to contacts.toLong(),
                    Part.CHATS to chats,
                    Part.MEDIA to media,
                    Part.SETTINGS to settings.toLong(),
                ),
            )
        }
    }
}

/** What the runner reports while it writes. */
public sealed interface ExportStep {
    public data object Preparing : ExportStep
    /** A part's own file (profile, contacts, settings). */
    public data class PartFile(val part: Part) : ExportStep
    public data class Chats(val done: Int, val total: Int) : ExportStep
    public data class Files(val done: Int, val total: Int) : ExportStep
}

/**
 * Writes the archive (spec 9.3) to [out] through [sink], in order, streaming:
 * every byte the sink returns and every chunk of an entry goes to [out] as it
 * is made. Cancellation is checked between entries and between chunks.
 * Returns the number of bytes written.
 */
public class DataExportWriter(
    private val source: DataExportSource,
    private val sink: ExportSink,
    private val out: OutputStream,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val readme: (String, String, ExportParts) -> String = ::exportReadme,
    private val stem: (Int, String) -> String = { n, title -> exportChatEntryStem(n.toUInt(), title) },
    private val renderHtml: (String, Int, Boolean) -> String = { json, n, media ->
        exportRenderChatHtml(json, n.toUInt(), media)
    },
    private val safeName: (String) -> String = { exportSafeFileName(it, 80u) },
) {
    private var written = 0L

    private fun put(bytes: ByteArray) {
        out.write(bytes)
        written += bytes.size
    }

    private suspend fun entry(path: String, data: ByteArray, now: Long) {
        currentCoroutineContext().ensureActive()
        put(sink.beginEntry(path, now))
        var offset = 0
        while (offset < data.size) {
            currentCoroutineContext().ensureActive()
            val end = minOf(data.size, offset + CHUNK)
            val chunk = data.copyOfRange(offset, end)
            sink.update(chunk)
            put(chunk)
            offset = end
        }
        put(sink.endEntry())
    }

    private suspend fun entry(path: String, text: String, now: Long) = entry(path, text.toByteArray(Charsets.UTF_8), now)

    public suspend fun write(parts: Set<Part>, step: (ExportStep) -> Unit): Long {
        val now = nowMs()
        step(ExportStep.Preparing)
        val exportParts = ExportParts(
            profile = Part.PROFILE in parts,
            contacts = Part.CONTACTS in parts,
            chats = Part.CHATS in parts,
            media = Part.MEDIA in parts,
            settings = Part.SETTINGS in parts,
        )
        entry("README.txt", readme(ExportModel.isoUtc(now), source.appVersion(), exportParts), now)
        // Always in the file (spec 9.1).
        entry("account.json", source.accountJson(), now)

        if (Part.PROFILE in parts) {
            step(ExportStep.PartFile(Part.PROFILE))
            val photo = source.photo()
            val profile = ExportModel.Profile(
                name = source.ownName(),
                username = source.username()?.takeIf { it.isNotEmpty() },
                photo = if (photo == null) null else "profile/photo.jpg",
            )
            entry("profile.json", ExportModel.encodeProfile(profile), now)
            if (photo != null) entry("profile/photo.jpg", photo, now)
        }
        if (Part.CONTACTS in parts) {
            step(ExportStep.PartFile(Part.CONTACTS))
            entry("contacts.json", ExportModel.encodeContacts(ExportModel.Contacts(source.contacts())), now)
        }
        if (Part.SETTINGS in parts) {
            step(ExportStep.PartFile(Part.SETTINGS))
            entry("settings.json", ExportModel.encodeSettings(source.settings()), now)
        }
        if (Part.CHATS in parts || Part.MEDIA in parts) writeChats(parts, now, step)
        currentCoroutineContext().ensureActive()
        put(sink.finish())
        out.flush()
        return written
    }

    private suspend fun writeChats(parts: Set<Part>, now: Long, step: (ExportStep) -> Unit) {
        val conversations = source.conversations()
        val withMedia = Part.MEDIA in parts
        val withChats = Part.CHATS in parts
        val totalFiles = if (withMedia) {
            conversations.sumOf { c ->
                c.rows.indices.filter { ExportModel.isExported(c.rows[it]) }.sumOf { c.refs.getOrNull(it).orEmpty().size }
            }
        } else {
            0
        }
        var filesDone = 0
        val index = mutableListOf<ExportModel.IndexEntry>()
        val ownName = source.ownName()
        conversations.forEachIndexed { i, c ->
            currentCoroutineContext().ensureActive()
            val n = i + 1
            val writtenFiles = HashMap<String, String>()
            val gone = HashSet<String>()
            val usedNames = HashSet<String>()
            if (withMedia) {
                c.rows.forEachIndexed { r, row ->
                    if (!ExportModel.isExported(row)) return@forEachIndexed
                    c.refs.getOrNull(r).orEmpty().forEachIndexed { j, ref ->
                        currentCoroutineContext().ensureActive()
                        filesDone += 1
                        step(ExportStep.Files(filesDone, totalFiles))
                        val key = "$r:$j"
                        val bytes = source.fetchAttachment(ref)
                        if (bytes == null) {
                            gone += key
                        } else {
                            // Two segments may reuse a message id: keep names apart.
                            var name = ExportModel.mediaFileName(row.id, j, ref.name, safeName)
                            var k = 2
                            while (!usedNames.add(name)) name = "${k++}-" + ExportModel.mediaFileName(row.id, j, ref.name, safeName)
                            entry("media/$n/$name", bytes, now)
                            writtenFiles[key] = name
                        }
                    }
                }
            }
            if (!withChats) return@forEachIndexed
            step(ExportStep.Chats(n, conversations.size))
            val messages = ExportModel.messages(
                c.rows,
                ownName,
                source::authorName,
                attachmentFile = { id, j -> writtenFiles["$id:$j"] },
                attachmentGone = { id, j -> "$id:$j" in gone },
            )
            val json = ExportModel.encodeChat(ExportModel.Chat(c.title, c.kind, messages))
            val s = stem(n, c.title)
            entry("chats/$s.json", json, now)
            entry("chats/$s.html", renderHtml(json, n, withMedia), now)
            index += ExportModel.IndexEntry(n, c.id, c.kind, c.title, "chats/$s.json", "chats/$s.html")
            yield()
        }
        if (withChats) entry("chats/index.json", ExportModel.encodeIndex(ExportModel.Index(index)), now)
    }

    private companion object {
        const val CHUNK = 64 * 1024
    }
}
