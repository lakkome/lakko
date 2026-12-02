// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.chat

import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import me.lakko.app.l10n.DeviceFormats
import me.lakko.app.ui.chat.formatClockTime
import me.lakko.app.ui.chat.parseMessageTimeMs

/**
 * The invitation after the call ended (`docs/ux/call-links.md` section 3.1,
 * ADR-0032 amendment of 2026-12-01).
 *
 * A `call ended` message names the call link by its 8-character ledger id. It
 * is filed as a [Direction.System] row carrying [ChatMessage.callEndedLinkId];
 * its DS `created_at` is the end time. Nothing here decides a card's state:
 * that is `lakko_ui_rules::call_link_card`, asked at the card. What lives
 * here is the bookkeeping around it, pure so the host suite runs it:
 *
 *  - which link ids a conversation holds an end for, and the earliest end of
 *    each ([callLinkEnds]): later rows change nothing;
 *  - which `call ended` rows are drawn on their own ([standaloneCallEndedRows]):
 *    only the earliest one of a link whose card this device does not hold;
 *  - which conversations hold a card of a link, so a device that left a call
 *    last knows where to say so ([conversationsWithCallLink]).
 */

/** The shape of a call link's ledger id: 8 base64url characters. The core
 *  only hands out such ids (`isCallLinkId`); this keeps a stored or local
 *  value from being taken for one when it is not. */
private val CALL_LINK_ID = Regex("^[A-Za-z0-9_-]{8}$")

/** Whether [id] has the shape of a call link's ledger id. */
public fun isCallEndedLinkId(id: String): Boolean = CALL_LINK_ID.matches(id)

/** The text a stored `call ended` row carries: never drawn (the row is
 *  drawn from [ChatMessage.callEndedLinkId], or not at all), kept so a row
 *  whose id could not be read back stays a hidden bookkeeping row. */
internal const val CALL_ENDED_ROW_TEXT: String = "[call ended]"

/** A `call ended` row as the timeline files it. */
internal fun callEndedRow(messageId: Long, linkId: String, createdAt: String): ChatMessage =
    ChatMessage(
        messageId = messageId,
        direction = Direction.System,
        text = CALL_ENDED_ROW_TEXT,
        createdAt = createdAt,
        callEndedLinkId = linkId,
    )

/** Whether [message] is a `call ended` row. */
public fun isCallEndedRow(message: ChatMessage): Boolean =
    message.direction == Direction.System && message.callEndedLinkId != null

/**
 * Per link id, the earliest DS time (epoch ms) of a `call ended` row for it in
 * [messages]. A row whose time cannot be read is left out: the card is never
 * given an end time nobody can show.
 */
public fun callLinkEnds(messages: List<ChatMessage>): Map<String, Long> {
    val out = HashMap<String, Long>()
    for (m in messages) {
        if (!isCallEndedRow(m) || m.deleted) continue
        val id = m.callEndedLinkId ?: continue
        val at = parseMessageTimeMs(m.createdAt) ?: continue
        val held = out[id]
        if (held == null || at < held) out[id] = at
    }
    return out
}

/** The call link a message's text is a card of, as its ledger id, or `null`. */
public fun callInviteSlugOf(message: ChatMessage, ownOrigin: String): String? {
    if (message.direction == Direction.System || message.deleted) return null
    return me.lakko.app.calls.callInviteOf(message.text, ownOrigin)?.slug
}

/**
 * The ids of the `call ended` rows that are drawn on their own: for each link
 * this conversation holds an end for but no card of (in [messages], as this
 * device holds them), the earliest row of that link. Ties on time go to the
 * lower DS id. Every other `call ended` row draws nothing.
 */
public fun standaloneCallEndedRows(messages: List<ChatMessage>, ownOrigin: String): Set<Long> {
    val cardSlugs = messages.mapNotNullTo(HashSet()) { callInviteSlugOf(it, ownOrigin) }
    val earliest = HashMap<String, Pair<Long, Long>>()
    for (m in messages) {
        if (!isCallEndedRow(m) || m.deleted) continue
        val id = m.callEndedLinkId ?: continue
        if (id in cardSlugs) continue
        val at = parseMessageTimeMs(m.createdAt) ?: continue
        val held = earliest[id]
        if (held == null || at < held.first || (at == held.first && m.messageId < held.second)) {
            earliest[id] = at to m.messageId
        }
    }
    return earliest.values.mapTo(HashSet()) { it.second }
}

/**
 * The conversations, among [threads] (group id hex to its messages), in which
 * a message is a card of one of [linkIds]: where a device that left the call
 * last says that it ended. Each conversation once, with the ids it holds a
 * card of.
 */
public fun conversationsWithCallLink(
    threads: Map<String, List<ChatMessage>>,
    linkIds: Set<String>,
    ownOrigin: String,
): Map<String, Set<String>> {
    if (linkIds.isEmpty()) return emptyMap()
    val out = LinkedHashMap<String, Set<String>>()
    for ((groupIdHex, messages) in threads) {
        val held = messages.mapNotNullTo(HashSet()) { m -> callInviteSlugOf(m, ownOrigin)?.takeIf { it in linkIds } }
        if (held.isNotEmpty()) out[groupIdHex] = held
    }
    return out
}

/**
 * `Call ended at {time}`'s time: the clock time alone when [atMs] is today in
 * [zone], else a short date and the clock time ("28 Nov, 14:32"), with the
 * year when it is another year. Laid out as the timeline lays out its times.
 */
public fun callEndedTimeText(
    atMs: Long,
    nowMs: Long,
    zone: ZoneId,
    use24h: Boolean,
    locale: Locale,
    region: Locale = DeviceFormats.region(),
): String {
    val clock = formatClockTime(atMs, zone, use24h, locale, region)
    val at = Instant.ofEpochMilli(atMs).atZone(zone)
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    val day = at.toLocalDate()
    if (day == today) return clock
    val date = if (day.year == today.year) {
        DeviceFormats.dayMonth(at, locale, region)
    } else {
        DeviceFormats.dayMonthYear(at, locale, region)
    }
    return "$date, $clock"
}

/**
 * The link ids a device that leaves a link call reports as ended, from the
 * slug it joined through and the link it minted (either may be absent);
 * anything that is not a ledger id is left out. Empty: report nothing.
 */
public fun reportableCallLinkIds(
    joinedSlug: String?,
    mintedUrl: String?,
    ownOrigin: String = me.lakko.app.calls.CALL_INVITE_DEFAULT_ORIGIN,
): Set<String> {
    val out = LinkedHashSet<String>()
    joinedSlug?.takeIf(::isCallEndedLinkId)?.let(out::add)
    mintedUrl?.let { url ->
        me.lakko.app.calls.callInviteOf(url, ownOrigin)?.slug ?: MINTED_LINK_SLUG.find(url)?.groupValues?.get(1)
    }?.takeIf(::isCallEndedLinkId)?.let(out::add)
    return out
}

/** The ledger id in a minted link that carries no secret (a pointer URL). */
private val MINTED_LINK_SLUG = Regex("/c/([A-Za-z0-9_-]{8})(?:[#?]|$)")
