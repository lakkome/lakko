// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.chat

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.serialization.Serializable
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Persistent plaintext-message log on Android (Phase 2a3f1).
 *
 * Mirror of:
 *
 *   * `apps/ios/Lakko/Chat/MessageLogStore.swift`
 *   * `apps/web/src/chat/message-log-store.ts`
 *
 * Persists the per-account `{ groupIdHex -> (cursor, messages) }`
 * map the in-memory [ChatRepository] keeps in
 * [GroupRecord]. Without this layer the timeline vanishes on
 * every app launch — MLS state survives via
 * [IdentitySnapshotStore] but cannot decrypt already-consumed
 * wire bytes (forward secrecy intentionally wipes chain keys).
 *
 * ## Threat model
 *
 * The stored bytes ARE plaintext messages — text + attachment
 * refs. Wrapped under a Keystore-resident AES-256-GCM key with
 * the same posture as [me.lakko.app.devices.DeviceGroupSnapshotStore]:
 *
 *   * dedicated alias [WRAP_KEY_ALIAS], versioned so a future
 *     rotation has somewhere to go;
 *   * `noBackupFilesDir` so a Google-cloud-backup auto-restore
 *     does NOT carry the timeline across devices.
 *
 * ## On-disk layout (`docs/ux/storage.md` section 8, 2026-12-03)
 *
 * One sealed file per conversation and a small sealed index per account,
 * so a change to one conversation writes one file and the background
 * decrypt reads one file; see [ConversationLogFiles] for the layout, the
 * index and the one-time conversion of the old whole-account file. Every
 * file is `12-byte IV | ciphertext | 16-byte tag` under the same key.
 *
 * The conversion runs at the first [getLog] / [putLog] /
 * [deleteGroupFromLog] of an account under the store gate; the background
 * read ([getGroup]) never converts and reads either layout.
 */
public object MessageLogStore {

    /** Keystore alias for the wrap key. Versioned so a future
     *  rotation has somewhere to go. Distinct from the
     *  MLS-snapshot wrap key + the DeviceGroup-snapshot wrap
     *  key — every store gets its own alias for the same
     *  rotational-independence reason. */
    public const val WRAP_KEY_ALIAS: String = "me.lakko.message-log-wrap.v1"

    /** Subdirectory under the app's no-backup files dir where
     *  per-account message logs live. */
    private const val ENVELOPE_DIR = "lakko-message-logs"

    /** One [ConversationLogFiles] per account, so its index cache is shared
     *  by every caller; every call on one is made under its monitor. */
    private val accounts = HashMap<String, ConversationLogFiles>()

    /** The sealer of every log file: the Keystore wrap key. Tests on the
     *  host JVM (no Android Keystore) put a fake here and call
     *  [resetForTest]. */
    internal var sealer: LogSealer = KeystoreLogSealer

    /** Forget every account instance (and its index cache). Tests only. */
    internal fun resetForTest() {
        synchronized(accounts) { accounts.clear() }
    }

    private fun filesFor(context: Context, accountIdB64: String): ConversationLogFiles =
        synchronized(accounts) {
            val key = me.lakko.app.account.AccountStoreGate.key(accountIdB64)
            accounts.getOrPut(key) {
                val root = File(context.noBackupFilesDir, ENVELOPE_DIR)
                if (!root.exists()) root.mkdirs()
                ConversationLogFiles(root, accountIdB64, sealer)
            }
        }

    /**
     * The one-time conversion of the old whole-account file, under the
     * store gate (a write: refused once the account's session ended).
     * Call holding the instance's monitor.
     */
    private fun convertIfNeeded(files: ConversationLogFiles, accountIdB64: String) {
        if (!files.legacyFile.exists()) return
        val outcome = me.lakko.app.account.AccountStoreGate.write(accountIdB64) { files.convertLegacy() }
        when (outcome) {
            null, LegacyConversion.NOTHING, LegacyConversion.CONVERTED -> Unit
            LegacyConversion.KEPT ->
                android.util.Log.w("MessageLogStore", "message log conversion not done; retried at the next open")
            LegacyConversion.DROPPED_UNREADABLE ->
                android.util.Log.w("MessageLogStore", "old message log could not be opened and was removed")
        }
    }

    /**
     * Make [accountIdB64]'s log exactly [payload]: the file of each
     * conversation that changed is written, the files of conversations not
     * in it are deleted. Best-effort — Keystore / FS failures surface as
     * `false` so the caller doesn't crash the mutation flow.
     */
    public fun putLog(
        context: Context,
        accountIdB64: String,
        payload: MessageLogPayload,
    ): Boolean {
        val files = filesFor(context, accountIdB64)
        return synchronized(files) {
            convertIfNeeded(files, accountIdB64)
            // `false` as well when the account's session has ended: nothing is
            // written back for it (see [me.lakko.app.account.AccountStoreGate]).
            val result = me.lakko.app.account.AccountStoreGate.write(accountIdB64) {
                files.putAll(payload.groups)
            } ?: return@synchronized false
            if (result.written > 0 || result.deleted > 0) {
                android.util.Log.d(
                    "MessageLogStore",
                    "message log write: ${result.written} of ${result.total} conversations " +
                        "(${result.cursorOnly} cursor only), ${result.deleted} removed",
                )
            }
            result.ok
        }
    }

    /**
     * Read the whole log for [accountIdB64] (every conversation file).
     * Returns `null` when no log is on disk for this account. A
     * conversation file that does not open (Keystore access denied, wrap
     * key rotated, damaged bytes) is left out — the caller starts that
     * timeline empty and re-bootstraps from the DS journal cursor.
     */
    public fun getLog(context: Context, accountIdB64: String): MessageLogPayload? {
        val files = filesFor(context, accountIdB64)
        return synchronized(files) {
            convertIfNeeded(files, accountIdB64)
            files.readAll()
        }
    }

    /**
     * One conversation of [accountIdB64]'s log, reading that conversation's
     * file only (or, before the conversion ran, the old whole-account file).
     * Writes nothing: this is the background decrypt's read (C-59), and it
     * takes no lock, since every file is replaced by a rename.
     */
    public fun getGroup(context: Context, accountIdB64: String, groupIdHex: String): PersistedGroup? =
        try {
            filesFor(context, accountIdB64).readOne(groupIdHex)
        } catch (_: Throwable) {
            null
        }

    /** [getGroup] as a one-conversation [MessageLogPayload], for the readers
     *  written against the whole log. */
    public fun getGroupLog(context: Context, accountIdB64: String, groupIdHex: String): MessageLogPayload? =
        getGroup(context, accountIdB64, groupIdHex)?.let { MessageLogPayload(groups = mapOf(groupIdHex to it)) }

    /** What a list row needs per conversation, without opening the
     *  conversation files ([ConversationSummary]). */
    public fun summaries(context: Context, accountIdB64: String): Map<String, ConversationSummary> {
        val files = filesFor(context, accountIdB64)
        return synchronized(files) {
            convertIfNeeded(files, accountIdB64)
            files.summaries()
        }
    }

    /**
     * The pure JSON half of the old whole-account read: `null` on anything
     * that will not decode.
     *
     * What it pins is the retired-key behaviour of [messageLogJson]: an
     * envelope written by the pre-fix build carries `authorLeaf` /
     * `reactorLeaf`, and this must still hand back the transcript rather
     * than `null`. ADR-0023 persisted the author's MLS LEAF and each
     * reaction's reactor leaf; both are gone (a leaf is a position, so a
     * stored one names a different member after the next commit), and
     * `ignoreUnknownKeys = true` is what makes "do not migrate, do not wipe"
     * true: such a row decodes with [PersistedMessage.authorKeyB64] absent,
     * which reads as an unknown author and fails the edit/delete gate closed.
     */
    internal fun decodeLogPayload(plaintext: String): MessageLogPayload? =
        try {
            messageLogJson.decodeFromString(MessageLogPayload.serializer(), plaintext)
        } catch (_: Throwable) {
            null
        }

    /**
     * Erase the log for [accountIdB64] (the old file and every conversation
     * file). No-op when absent. Called from `forgetDevice`. The Keystore
     * wrap key is left intact — shared across accounts on the same device,
     * rotating it would invalidate every surviving log.
     */
    public fun deleteLog(context: Context, accountIdB64: String) {
        val files = filesFor(context, accountIdB64)
        synchronized(files) { files.deleteAll() }
        synchronized(accounts) { accounts.remove(me.lakko.app.account.AccountStoreGate.key(accountIdB64)) }
    }

    /**
     * ADR-0045 UX §6.2.4 — drop ONE group's transcript from this device:
     * its conversation file and index entry.
     *
     * Returns `false` when there was nothing to drop, so the caller can tell
     * "deleted" from "there was nothing there".
     *
     * **What this does NOT remove, stated because the confirmation copy
     * ([DELETE_CHAT_BODY]) is exact rather than sweeping:** the inactive MLS
     * group stays in the provider snapshot as inert bytes unless the caller
     * also deletes it.
     */
    public fun deleteGroupFromLog(
        context: Context,
        accountIdB64: String,
        groupIdHex: String,
    ): Boolean {
        val files = filesFor(context, accountIdB64)
        return synchronized(files) {
            convertIfNeeded(files, accountIdB64)
            me.lakko.app.account.AccountStoreGate.write(accountIdB64) { files.deleteOne(groupIdHex) } ?: false
        }
    }
}

/** Seals log files under the Keystore wrap key [MessageLogStore.WRAP_KEY_ALIAS]. */
internal object KeystoreLogSealer : LogSealer {
    private const val AES_GCM_NOPAD = "AES/GCM/NoPadding"
    private const val GCM_IV_LEN = 12
    private const val GCM_TAG_BITS = 128
    private const val AES_KEY_BITS = 256
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"

    override fun seal(plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(AES_GCM_NOPAD)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateWrapKey())
        val iv = cipher.iv
        check(iv.size == GCM_IV_LEN) { "unexpected GCM IV length from Keystore: ${iv.size}" }
        val ciphertext = cipher.doFinal(plaintext)
        val out = ByteArray(GCM_IV_LEN + ciphertext.size)
        System.arraycopy(iv, 0, out, 0, GCM_IV_LEN)
        System.arraycopy(ciphertext, 0, out, GCM_IV_LEN, ciphertext.size)
        return out
    }

    override fun open(blob: ByteArray): ByteArray {
        if (blob.size <= GCM_IV_LEN) throw LogOpenException(permanent = true)
        val key = try {
            getOrCreateWrapKey()
        } catch (e: Throwable) {
            throw LogOpenException(permanent = false, cause = e)
        }
        return try {
            val cipher = Cipher.getInstance(AES_GCM_NOPAD)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, blob, 0, GCM_IV_LEN))
            cipher.doFinal(blob, GCM_IV_LEN, blob.size - GCM_IV_LEN)
        } catch (e: javax.crypto.AEADBadTagException) {
            throw LogOpenException(permanent = true, cause = e)
        } catch (e: Throwable) {
            throw LogOpenException(permanent = false, cause = e)
        }
    }

    private fun getOrCreateWrapKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        ks.getKey(MessageLogStore.WRAP_KEY_ALIAS, null)?.let { existing ->
            return existing as SecretKey
        }
        val builder = KeyGenParameterSpec.Builder(
            MessageLogStore.WRAP_KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setKeySize(AES_KEY_BITS)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .setUserAuthenticationRequired(false)
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        kg.init(builder.build())
        return kg.generateKey()
    }
}

// =============================================================================
// JSON payload — mirror of the iOS PersistedMessage / PersistedAttachment shapes
// =============================================================================

@Serializable
public data class MessageLogPayload(
    val version: Int = 1,
    val groups: Map<String, PersistedGroup>,
)

@Serializable
public data class PersistedGroup(
    val cursor: Long,
    val messages: List<PersistedMessage>,
    /**
     * ADR-0063 section 5 — incoming message ids the feed kept fully on screen
     * above [feedSeenThrough]. Defaults to empty, so a log written before the
     * feed existed decodes unchanged. Every writer of the log must carry it
     * through (the history-bundle merge copies the slot for that reason).
     */
    val feedSeen: List<Long> = emptyList(),
    /** ADR-0063 section 5 — the feed's contiguous-seen watermark, `null`
     *  when the feed has marked nothing contiguous yet. */
    val feedSeenThrough: Long? = null,
    /**
     * `docs/ux/second-device.md` section 2, "History is not news": the highest
     * message id of this group the pairing history bundle carried. A row at
     * or below it is never unread on this device, whatever read position the
     * account's other devices hold. Local: it sends no read receipt and no
     * read cursor. `null` when no bundle brought this group. Every writer of
     * the log must carry it through.
     */
    val syncedThroughMessageId: Long? = null,
    /**
     * `docs/ux/storage.md` section 8 — the saved-history watermark: the
     * highest message id the conversation's vault is confirmed to hold with
     * every id below it. Nothing above it may be let go. `null` until saving
     * the history is built; nothing writes it yet.
     */
    val savedThroughMessageId: Long? = null,
)

/**
 * ADR-0045 UX §6.2.4 — the pure half of [MessageLogStore.deleteGroupFromLog].
 *
 * Kept separate from the IO so it is testable: the host suite has no Keystore
 * and no `Context`, so [MessageLogStore.deleteGroupFromLog] cannot be, and this
 * is where the rule that could actually be wrong lives.
 *
 * Returns `null` when [groupIdHex] was **absent**, so the caller can skip the
 * re-encrypt + write entirely. Never mutates its input.
 */
public fun withoutGroup(
    payload: MessageLogPayload,
    groupIdHex: String,
): MessageLogPayload? {
    if (!payload.groups.containsKey(groupIdHex)) return null
    return payload.copy(groups = payload.groups.filterKeys { it != groupIdHex })
}

@Serializable
public data class PersistedMessage(
    val messageId: Long,
    val direction: String,
    val text: String,
    val attachments: List<PersistedAttachment>,
    val createdAt: String,
    /**
     * ADR-0023 — the author's IDENTITY: their Ed25519 signature public key,
     * base64, resolved from the MLS sender leaf at receipt (see
     * `AuthorIdentity.kt`). `null` when the client could not resolve it, and
     * **absent entirely on a row written before this field existed** — both
     * read back as "unknown author", which fails the edit/delete gate closed.
     * That is the same posture every reloaded message had before authorship
     * was persisted; it never misattributes.
     *
     * This REPLACES the author leaf, which is not merely unhelpful here but
     * actively dangerous: persisting a leaf is what made the leaf-reuse
     * impersonation survive a restart on Android, for the whole retained
     * transcript. The retired key is skipped on decode, never round-tripped —
     * a stored leaf that still decoded cleanly is exactly what a later reader
     * would reach for.
     *
     * No secret is added to the envelope: the key is public, and already sits
     * in the MLS snapshot store beside it.
     */
    val authorKeyB64: String? = null,
    /** ADR-0023 — `true` once an edit op replaced the text. */
    val edited: Boolean = false,
    /** ADR-0023 — `true` once a delete op tombstoned the row. */
    val deleted: Boolean = false,
    /** ADR-0023 — accumulated reactions (held, after the fold). */
    val reactions: List<PersistedReaction> = emptyList(),
    /** reactions-and-emoji section 10 — the ops the held set folds from. */
    val reactionOps: List<PersistedReaction> = emptyList(),
    /**
     * `docs/ux/calls.md` section 6 — the finished call this row records, when it
     * records one.
     *
     * Nullable with a default, so a transcript written before call rows existed
     * decodes unchanged and a client that predates them skips the key (the
     * store already decodes with `ignoreUnknownKeys`). This is what makes a call
     * row survive a relaunch the way a message does: no new store, no
     * migration, the same encrypted per-account envelope.
     */
    val call: PersistedCall? = null,
    /**
     * ADR-0052 — the reply reference and quote this row carries, when it is a
     * reply. Nullable with a default: a row written before replies existed
     * reads back as an ordinary message, and the store already decodes with
     * `ignoreUnknownKeys`. The quote is stored as it was received, because a
     * quote is a snapshot the envelope carried, not something re-read from the
     * target on relaunch.
     */
    val reply: PersistedReply? = null,
    /**
     * ADR-0052 decision 2 — the forward attribution this row carries, when it
     * is a forward. Nullable with a default for the same reason as [reply]: a
     * row written before forwards existed reads back as an ordinary message.
     * The name is stored as it arrived — a snapshot, never re-resolved.
     */
    val forward: PersistedForward? = null,
    /**
     * ADR-0061 section 6 — the wire version of a chat envelope this build
     * could not read; the row's [text] is empty and the UI renders its own
     * catalog sentence. Nullable with a default like [reply].
     */
    val unsupportedVersion: Long? = null,
    /** ADR-0087 section 14 — the channel invitation card, standard base64;
     *  absent on every other row. */
    val channelInviteB64: String? = null,
    /** ADR-0082 — [ChatMessage.lastOpId]; absent on older rows (= 0). */
    val lastOpId: Long = 0,
    /**
     * `docs/ux/second-device.md` section 4 — the person keys a group's commit
     * row records as joined / left. Empty with a default: every row written
     * before this existed (and every commit that changed no people) reads
     * back with none, and such a commit row is not drawn.
     */
    val membershipJoined: List<String> = emptyList(),
    val membershipLeft: List<String> = emptyList(),
    /** ADR-0099 section 1 — the report evidence of a received row; absent on
     *  own rows, deleted rows and rows written before reporting existed. */
    val evidence: PersistedEvidence? = null,
    /** ADR-0092 — a content message's body and the ops it collected. */
    val content: PersistedContent? = null,
    /** ADR-0032 amendment of 2026-12-01 — [ChatMessage.callEndedLinkId];
     *  absent on every other row. */
    val callEndedLinkId: String? = null,
) {
    /** Explicit companion so the conversion helpers below can
     *  attach as `PersistedMessage.Companion.from(msg)`. */
    public companion object
}

/** ADR-0099 section 1 — a stored [me.lakko.app.moderation.MessageEvidence]. */
@Serializable
public data class PersistedEvidence(
    val verdict: String,
    val plaintextB64: String,
    val leafKeyB64: String,
    val bindingB64: String? = null,
)

/** ADR-0052 — a stored [ReplyRef]. */
@Serializable
public data class PersistedReply(
    val target: Long,
    val author: String? = null,
    val excerpt: String? = null,
)

/** ADR-0052 decision 2 — a stored [ForwardRef]. */
@Serializable
public data class PersistedForward(
    val author: String? = null,
    val originGroupIdHex: String? = null,
    val originMessageId: Long? = null,
)

/**
 * `docs/ux/calls.md` section 6 — a finished call as the transcript stores it.
 *
 * The row's TEXT is stored beside this in [PersistedMessage.text] and is what
 * renders if the marker ever fails to decode, so a future outcome name costs a
 * plain pill rather than a lost row.
 */
@Serializable
public data class PersistedCall(
    /** Lowercase name of a [me.lakko.app.calls.CallOutcome]. */
    val outcome: String,
    val video: Boolean = false,
    val durationSecs: Long? = null,
)

@Serializable
public data class PersistedReaction(
    /**
     * ADR-0023 — the reactor's signature key, base64. Nullable WITH A DEFAULT
     * so a row written before this field existed still decodes (its retired
     * `reactorLeaf` is skipped); such a reaction is DROPPED on restore rather
     * than restored under a guessed reactor, because an unattributed reaction
     * cannot be toggled off by anybody and would merge with the next one.
     */
    val reactorKeyB64: String? = null,
    val emoji: String,
    /** The DS id of the add that gave it (held) or of the op (ops). */
    val at: Long = 0L,
    /** Ops only: add (`true`) or take off. */
    val add: Boolean = true,
)

@Serializable
public data class PersistedAttachment(
    val blobIdB64: String,
    val keyB64: String,
    val nonceB64: String,
    val mime: String?,
    val size: ULong,
    val name: String?,
    /**
     * ADR-0047 — the media metadata. Every field defaults to `null`, so a row
     * written before these existed decodes as a plain file (the posture an old
     * client already renders), and a row written now round-trips the bubble
     * shape across a restart. The bounds are the core's; what is stored is
     * what the core handed over, so nothing out of bound is ever written.
     *
     * Device-history transfer is a different path: the `lakko-mls` history
     * placeholder codec does not carry these fields yet, so a media message
     * moved to a new device arrives as a plain file. Known and deferred; no
     * workaround here.
     */
    val kind: String? = null,
    val durationMs: UInt? = null,
    val waveformB64: String? = null,
    val width: UInt? = null,
    val height: UInt? = null,
    val thumb: PersistedThumb? = null,
    /** ADR-0047 section 6 — the micro thumbnail (standard base64 of a JPEG of
     *  at most 4096 bytes), kept so the list row draws it after a restart
     *  with no fetch. Only on the first photo or video of a message. */
    val inlineThumbB64: String? = null,
) {
    public companion object
}

/** ADR-0047 — a video-note poster blob reference, persisted beside its note. */
@Serializable
public data class PersistedThumb(
    val blobIdB64: String,
    val keyB64: String,
    val nonceB64: String,
    val mime: String?,
    val size: ULong,
    val width: UInt? = null,
    val height: UInt? = null,
)

// =============================================================================
// ChatMessage ↔ PersistedMessage helpers
// =============================================================================

/**
 * The rows of a group that get written to the log: the ones that reached the
 * server.
 *
 * A row still in flight, or one whose send failed, is not written. It has no
 * server id to be keyed on, the other side has never heard of it, and a
 * relaunch that restored it would show a message as if it had been sent. That
 * is also why a failed send stops being retryable at a relaunch: keeping it
 * would be a durable outbox, which is a different thing and is unbuilt.
 */
public fun persistableMessages(messages: List<ChatMessage>): List<PersistedMessage> =
    messages.filter { it.ack == Ack.SENT }.map { PersistedMessage.from(it) }

/** Build the JSON projection from a live in-memory [ChatMessage]. */
public fun PersistedMessage.Companion.from(msg: ChatMessage): PersistedMessage =
    PersistedMessage(
        messageId = msg.messageId,
        direction = when (msg.direction) {
            Direction.Outgoing -> "outgoing"
            Direction.Incoming -> "incoming"
            Direction.System -> "system"
        },
        // ADR-0023 — a deleted message is stored EMPTY. The bubble and the
        // conversation row both draw the tombstone from `deleted` alone, so
        // nothing reads either of these again; keeping them would write the
        // words of a message someone chose to delete - and the content keys
        // of its attachments, which open the blobs on the server - to this
        // device for as long as the transcript lives, in exchange for
        // nothing. The web client stores it the same way.
        text = if (msg.deleted) "" else msg.text,
        attachments =
            if (msg.deleted) emptyList() else msg.attachments.map(PersistedAttachment.Companion::from),
        createdAt = msg.createdAt,
        // ADR-0023 — the identity we resolved at receipt (or stamped at send),
        // written back verbatim: the store is the record of who wrote this, not
        // a place to re-derive it from whoever is holding the device now.
        authorKeyB64 = msg.authorKey,
        edited = msg.edited,
        deleted = msg.deleted,
        reactions = msg.reactions.map {
            PersistedReaction(reactorKeyB64 = it.reactor, emoji = it.emoji, at = it.at)
        },
        reactionOps = msg.reactionOps.map {
            PersistedReaction(reactorKeyB64 = it.person, emoji = it.emoji, at = it.at, add = it.add)
        },
        call = msg.call?.let {
            PersistedCall(
                outcome = it.outcome.name.lowercase(java.util.Locale.ROOT),
                video = it.video,
                durationSecs = it.durationSecs,
            )
        },
        // ADR-0052 — the quote is content the replier wrote into this row, so
        // it goes the way the text goes: kept while the row stands, dropped
        // with the words when the row is deleted.
        reply = if (msg.deleted) {
            null
        } else {
            msg.reply?.let { PersistedReply(target = it.target, author = it.author, excerpt = it.excerpt) }
        },
        // The attribution is content too: kept while the row stands, dropped
        // with the words when the row is deleted.
        forward = if (msg.deleted) {
            null
        } else {
            msg.forward?.let {
                PersistedForward(
                    author = it.author,
                    originGroupIdHex = it.originGroupIdHex,
                    originMessageId = it.originMessageId,
                )
            }
        },
        unsupportedVersion = if (msg.deleted) null else msg.unsupportedVersion,
        channelInviteB64 = if (msg.deleted) {
            null
        } else {
            msg.channelInvite?.let { java.util.Base64.getEncoder().encodeToString(it) }
        },
        lastOpId = msg.lastOpId,
        membershipJoined = msg.membershipJoined,
        membershipLeft = msg.membershipLeft,
        // ADR-0099 — the evidence holds the message's words, so it goes the
        // way the words go.
        evidence = if (msg.deleted) {
            null
        } else {
            msg.evidence?.let {
                PersistedEvidence(
                    verdict = it.verdict.wire,
                    plaintextB64 = it.plaintextB64,
                    leafKeyB64 = it.leafKeyB64,
                    bindingB64 = it.bindingB64,
                )
            }
        },
        content = persistContent(msg),
        callEndedLinkId = msg.callEndedLinkId,
    )

/** Inverse — reconstruct a runtime [ChatMessage] from the JSON
 *  projection. Returns `null` on a malformed `direction`
 *  discriminator (older client parsing a future variant). */
public fun PersistedMessage.toChatMessage(): ChatMessage? {
    val dir = when (direction) {
        "outgoing" -> Direction.Outgoing
        "incoming" -> Direction.Incoming
        "system" -> Direction.System
        else -> return null
    }
    return ChatMessage(
        messageId = messageId,
        direction = dir,
        text = text,
        attachments = attachments.mapNotNull { it.toAttachmentRef() },
        createdAt = createdAt,
        // Absent on a row written before this field existed, and `null` when it
        // could not be resolved — both restore as `null`, which fails the
        // edit/delete gate closed rather than falling back to whoever is
        // holding the device now. That fallback would invent an author the
        // store never recorded.
        authorKey = authorKeyB64,
        edited = edited,
        deleted = deleted,
        reactions = reactions.mapNotNull { r ->
            r.reactorKeyB64?.let { Reaction(reactor = it, emoji = r.emoji, at = r.at) }
        },
        reactionOps = reactionOps.mapNotNull { r ->
            r.reactorKeyB64?.let { ReactionOpRecord(person = it, emoji = r.emoji, add = r.add, at = r.at) }
        },
        // An outcome this build does not know reads back as `null`: the row
        // survives and renders as the plain system pill its stored text already
        // is, rather than being dropped or guessed at.
        call = call?.toTranscriptEntry(),
        reply = reply?.let { ReplyRef(target = it.target, author = it.author, excerpt = it.excerpt) },
        forward = forward?.let {
            ForwardRef(
                author = it.author,
                originGroupIdHex = it.originGroupIdHex,
                originMessageId = it.originMessageId,
            )
        },
        unsupportedVersion = unsupportedVersion,
        channelInvite = channelInviteB64?.let {
            try {
                java.util.Base64.getDecoder().decode(it)
            } catch (_: IllegalArgumentException) {
                null
            }
        },
        lastOpId = lastOpId,
        membershipJoined = membershipJoined,
        membershipLeft = membershipLeft,
        evidence = evidence?.let { e ->
            me.lakko.app.moderation.AttestationVerdict.fromWire(e.verdict)?.let { verdict ->
                me.lakko.app.moderation.MessageEvidence(
                    verdict = verdict,
                    plaintextB64 = e.plaintextB64,
                    leafKeyB64 = e.leafKeyB64,
                    bindingB64 = e.bindingB64,
                )
            }
        },
        // A stored id that is not a ledger id is left out: the row then reads
        // as a hidden bookkeeping row, never as text.
        callEndedLinkId = callEndedLinkId?.takeIf(::isCallEndedLinkId),
    ).let { m ->
        val restored = content?.let(::restoreContent) ?: return@let m
        m.copy(content = restored.first, contentExtras = restored.second)
    }
}

/** `null` for an unrecognised outcome — see [PersistedMessage.toChatMessage]. */
/** `docs/ux/settings.md` section 9 — a stored call row's line as the
 *  conversation draws it, `null` for an outcome this build does not know. */
public fun callLineOf(call: PersistedCall): String? =
    call.toTranscriptEntry()?.let { me.lakko.app.calls.callRowText(it) }

internal fun PersistedCall.toTranscriptEntry(): me.lakko.app.calls.CallTranscriptEntry? {
    val parsed = me.lakko.app.calls.CallOutcome.entries.firstOrNull {
        it.name.equals(outcome, ignoreCase = true)
    } ?: return null
    return me.lakko.app.calls.CallTranscriptEntry(
        outcome = parsed,
        video = video,
        durationSecs = durationSecs?.takeIf { it >= 0L },
    )
}

// `java.util.Base64` rather than `android.util.Base64`: the same standard
// alphabet with padding and no line wrapping as the `NO_WRAP` flag this used to
// pass (so every stored row still decodes), available from API 26 (this app's
// minimum), and it runs on the host JVM, which is what lets the round trip be
// unit-tested.
private val b64Encoder = java.util.Base64.getEncoder()
private val b64Decoder = java.util.Base64.getDecoder()

public fun PersistedAttachment.Companion.from(
    ref: uniffi.lakko_ffi_uniffi.AttachmentRef,
): PersistedAttachment = PersistedAttachment(
    blobIdB64 = b64Encoder.encodeToString(ref.blobId),
    keyB64 = b64Encoder.encodeToString(ref.key),
    nonceB64 = b64Encoder.encodeToString(ref.nonce),
    mime = ref.mime,
    size = ref.size,
    name = ref.name,
    kind = ref.kind,
    durationMs = ref.durationMs,
    waveformB64 = ref.waveform?.let(b64Encoder::encodeToString),
    width = ref.width,
    height = ref.height,
    thumb = ref.thumb?.let { t ->
        PersistedThumb(
            blobIdB64 = b64Encoder.encodeToString(t.blobId),
            keyB64 = b64Encoder.encodeToString(t.key),
            nonceB64 = b64Encoder.encodeToString(t.nonce),
            mime = t.mime,
            size = t.size,
            width = t.width,
            height = t.height,
        )
    },
    inlineThumbB64 = me.lakko.app.media.inlineThumbOrNull(ref.inlineThumb)?.let(b64Encoder::encodeToString),
)

/**
 * Inverse of [PersistedAttachment.Companion.from]. `null` when a REQUIRED
 * field (blob id, key, nonce) does not decode — the attachment cannot be
 * fetched without them. A malformed OPTIONAL field (a waveform or poster that
 * does not decode) is dropped and the attachment survives, the same rule the
 * core applies to the wire (ADR-0047 §1).
 */
public fun PersistedAttachment.toAttachmentRef(): uniffi.lakko_ffi_uniffi.AttachmentRef? {
    return try {
        uniffi.lakko_ffi_uniffi.AttachmentRef(
            blobId = b64Decoder.decode(blobIdB64),
            key = b64Decoder.decode(keyB64),
            nonce = b64Decoder.decode(nonceB64),
            mime = mime,
            size = size,
            name = name,
            kind = kind,
            durationMs = durationMs,
            waveform = waveformB64?.let { runCatching { b64Decoder.decode(it) }.getOrNull() },
            width = width,
            height = height,
            thumb = thumb?.let { t ->
                runCatching {
                    uniffi.lakko_ffi_uniffi.ThumbRef(
                        blobId = b64Decoder.decode(t.blobIdB64),
                        key = b64Decoder.decode(t.keyB64),
                        nonce = b64Decoder.decode(t.nonceB64),
                        mime = t.mime,
                        size = t.size,
                        width = t.width,
                        height = t.height,
                    )
                }.getOrNull()
            },
            inlineThumb = inlineThumbB64?.let { runCatching { b64Decoder.decode(it) }.getOrNull() }
                ?.let { me.lakko.app.media.inlineThumbOrNull(it) },
        )
    } catch (_: IllegalArgumentException) {
        null
    }
}
