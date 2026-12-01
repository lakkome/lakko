// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import Foundation
import LakkoCore

/// A call invitation after the call ended (`docs/ux/call-links.md` section
/// 3.1, ADR-0032 amendment of 2026-12-01).
///
/// The device that leaves a link call last, or the starter's device ending it
/// for everyone, sends a `call ended` message naming the link's short id into
/// every chat on that device holding a card of that link. A receiver keeps the
/// message as a local system row whose text is ``marker(linkId:)``; the row's
/// `createdAt` is the DS server time of the message, the only time the card
/// ever shows.
///
/// The marker starts with `[mls ` on purpose: that prefix keeps a row out of
/// every history bundle (``HistoryBundleCodec/isBookkeepingSystemRow(_:)``),
/// which has no carrier for it, and ``ChatTimeline/isHiddenSystemRow(_:isGroup:)``
/// hides it everywhere (the chat list preview, unread, ordering). The timeline
/// draws it only as the standalone row of ``standaloneRowIds(_:ownOrigin:parseMs:)``.
enum CallLinkEnd {

    static let markerPrefix = "[mls call-ended "

    /// The text the system row of a `call ended` message is stored as.
    static func marker(linkId: String) -> String { "\(markerPrefix)\(linkId)]" }

    /// The link id a stored marker names, or `nil` when `text` is not one.
    static func linkId(ofMarker text: String) -> String? {
        guard text.hasPrefix(markerPrefix), text.hasSuffix("]") else { return nil }
        let id = String(text.dropFirst(markerPrefix.count).dropLast())
        return isValidLinkId(id) ? id : nil
    }

    /// The link id of a `call ended` row, `nil` for every other message.
    static func linkId(of message: ChatMessage) -> String? {
        guard message.direction == .system else { return nil }
        return linkId(ofMarker: message.text)
    }

    /// The 8-character base64url ledger id of a `/c/` link. Checked here
    /// rather than through the FFI so the store and the tests stay pure; the
    /// core's `isCallLinkId` applies the same rule on the wire.
    static func isValidLinkId(_ id: String) -> Bool {
        id.count == 8 && id.allSatisfy { allowed.contains($0) }
    }

    private static let allowed: Set<Character> = Set(
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-")

    /// The link id a message is a call invitation card of, or `nil`. A
    /// deleted message is no card.
    static func cardLinkId(of message: ChatMessage, ownOrigin: String) -> String? {
        guard message.direction != .system, !message.deleted, message.content == nil else { return nil }
        return CallInviteLink.callInviteOf(message.text, ownOrigin: ownOrigin)?.slug
    }

    /// What one chat says about the ends of its call links.
    struct Summary: Equatable {
        /// Per link id, the earliest DS time of a `call ended` row.
        var endedAtMs: [String: Int64] = [:]
        /// The `call ended` rows the timeline draws on their own: the earliest
        /// one of a link whose card the chat does not show.
        var standaloneRowIds: Set<Int64> = []
    }

    /// Fold `messages` (the rows the chat holds as drawn) into a ``Summary``.
    /// The earliest row wins (`earliestCallEnd`, decision 4); a row whose
    /// time does not parse is ignored.
    static func summary(
        _ messages: [ChatMessage],
        ownOrigin: String,
        parseMs: (String) -> Int64?
    ) -> Summary {
        var earliest: [String: (ms: Int64, id: Int64)] = [:]
        var cards: Set<String> = []
        for message in messages {
            if let id = linkId(of: message) {
                guard let ms = parseMs(message.createdAt) else { continue }
                if let held = earliest[id] {
                    let folded = Int64(clamping: earliestCallEnd(
                        held: UInt64(clamping: held.ms), arrivedAtMs: UInt64(clamping: ms)))
                    if folded != held.ms { earliest[id] = (folded, message.messageId) }
                } else {
                    earliest[id] = (ms, message.messageId)
                }
            } else if let slug = cardLinkId(of: message, ownOrigin: ownOrigin) {
                cards.insert(slug)
            }
        }
        var result = Summary()
        for (id, end) in earliest {
            result.endedAtMs[id] = end.ms
            if !cards.contains(id) { result.standaloneRowIds.insert(end.id) }
        }
        return result
    }

    /// The link ids of `linkIds` this chat should be told about: the chat
    /// holds a card of the link, and no `call ended` row for it yet (posting
    /// another would change nothing, the earliest decides).
    static func linkIdsToReport(_ messages: [ChatMessage], linkIds: Set<String>, ownOrigin: String) -> [String] {
        var cards: Set<String> = []
        var ended: Set<String> = []
        for message in messages {
            if let id = linkId(of: message) {
                ended.insert(id)
            } else if let slug = cardLinkId(of: message, ownOrigin: ownOrigin) {
                cards.insert(slug)
            }
        }
        return linkIds.filter { cards.contains($0) && !ended.contains($0) }.sorted()
    }

    /// The card's state: the one shared rule (`callLinkCard`). A card whose
    /// own time does not parse is judged as sent now (it keeps `Join`).
    static func cardState(sentAtMs: Int64?, endedAtMs: Int64?, nowMs: Int64) -> CallLinkCard {
        callLinkCard(
            cardSentAtMs: UInt64(clamping: sentAtMs ?? nowMs),
            earliestEndAtMs: endedAtMs.map { UInt64(clamping: $0) },
            nowMs: UInt64(clamping: nowMs))
    }

    /// When a card still showing `Join` stops being joinable on its own (the
    /// link's lifetime), for the card to redraw then; `nil` when nothing will
    /// change without a new row.
    static func expiryMs(sentAtMs: Int64?, endedAtMs: Int64?) -> Int64? {
        guard endedAtMs == nil, let sentAtMs else { return nil }
        return sentAtMs + Int64(clamping: callLinkLifetimeMs())
    }

    /// `{time}` of `chat.call_invite.ended_at`: the time alone when it is
    /// today, else a short date and the time ("28 Nov, 14:32"), with the year
    /// in another year.
    static func endedTimeLabel(ms: Int64, nowMs: Int64, calendar: Calendar, locale: Locale) -> String {
        let date = Date(timeIntervalSince1970: Double(ms) / 1000)
        let now = Date(timeIntervalSince1970: Double(nowMs) / 1000)
        let time = ChatTimeline.timeLabel(ms: ms, calendar: calendar, locale: locale)
        if calendar.isDate(date, inSameDayAs: now) { return time }
        var style = Date.FormatStyle(locale: locale, calendar: calendar, timeZone: calendar.timeZone)
            .day().month(.abbreviated)
        if calendar.component(.year, from: date) != calendar.component(.year, from: now) {
            style = style.year()
        }
        return "\(date.formatted(style)), \(time)"
    }
}
