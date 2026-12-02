// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.export

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.lakko.app.chat.PersistedMessage
import me.lakko.app.chat.PersistedReaction

/**
 * `docs/ux/settings.md` section 9 — the JSON written into an export archive.
 *
 * Pure: what goes into each file is decided here from plain values, so the
 * field names, the left-out rows and the gone attachments are testable on
 * the host. The archive layout and the field names are the same on every
 * client; the conversation JSON is what `exportRenderChatHtml`
 * (`crates/lakko-export`) parses.
 */
public object ExportModel {

    /** The five choices of the export page, in the page's order. */
    public enum class Part(public val key: String) {
        PROFILE("profile"),
        CONTACTS("contacts"),
        CHATS("chats"),
        MEDIA("media"),
        SETTINGS("settings"),
        ;

        /** Whether the row is ticked when the page opens (spec 9.1). */
        public val defaultOn: Boolean get() = this != MEDIA
        public val titleKey: String get() = "export.part.$key"
        public val subKey: String get() = "export.part.$key.sub"
    }

    /** The kind of a conversation, as the conversation JSON spells it. */
    @Serializable
    public enum class ChatKind {
        @SerialName("one_to_one")
        ONE_TO_ONE,

        @SerialName("group")
        GROUP,

        @SerialName("channel")
        CHANNEL,
    }

    // ----- Conversation JSON -------------------------------------------------

    /** One attachment of a message. */
    @Serializable
    public data class Attachment(
        /** The file name inside `media/<n>/`, only when the file was written. */
        val file: String? = null,
        val mime: String,
        val size: Long,
        /** The server no longer keeps the file; absent otherwise. */
        val gone: Boolean? = null,
    )

    /** One message, field names as spec 9.3 and the core's parser name them. */
    @Serializable
    public data class Message(
        val id: Long,
        @SerialName("sent_at") val sentAt: String,
        val author: String,
        @SerialName("author_is_me") val authorIsMe: Boolean,
        val text: String,
        @SerialName("reply_to") val replyTo: Long? = null,
        @SerialName("forwarded_from") val forwardedFrom: String? = null,
        val edited: Boolean,
        val reactions: Map<String, Long>,
        val attachments: List<Attachment>,
        /** A service row: what it is (`call`, `service`). */
        val kind: String? = null,
        /** A service row: its line as the conversation shows it. */
        val line: String? = null,
    )

    @Serializable
    public data class Chat(
        val title: String,
        val kind: ChatKind,
        val messages: List<Message>,
    )

    /** One attachment as the stored row describes it. */
    public data class SourceAttachment(val mime: String?, val size: Long, val name: String?)

    /** One stored row, reduced to what the export reads. */
    public data class SourceMessage(
        val id: Long,
        val createdAt: String,
        /** `outgoing`, `incoming` or `system`. */
        val direction: String,
        /** The author's key (base64); `null` when unknown. */
        val authorKeyB64: String?,
        /** The author's name when the row names it itself (a channel post is
         *  by the channel); otherwise the key is resolved. */
        val authorName: String? = null,
        val text: String,
        val deleted: Boolean = false,
        val edited: Boolean = false,
        val replyTo: Long? = null,
        val forwardedFrom: String? = null,
        val reactions: Map<String, Long> = emptyMap(),
        val attachments: List<SourceAttachment> = emptyList(),
        /** For a service row: its line as the conversation shows it. */
        val serviceLine: String? = null,
        /** Whether the service row is a call. */
        val call: Boolean = false,
        /** A bookkeeping row the conversation does not show (`[mls commit]`). */
        val bookkeeping: Boolean = false,
    )

    /** Whether a stored row belongs in the file: deleted messages and the
     *  receive loop's bookkeeping rows are left out (spec 9.3). */
    public fun isExported(m: SourceMessage): Boolean = !m.deleted && !m.bookkeeping

    /**
     * The rows of one conversation as the export writes them.
     *
     * [author] names an incoming row's author key; [ownName] is the person's
     * own name for the rows they sent. [attachmentFile] is the file written
     * for (row index in [rows], attachment index), `null` when none;
     * [attachmentGone] whether the server answered that the file is gone.
     * Rows are addressed by position, not id: the segments of one
     * conversation number their messages independently.
     */
    public fun messages(
        rows: List<SourceMessage>,
        ownName: String,
        author: (String?) -> String,
        attachmentFile: (Int, Int) -> String? = { _, _ -> null },
        attachmentGone: (Int, Int) -> Boolean = { _, _ -> false },
    ): List<Message> = rows.withIndex().filter { isExported(it.value) }.map { (rowIndex, row) ->
        val isMe = row.direction == "outgoing"
        val isService = row.direction == "system"
        val attachments = row.attachments.mapIndexed { i, a ->
            val gone = attachmentGone(rowIndex, i)
            Attachment(
                file = if (gone) null else attachmentFile(rowIndex, i),
                mime = a.mime ?: "application/octet-stream",
                size = a.size,
                gone = if (gone) true else null,
            )
        }
        Message(
            id = row.id,
            sentAt = isoUtc(row.createdAt),
            author = when {
                isService -> ""
                isMe -> ownName
                else -> row.authorName ?: author(row.authorKeyB64)
            },
            authorIsMe = isMe,
            text = if (isService) "" else row.text,
            replyTo = row.replyTo,
            forwardedFrom = row.forwardedFrom,
            edited = row.edited,
            reactions = row.reactions.toSortedMap(),
            attachments = attachments,
            kind = if (isService) (if (row.call) "call" else "service") else null,
            line = if (isService) (row.serviceLine ?: row.text) else null,
        )
    }

    /**
     * A stored channel post as a row. A post of a channel this account
     * publishes (owner or publisher device) is the person's own: written by
     * them, under their own name. Any other post is by the channel.
     */
    public fun channelPostRow(
        cursor: Long,
        serverTsMs: Long,
        text: String,
        attachments: List<SourceAttachment>,
        channelTitle: String,
        own: Boolean,
    ): SourceMessage = SourceMessage(
        id = cursor,
        createdAt = isoUtc(serverTsMs),
        direction = if (own) "outgoing" else "incoming",
        authorKeyB64 = null,
        authorName = if (own) null else channelTitle,
        text = text,
        attachments = attachments,
    )

    /** One segment of a conversation (ADR-0073 R.5), as the export merges it. */
    public data class Segment<R>(
        /** How many segments before the head this one is: 0 for the head. */
        val distanceFromHead: Int,
        val rows: List<SourceMessage>,
        /** Attachment refs aligned with [rows]. */
        val refs: List<R>,
    )

    /**
     * `docs/ux/settings.md` section 9.3 — one conversation held in several
     * segments is one chat: the rows in time order, on a tie the older
     * segment first, then the segment's own order. A row whose time does not
     * parse is a tie that keeps its place after the row before it. An older segment's rows,
     * and reply targets pointing at them, take the on-screen history id
     * ([me.lakko.app.chat.historyRowId], the rule the three clients share);
     * the head keeps its own ids. Returns the rows and their refs, aligned.
     */
    public fun <R> mergeSegments(segments: List<Segment<R>>): Pair<List<SourceMessage>, List<R>> {
        data class Keyed<R>(val ms: Long, val order: Int, val row: SourceMessage, val ref: R)
        val all = ArrayList<Keyed<R>>()
        var order = 0
        for (segment in segments.sortedByDescending { it.distanceFromHead }) {
            val d = segment.distanceFromHead
            val map = { id: Long -> if (d == 0 || id <= 0) id else me.lakko.app.chat.historyRowId(id, d) }
            // A time that does not parse is a tie that keeps position (as on
            // iOS): the row takes the time of the row before it in its own
            // segment (or, at the start, the next one that parses).
            val parsed = segment.rows.map { epochMs(it.createdAt) }
            val firstKnown = parsed.firstOrNull { it != null } ?: Long.MIN_VALUE
            var carried = firstKnown
            segment.rows.forEachIndexed { i, row ->
                val at = parsed[i]
                if (at != null) carried = at
                all += Keyed(
                    carried,
                    order++,
                    row.copy(id = map(row.id), replyTo = row.replyTo?.let(map)),
                    segment.refs[i],
                )
            }
        }
        all.sortWith(compareBy<Keyed<R>>({ it.ms }, { it.order }))
        return all.map { it.row } to all.map { it.ref }
    }

    private fun epochMs(stored: String): Long? = try {
        java.time.Instant.parse(stored).toEpochMilli()
    } catch (_: java.time.format.DateTimeParseException) {
        try {
            java.time.OffsetDateTime.parse(stored).toInstant().toEpochMilli()
        } catch (_: java.time.format.DateTimeParseException) {
            null
        }
    }

    /** The reactions of a stored row: the held set, counted per emoji. */
    public fun reactionCounts(reactions: List<PersistedReaction>): Map<String, Long> {
        val out = sortedMapOf<String, Long>()
        val seen = HashSet<String>()
        for (r in reactions) {
            // One reactor counts once per emoji.
            val who = r.reactorKeyB64 ?: continue
            if (!seen.add(who + "\u001f" + r.emoji)) continue
            out[r.emoji] = (out[r.emoji] ?: 0L) + 1L
        }
        return out
    }

    /**
     * A stored row reduced to what the export reads. [serviceLine] is the
     * line the conversation draws for a system row (a call, people joining
     * or leaving); `null` for a system row the conversation does not draw,
     * which is then left out as bookkeeping.
     */
    public fun source(m: PersistedMessage, serviceLine: String?): SourceMessage {
        val system = m.direction == "system"
        return SourceMessage(
            id = m.messageId,
            createdAt = m.createdAt,
            direction = m.direction,
            authorKeyB64 = m.authorKeyB64,
            text = m.text,
            deleted = m.deleted,
            edited = m.edited,
            replyTo = m.reply?.target,
            forwardedFrom = m.forward?.author,
            reactions = reactionCounts(m.reactions),
            attachments = m.attachments.map { SourceAttachment(it.mime, it.size.toLong(), it.name) },
            serviceLine = if (system) serviceLine else null,
            call = system && m.call != null,
            bookkeeping = system && serviceLine == null,
        )
    }

    /**
     * A stored timestamp as ISO 8601 UTC with seconds (`2026-12-02T13:45:30Z`).
     * RFC 3339 with or without fraction or offset is read; a value that does
     * not parse is written as it is.
     */
    public fun isoUtc(stored: String): String {
        val ms = try {
            java.time.Instant.parse(stored).toEpochMilli()
        } catch (_: java.time.format.DateTimeParseException) {
            try {
                java.time.OffsetDateTime.parse(stored).toInstant().toEpochMilli()
            } catch (_: java.time.format.DateTimeParseException) {
                return stored
            }
        }
        return isoUtc(ms)
    }

    public fun isoUtc(ms: Long): String =
        java.time.Instant.ofEpochMilli(ms).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString()

    // ----- The other files ---------------------------------------------------

    @Serializable
    public data class Profile(
        val name: String,
        val username: String? = null,
        /** `profile/photo.jpg` when the photo is in the file. */
        val photo: String? = null,
    )

    @Serializable
    public data class Contact(
        val name: String,
        val username: String? = null,
        @SerialName("account_key") val accountKey: String,
    )

    @Serializable
    public data class Contacts(val contacts: List<Contact>)

    @Serializable
    public data class Folder(
        val name: String,
        /** Conversations added by hand (hex ids). */
        val conversations: List<String>,
        val pinned: List<String>,
    )

    @Serializable
    public data class Blocked(
        @SerialName("account_key") val accountKey: String,
        @SerialName("blocked_at") val blockedAt: String,
    )

    @Serializable
    public data class WhoCanFindMe(
        val mode: String,
        @SerialName("contacts_of_contacts") val contactsOfContacts: Boolean,
    )

    @Serializable
    public data class Settings(
        val folders: List<Folder>,
        val pinned: List<String>,
        val muted: List<String>,
        val archived: List<String>,
        val blocked: List<Blocked>,
        @SerialName("who_can_find_me") val whoCanFindMe: WhoCanFindMe,
    )

    @Serializable
    public data class IndexEntry(
        val n: Int,
        val id: String,
        val kind: ChatKind,
        val title: String,
        val json: String,
        val html: String,
    )

    @Serializable
    public data class Index(val chats: List<IndexEntry>)

    private val json = Json {
        prettyPrint = true
        explicitNulls = false
        encodeDefaults = true
    }

    /** JSON text as every export file writes it. */
    public fun encodeChat(value: Chat): String = json.encodeToString(Chat.serializer(), value)
    public fun encodeProfile(value: Profile): String = json.encodeToString(Profile.serializer(), value)
    public fun encodeContacts(value: Contacts): String = json.encodeToString(Contacts.serializer(), value)
    public fun encodeSettings(value: Settings): String = json.encodeToString(Settings.serializer(), value)
    public fun encodeIndex(value: Index): String = json.encodeToString(Index.serializer(), value)

    /**
     * The archive's file name (spec 9.2): `lakko-export-<username>-<yyyy-mm-dd>.zip`,
     * ASCII only. A username is ASCII by its own rule; anything else is
     * dropped, and none reads `account`. The date is the device's local day.
     */
    public fun archiveName(username: String?, date: java.time.LocalDate): String {
        val cleaned = username.orEmpty().filter { it in 'a'..'z' || it in '0'..'9' || it == '_' }
        val user = cleaned.ifEmpty { "account" }
        return "lakko-export-$user-$date.zip"
    }

    /**
     * The name an attachment is written under inside `media/<n>/`: the message
     * id and the attachment's place keep two names apart, then the stored
     * name made safe, or `file`.
     */
    public fun mediaFileName(messageId: Long, index: Int, name: String?, safe: (String) -> String): String {
        val base = name?.takeIf { it.isNotBlank() }?.let(safe)?.takeIf { it.isNotEmpty() } ?: "file"
        return "$messageId-${index + 1}-$base"
    }
}
