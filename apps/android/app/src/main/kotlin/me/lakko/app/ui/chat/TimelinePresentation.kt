// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.ui.chat

import me.lakko.app.chat.Ack
import me.lakko.app.chat.ChatMessage
import me.lakko.app.chat.Direction
import me.lakko.app.l10n.DeviceFormats
import me.lakko.app.l10n.Localization
import me.lakko.app.l10n.Strings
import me.lakko.app.media.KIND_GIF
import me.lakko.app.media.KIND_VIDEO_NOTE
import me.lakko.app.media.KIND_VOICE
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.time.format.TextStyle
import java.util.Locale

/*
 * docs/ux/client-redesign.md sections 5.1 and 5.2 — the pure rules behind the
 * conversation rows and the timeline: how a DS `created_at` renders in a row,
 * in a bubble corner and in a date separator; what one line of preview says
 * for a message; and when consecutive messages form one visual run.
 *
 * Nothing here touches Compose or the repository, so every rule is unit-tested
 * on the host JVM. Times come from the DS row's server-assigned `created_at`
 * (ADR-0024's clock rule); a row that cannot be parsed shows no time rather
 * than a made-up one.
 */

/** The ISO-8601 `created_at` as epoch millis, or `null` when unparseable. */
public fun parseMessageTimeMs(createdAt: String?): Long? {
    if (createdAt.isNullOrBlank()) return null
    return try {
        Instant.parse(createdAt).toEpochMilli()
    } catch (_: DateTimeParseException) {
        try {
            OffsetDateTime.parse(createdAt).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {
            null
        }
    }
}

private fun dateOf(atMs: Long, zone: ZoneId): LocalDate =
    Instant.ofEpochMilli(atMs).atZone(zone).toLocalDate()

/** `true` when both instants fall on the same calendar day in [zone]. */
public fun sameCalendarDay(aMs: Long, bMs: Long, zone: ZoneId): Boolean =
    dateOf(aMs, zone) == dateOf(bMs, zone)

/** "14:05" or "2:05 PM", per the DEVICE's 12/24-hour setting
 *  ([DeviceFormats.is24Hour]); [locale] supplies only the AM/PM word. */
public fun formatClockTime(
    atMs: Long,
    zone: ZoneId,
    use24h: Boolean,
    locale: Locale,
    /** The device's region (the clock is laid out for the language there). */
    region: Locale = DeviceFormats.region(),
): String = DeviceFormats.clockTime(Instant.ofEpochMilli(atMs).atZone(zone), use24h, locale, region)

/**
 * The time slot of a conversation row (UX 5.1): today -> the clock time; the
 * last six days -> the short weekday; older, same year -> "16 Sep"; another
 * year -> the locale's short numeric date ("16.09.25" / "9/16/25").
 */
public fun formatListTime(
    atMs: Long,
    nowMs: Long,
    zone: ZoneId,
    use24h: Boolean,
    locale: Locale,
    /** The device's region: the order of the date's fields. */
    region: Locale = DeviceFormats.region(),
): String {
    val at = Instant.ofEpochMilli(atMs).atZone(zone)
    val today = dateOf(nowMs, zone)
    val day = at.toLocalDate()
    if (day == today) return formatClockTime(atMs, zone, use24h, locale, region)
    val daysAgo = today.toEpochDay() - day.toEpochDay()
    if (daysAgo in 1..6) {
        return day.dayOfWeek.getDisplayName(TextStyle.SHORT, locale)
    }
    if (day.year == today.year) {
        return DeviceFormats.dayMonth(at, locale, region)
    }
    return DeviceFormats.numericDate(at, locale, region)
}

/**
 * The centred date pill between two days of the timeline (UX 5.2): "Today",
 * "Yesterday", the weekday within the last six days, "16 September" in the
 * current year, "16 September 2025" otherwise.
 */
public fun dateSeparatorLabel(
    atMs: Long,
    nowMs: Long,
    zone: ZoneId,
    locale: Locale,
    strings: Strings = Localization.strings.value,
    /** The device's region: the order of the date's fields. */
    region: Locale = DeviceFormats.region(),
): String {
    val at = Instant.ofEpochMilli(atMs).atZone(zone)
    val today = dateOf(nowMs, zone)
    val day = at.toLocalDate()
    val daysAgo = today.toEpochDay() - day.toEpochDay()
    return when {
        daysAgo == 0L -> strings["chat.day.today"]
        daysAgo == 1L -> strings["chat.day.yesterday"]
        daysAgo in 2..6 -> day.dayOfWeek.getDisplayName(TextStyle.FULL, locale)
        day.year == today.year -> DeviceFormats.dayMonth(at, locale, region, long = true)
        else -> DeviceFormats.dayMonthYear(at, locale, region, long = true)
    }
}

/** The two sender-chosen fields a preview line reads off an attachment. */
public data class PreviewAttachment(val kind: String?, val mime: String?)

/**
 * One word for a media attachment in a row preview (UX 5.1). The `kind` picks
 * the word the same way it picks the bubble shape (ADR-0047); the MIME type
 * decides "Photo" for a plain image. Nothing here plays or decodes the bytes.
 */
public fun mediaPreviewLabel(
    attachment: PreviewAttachment,
    strings: Strings = Localization.strings.value,
): String = strings[mediaPreviewKey(attachment)]

/** The catalog key of [mediaPreviewLabel]. */
public fun mediaPreviewKey(attachment: PreviewAttachment): String = when {
    attachment.kind == KIND_VOICE -> "chat.media.voice_message"
    attachment.kind == KIND_VIDEO_NOTE -> "chat.media.video_message"
    attachment.kind == KIND_GIF -> "chat.media.gif"
    attachment.mime?.lowercase(Locale.ROOT)?.startsWith("image/") == true -> "chat.media.photo"
    attachment.mime?.lowercase(Locale.ROOT)?.startsWith("video/") == true -> "chat.media.video"
    else -> "chat.media.file"
}

/** What a message's attachments count as for its preview words
 *  (docs/ux/media-messages.md section 11). */
public data class MediaCounts(val photos: Int, val videos: Int, val files: Int) {
    val media: Int get() = photos + videos
}

/**
 * Section 11 — the counts of a message's photos, videos and files, or `null`
 * when it carries something with words of its own (a voice message, a video
 * note, a GIF, an audio file), which keeps the single-kind label.
 */
public fun mediaCounts(attachments: List<PreviewAttachment>): MediaCounts? {
    var photos = 0
    var videos = 0
    var files = 0
    for (a in attachments) {
        if (a.kind != null) return null
        val mime = a.mime?.lowercase(Locale.ROOT)
        when {
            mime?.startsWith("image/") == true -> photos += 1
            mime?.startsWith("video/") == true -> videos += 1
            else -> files += 1
        }
    }
    return MediaCounts(photos, videos, files)
}

/**
 * Section 11 — the words for a message's attachments when it has no text:
 * `Photo`, `3 photos`, `Video`, `2 videos`, `4 photos and videos`; with no
 * photo or video, `File` / `3 files`. `null` for nothing, or for a kind with
 * words of its own.
 */
public fun mediaCountWords(attachments: List<PreviewAttachment>, strings: Strings = Localization.strings.value): String? {
    val c = mediaCounts(attachments) ?: return null
    return when {
        c.media > 0 && c.videos == 0 -> strings.format("chat.media.photos", counts = mapOf("count" to c.photos.toULong()))
        c.media > 0 && c.photos == 0 -> strings.format("chat.media.videos", counts = mapOf("count" to c.videos.toULong()))
        c.media > 0 -> strings.format("chat.media.photos_and_videos", counts = mapOf("count" to c.media.toULong()))
        c.files > 0 -> strings.format("chat.media.files", counts = mapOf("count" to c.files.toULong()))
        else -> null
    }
}

/**
 * Section 11 — the body of a row or notification line before any sender
 * prefix: the text (a photo or video's thumbnail is drawn beside it); with
 * files only, their words and then the text; without text, the words.
 */
public fun messagePreviewBody(text: String, attachments: List<PreviewAttachment>, strings: Strings = Localization.strings.value): String {
    val flat = text.trim().replace(Regex("\\s+"), " ")
    if (attachments.isEmpty()) return flat
    val counts = mediaCounts(attachments)
    if (flat.isNotEmpty()) {
        return if (counts != null && counts.media == 0 && counts.files > 0) {
            mediaCountWords(attachments, strings) + " · " + flat
        } else {
            flat
        }
    }
    mediaCountWords(attachments, strings)?.let { return it }
    val first = mediaPreviewLabel(attachments.first(), strings)
    return if (attachments.size > 1) {
        strings.format("chat.media.and_more", mapOf("label" to first), mapOf("count" to (attachments.size - 1).toULong()))
    } else {
        first
    }
}

/**
 * The second line of a conversation row: the text, else the media word, else
 * nothing. A deleted message has no line at all (`docs/ux/message-actions.md`
 * section 9: the list never says "Message deleted"; the row is taken from the
 * newest message that is not deleted, [me.lakko.app.chat.DeletedRows.previewSource]).
 * [author] is the sender-name prefix ("Anna: " in groups, "You: " for own
 * messages) and is applied to every non-empty line.
 */
public fun previewLine(
    text: String,
    attachments: List<PreviewAttachment>,
    deleted: Boolean,
    author: PreviewAuthor?,
    strings: Strings = Localization.strings.value,
    unsupported: Boolean = false,
): String {
    val body = when {
        deleted -> ""
        // ADR-0061 section 6 — a message from a newer wire version.
        unsupported -> strings[UNSUPPORTED_MESSAGE_KEY]
        text.isNotBlank() || attachments.isNotEmpty() -> messagePreviewBody(text, attachments, strings)
        else -> ""
    }
    if (body.isEmpty()) return body
    return when (author) {
        null -> body
        PreviewAuthor.Own -> strings.format("chats.preview.own", mapOf("text" to body))
        is PreviewAuthor.Named -> strings.format("chats.preview.sender", mapOf("name" to author.name, "text" to body))
    }
}

/**
 * ADR-0061 section 6 — the catalog key every surface (bubble, conversation
 * row, notification) renders for a chat envelope from a newer wire version.
 * The core hands such a row over with empty text; no core prose reaches the
 * screen.
 */
public const val UNSUPPORTED_MESSAGE_KEY: String = "chat.message.unsupported"

/** Whose message a preview line quotes: rendered as `You: ...` / `Anna: ...`. */
public sealed interface PreviewAuthor {
    /** An own message. */
    public data object Own : PreviewAuthor

    /** Someone else's message in a group. */
    public data class Named(val name: String) : PreviewAuthor
}

/** The preview prefix for a message: "You: " for own, the sender's name in groups, nothing otherwise. */
public fun previewPrefix(direction: Direction, isGroup: Boolean, senderName: String?): PreviewAuthor? = when {
    direction == Direction.Outgoing -> PreviewAuthor.Own
    direction == Direction.Incoming && isGroup && !senderName.isNullOrBlank() -> PreviewAuthor.Named(senderName)
    else -> null
}

/** Consecutive messages closer than this, from one sender, render as one run. */
public const val RUN_GAP_MS: Long = 5L * 60L * 1000L

/**
 * `true` when [cur] continues the visual run [prev] started (UX 5.2): the same
 * direction and the same author, both real messages (system rows always stand
 * alone), on the same day and within [RUN_GAP_MS]. Two rows without a
 * parseable time are still grouped by author; one with and one without are not.
 */
public fun continuesRun(
    prev: ChatMessage?,
    prevMs: Long?,
    cur: ChatMessage,
    curMs: Long?,
    zone: ZoneId,
): Boolean {
    if (prev == null) return false
    if (prev.direction == Direction.System || cur.direction == Direction.System) return false
    if (prev.direction != cur.direction) return false
    if (prev.authorKey != cur.authorKey) return false
    if (prevMs == null && curMs == null) return true
    if (prevMs == null || curMs == null) return false
    if (!sameCalendarDay(prevMs, curMs, zone)) return false
    val gap = curMs - prevMs
    return gap in 0..RUN_GAP_MS
}

/** One entry of the rendered timeline. */
public sealed class TimelineItem {
    /** The lazy-list key. */
    public abstract val key: String

    /** A centred day pill. */
    public data class DateSeparator(override val key: String, val label: String) : TimelineItem()

    /** A message, with its position in its run and its corner time. */
    public data class Row(
        val message: ChatMessage,
        /** First of a run: carries the sender name and the avatar in groups. */
        val firstInRun: Boolean,
        /** Last of a run: the row after it gets the wide gap. */
        val lastInRun: Boolean,
        /** "14:05" from the DS row, or `null` when the row carries no usable time. */
        val time: String?,
    ) : TimelineItem() {
        /**
         * Keyed on the row's identity rather than its `messageId`, because an
         * unsent row does not have one yet: two of them would then share a
         * key, and the lazy list would draw one row for two messages. It does
         * not move when the send lands, so the row is not rebuilt mid-send.
         */
        override val key: String get() = "m-${message.rowId}"
    }
}

/**
 * What an outgoing row's time slot says.
 *
 * A message that has not reached the server has no server time to show, so
 * the slot carries its state instead: it is the same place the eye already
 * looks for "when", and it means the row needs no second line. "Not sent" is
 * the word the web client, the media bubbles and iOS all use
 * (`docs/ux/media-messages.md` section 3) - two spellings of the same thing
 * would be one of them being wrong.
 */
public fun statusLabel(ack: Ack, time: String?, strings: Strings = Localization.strings.value): String? =
    when (ack) {
        Ack.PENDING -> strings["chat.message.sending"]
        Ack.FAILED -> strings["chat.message.not_sent"]
        // docs/ux/connection-state.md section 7.1 — beside a clock.
        Ack.WAITING -> strings["chat.message.waiting_network"]
        Ack.SENT -> time
    }

/**
 * The two bookkeeping rows the receive loop files as system rows carry protocol
 * names and nothing a reader acts on; the timeline does not draw them (UX spec
 * section 6). The conversation list already skipped them for its preview
 * (`ChatListScreen.kt`); the timeline kept drawing them in a pill, found live
 * 2026-09-26. iOS has the same rule in `ChatTimeline.isHiddenSystemRow`. A call
 * row is a system row too and IS drawn; it is told apart by what it holds.
 *
 * `docs/ux/second-device.md` section 4 (2026-10-29): there is no generic
 * "Members changed" row. A commit row is drawn only in a GROUP and only when
 * it names the people its batch added or removed
 * ([me.lakko.app.chat.isMembershipRow]); every stored commit row from before
 * that (and every device-only change) carries none and stays hidden, and in a
 * one-to-one (ADR-0062), whose people cannot change, no commit row is ever
 * drawn. Filtered at display time: the rows stay in the log.
 */
public fun isHiddenSystemRow(
    message: ChatMessage,
    isGroup: Boolean = false,
    /** `docs/ux/call-links.md` section 3.1 — the `call ended` rows drawn on
     *  their own ([me.lakko.app.chat.standaloneCallEndedRows]); every other
     *  `call ended` row is hidden. */
    standaloneCallEnded: Set<Long> = emptySet(),
): Boolean {
    if (message.direction != Direction.System || message.call != null) return false
    if (message.callEndedLinkId != null) return message.messageId !in standaloneCallEnded
    if (isGroup && me.lakko.app.chat.isMembershipRow(message)) return false
    return message.text == me.lakko.app.chat.COMMIT_ROW_TEXT ||
        message.text == me.lakko.app.chat.EXTERNAL_JOIN_ROW_TEXT ||
        message.text == me.lakko.app.chat.CALL_ENDED_ROW_TEXT
}

/**
 * Fold [allMessages] (already in journal order), less the hidden system rows,
 * into date separators and rows
 * with run boundaries. Rows without a parseable time never open a separator.
 */
public fun buildTimeline(
    allMessages: List<ChatMessage>,
    nowMs: Long,
    zone: ZoneId,
    use24h: Boolean,
    locale: Locale,
    strings: Strings = Localization.strings.value,
    /** ADR-0062 — whether the conversation is a group: only a group draws a
     *  membership row. */
    isGroup: Boolean = false,
    /** `docs/ux/message-actions.md` section 9 — the deleted messages in their
     *  short hold ("Message deleted", then the collapse). Every other deleted
     *  message is not drawn. */
    heldDeleted: Set<Long> = emptySet(),
    /** `docs/ux/call-links.md` section 3.1 — the origin this build's call
     *  links are on, to tell which `call ended` rows have a card here. */
    callLinkOrigin: String = me.lakko.app.calls.CALL_INVITE_DEFAULT_ORIGIN,
): List<TimelineItem> {
    // Section 3.1 — the earliest `call ended` row of a link with no card held
    // here is drawn on its own; every other one draws nothing.
    val standaloneCallEnded = if (allMessages.any { me.lakko.app.chat.isCallEndedRow(it) }) {
        me.lakko.app.chat.standaloneCallEndedRows(allMessages, callLinkOrigin)
    } else {
        emptySet()
    }
    // Dropped before the fold, so a hidden row neither opens a date separator
    // nor breaks a run between two messages that read as one. Section 9: the
    // same for a deleted message, so a day with nothing left under it draws no
    // separator and a run is taken over the messages that remain.
    val messages = me.lakko.app.chat.DeletedRows.visible(allMessages, heldDeleted)
        .filterNot { isHiddenSystemRow(it, isGroup, standaloneCallEnded) }
    val out = ArrayList<TimelineItem>(messages.size + 8)
    val times = messages.map { parseMessageTimeMs(it.createdAt) }
    var lastSeparatorDayMs: Long? = null
    for (i in messages.indices) {
        val msg = messages[i]
        val ms = times[i]
        if (ms != null && (lastSeparatorDayMs == null || !sameCalendarDay(lastSeparatorDayMs, ms, zone))) {
            out += TimelineItem.DateSeparator(
                key = "d-${dateOf(ms, zone)}",
                label = dateSeparatorLabel(ms, nowMs, zone, locale, strings),
            )
            lastSeparatorDayMs = ms
        }
        val prev = messages.getOrNull(i - 1)
        val next = messages.getOrNull(i + 1)
        val first = !continuesRun(prev, times.getOrNull(i - 1), msg, ms, zone)
        val last = next == null || !continuesRun(msg, ms, next, times[i + 1], zone)
        out += TimelineItem.Row(
            message = msg,
            firstInRun = first,
            lastInRun = last,
            time = statusLabel(msg.ack, ms?.let { formatClockTime(it, zone, use24h, locale) }, strings),
        )
    }
    return out
}

/**
 * ADR-0091 phase 2 / `docs/ux/conversation-rejoin.md` 2.4 — [items] with one
 * line per gap, styled as a date separator. Walk 2, R2: a line sits after the
 * last message whose time is at or before the gap's START ([ReentryGap.fromMs],
 * the value the request carried), that is before the first message after it;
 * at the start when every message is later, at the end when none is. Placed
 * by its start, not its end, so a message sent after the replacement but
 * before this device joined does not land above the line. Local to this
 * device: never a message, never unread.
 */
internal fun withReentryGapLines(
    items: List<TimelineItem>,
    gaps: List<me.lakko.app.chat.ReentryGap>,
    label: (me.lakko.app.chat.ReentryGap) -> String,
): List<TimelineItem> {
    if (gaps.isEmpty()) return items
    val out = items.toMutableList()
    for (gap in gaps.sortedBy { it.fromMs }) {
        val line = TimelineItem.DateSeparator(key = "gap-${gap.fromMs}-${gap.toMs}", label = label(gap))
        val lastAtOrBefore = out.indexOfLast {
            it is TimelineItem.Row && (parseMessageTimeMs(it.message.createdAt)?.let { t -> t <= gap.fromMs } ?: false)
        }
        val at = if (lastAtOrBefore >= 0) {
            lastAtOrBefore + 1
        } else {
            // Every message is later than the gap's start (or none has a time):
            // before the first message, else at the end.
            out.indexOfFirst { it is TimelineItem.Row }.takeIf { it >= 0 }?.let { firstRowAt ->
                // Keep the first message's date separator below the line.
                if (firstRowAt > 0 && out[firstRowAt - 1] is TimelineItem.DateSeparator &&
                    !(out[firstRowAt - 1] as TimelineItem.DateSeparator).key.startsWith("gap-")
                ) {
                    firstRowAt - 1
                } else {
                    firstRowAt
                }
            } ?: out.size
        }
        // An earlier gap's line at the same place stays above this one.
        var place = at
        while (place < out.size && (out[place] as? TimelineItem.DateSeparator)?.key?.startsWith("gap-") == true) place++
        out.add(place, line)
    }
    return out
}

/**
 * Whether the chat shows its empty-timeline content instead of the list:
 * nothing held, nothing being sent, and nothing in the built [timeline]. A
 * chat whose every message was missed while the device was out still draws
 * its gap line (`docs/ux/conversation-rejoin.md` 2.4). Never before the stored
 * messages were read ([messagesKnown]): until then an empty list is not known
 * to be empty, and a long chat said "No messages yet" for a moment
 * (`docs/ux/navigation.md` section 2.4).
 */
internal fun showsEmptyTimeline(
    timeline: List<TimelineItem>,
    messagesEmpty: Boolean,
    pendingMediaEmpty: Boolean,
    messagesKnown: Boolean = true,
): Boolean = messagesKnown && messagesEmpty && pendingMediaEmpty && timeline.isEmpty()

/** The gap line's text in [strings] (UX 2.4). */
internal fun reentryGapLabel(strings: Strings): String = me.lakko.app.chat.gapLineText().renderWith(strings)
