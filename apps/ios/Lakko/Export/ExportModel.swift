// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import Foundation

/// `docs/ux/settings.md` section 9 — the JSON written into an export archive.
///
/// Pure: what goes into each file is decided here from plain values, so the
/// field names, the left-out rows and the gone attachments are testable
/// without a device, a store or a network. The archive layout and the field
/// names are the same on every client; the conversation JSON is what
/// `exportRenderChatHtml` (`crates/lakko-export`) parses.
enum ExportModel {

    /// The five choices of the export page, in the page's order.
    enum Part: String, CaseIterable, Identifiable {
        case profile
        case contacts
        case chats
        case media
        case settings

        var id: String { rawValue }

        /// Whether the row is ticked when the page opens (spec 9.1).
        var defaultOn: Bool { self != .media }

        var titleKey: String { "export.part.\(rawValue)" }
        var subKey: String { "export.part.\(rawValue).sub" }
    }

    /// The kind of a conversation, as the conversation JSON spells it.
    enum ChatKind: String, Encodable {
        case oneToOne = "one_to_one"
        case group
        case channel
    }

    // MARK: - Conversation JSON

    /// One attachment of a message.
    struct Attachment: Encodable, Equatable {
        /// The file name inside `media/<n>/`, only when the file was written.
        var file: String?
        let mime: String
        let size: UInt64
        /// The server no longer keeps the file.
        var gone: Bool?
    }

    /// One message, field names as spec 9.3 and the core's parser name them.
    struct Message: Encodable, Equatable {
        let id: Int64
        let sentAt: String
        let author: String
        let authorIsMe: Bool
        let text: String
        var replyTo: Int64?
        var forwardedFrom: String?
        let edited: Bool
        let reactions: [String: UInt64]
        var attachments: [Attachment]
        /// A service row (a call): what it is.
        var kind: String?
        /// A service row: its line as the conversation shows it.
        var line: String?

        enum CodingKeys: String, CodingKey {
            case id
            case sentAt = "sent_at"
            case author
            case authorIsMe = "author_is_me"
            case text
            case replyTo = "reply_to"
            case forwardedFrom = "forwarded_from"
            case edited
            case reactions
            case attachments
            case kind
            case line
        }
    }

    struct Chat: Encodable {
        let title: String
        let kind: ChatKind
        let messages: [Message]
    }

    /// One attachment as the stored row describes it, before the export
    /// decides whether its file was written.
    struct SourceAttachment: Equatable {
        let mime: String?
        let size: UInt64
        let name: String?
    }

    /// One stored row, reduced to what the export reads. Built from a
    /// ``PersistedMessage`` or a stored channel post.
    struct SourceMessage: Equatable {
        let id: Int64
        let createdAt: String
        /// `outgoing`, `incoming` or `system`.
        let direction: String
        /// The author's account key (base64); `nil` when unknown.
        let authorKeyB64: String?
        /// The author's name when the row names it itself (a channel post is
        /// by the channel); otherwise the key is resolved.
        var authorName: String? = nil
        let text: String
        let deleted: Bool
        let edited: Bool
        let replyTo: Int64?
        let forwardedFrom: String?
        /// The reactors per emoji after the folded adds and removes.
        let reactions: [String: UInt64]
        let attachments: [SourceAttachment]
        /// For a call row: its line.
        let callLine: String?
        /// A bookkeeping row the conversation does not show (`[mls commit]`).
        let bookkeeping: Bool

        init(
            id: Int64, createdAt: String, direction: String, authorKeyB64: String?,
            authorName: String? = nil, text: String, deleted: Bool = false, edited: Bool = false,
            replyTo: Int64? = nil, forwardedFrom: String? = nil, reactions: [String: UInt64] = [:],
            attachments: [SourceAttachment] = [], callLine: String? = nil, bookkeeping: Bool = false
        ) {
            self.id = id
            self.createdAt = createdAt
            self.direction = direction
            self.authorKeyB64 = authorKeyB64
            self.authorName = authorName
            self.text = text
            self.deleted = deleted
            self.edited = edited
            self.replyTo = replyTo
            self.forwardedFrom = forwardedFrom
            self.reactions = reactions
            self.attachments = attachments
            self.callLine = callLine
            self.bookkeeping = bookkeeping
        }

        func renumbered(id: Int64, replyTo: Int64?) -> SourceMessage {
            SourceMessage(
                id: id, createdAt: createdAt, direction: direction, authorKeyB64: authorKeyB64,
                authorName: authorName, text: text, deleted: deleted, edited: edited, replyTo: replyTo,
                forwardedFrom: forwardedFrom, reactions: reactions, attachments: attachments,
                callLine: callLine, bookkeeping: bookkeeping)
        }
    }

    /// Whether a stored row belongs in the file at all: deleted messages and
    /// the receive loop's bookkeeping rows are left out (spec 9.3).
    static func isExported(_ m: SourceMessage) -> Bool {
        !m.deleted && !m.bookkeeping
    }

    /// The rows of one conversation as the export writes them.
    ///
    /// - `author`: the display name of an incoming row's author key.
    /// - `ownName`: this person's own name, for the rows they sent.
    /// - `attachmentFile`: the file name written for an attachment
    ///   (message index, attachment index), `nil` when none was written.
    /// - `attachmentGone`: whether the server answered that the file is gone.
    static func messages(
        _ rows: [SourceMessage],
        ownName: String,
        author: (String?) -> String,
        attachmentFile: (Int64, Int) -> String? = { _, _ in nil },
        attachmentGone: (Int64, Int) -> Bool = { _, _ in false }
    ) -> [Message] {
        rows.filter(isExported).map { row in
            let isMe = row.direction == "outgoing"
            let isService = row.direction == "system"
            let attachments = row.attachments.enumerated().map { i, a -> Attachment in
                let gone = attachmentGone(row.id, i)
                return Attachment(
                    file: gone ? nil : attachmentFile(row.id, i),
                    mime: a.mime ?? "application/octet-stream",
                    size: a.size,
                    gone: gone ? true : nil)
            }
            return Message(
                id: row.id,
                sentAt: isoUtc(row.createdAt),
                author: isService ? "" : (isMe ? ownName : (row.authorName ?? author(row.authorKeyB64))),
                authorIsMe: isMe,
                text: isService ? "" : row.text,
                replyTo: row.replyTo,
                forwardedFrom: row.forwardedFrom,
                edited: row.edited,
                reactions: row.reactions,
                attachments: attachments,
                kind: isService ? (row.callLine != nil ? "call" : "service") : nil,
                line: isService ? (row.callLine ?? row.text) : nil)
        }
    }

    /// The reactions of a stored row: per emoji, the reactors whose last op
    /// is an add.
    static func reactionCounts(_ reactions: [PersistedReaction]) -> [String: UInt64] {
        var last: [String: (at: Int64, remove: Bool)] = [:]
        for (i, r) in reactions.enumerated() {
            let key = r.reactorKeyB64 + "\u{1F}" + r.emoji
            let at = r.at ?? Int64(i)
            if let held = last[key], held.at > at { continue }
            last[key] = (at, r.remove ?? false)
        }
        var out: [String: UInt64] = [:]
        for (key, value) in last where !value.remove {
            guard let emoji = key.split(separator: "\u{1F}", maxSplits: 1).last else { continue }
            out[String(emoji), default: 0] += 1
        }
        return out
    }

    /// A stored timestamp as ISO 8601 UTC with seconds (`2026-12-02T13:45:30Z`).
    /// A value that does not parse is written as it is.
    static func isoUtc(_ stored: String) -> String {
        let withFraction = ISO8601DateFormatter()
        withFraction.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        let plain = ISO8601DateFormatter()
        guard let date = withFraction.date(from: stored) ?? plain.date(from: stored) else { return stored }
        return isoUtc(date)
    }

    static func isoUtc(_ date: Date) -> String {
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime]
        f.timeZone = TimeZone(identifier: "UTC")
        return f.string(from: date)
    }

    static func isoUtc(ms: Int64) -> String {
        isoUtc(Date(timeIntervalSince1970: TimeInterval(ms) / 1000))
    }

    /// One segment of a conversation (ADR-0073 R.5: a conversation whose
    /// history this device keeps in several groups), as the export merges it.
    struct Segment<Ref> {
        /// How many segments before the head this one is: 0 for the head.
        /// An older segment's rows take the on-screen history ids
        /// (`LineageRules.historyRowId`), the rule the three clients share,
        /// so ids from two segments never clash.
        let distanceFromHead: Int
        let rows: [SourceMessage]
        let refs: [Int64: Ref]
    }

    /// The segments of one conversation as ONE list of rows in time order
    /// (ties keep segment order, oldest segment first), ids and reply targets
    /// renumbered for the older segments, attachment refs re-keyed to match.
    static func mergeSegments<Ref>(_ segments: [Segment<Ref>]) -> (rows: [SourceMessage], refs: [Int64: Ref]) {
        var merged: [(at: Date?, order: Int, row: SourceMessage)] = []
        var refs: [Int64: Ref] = [:]
        let ordered = segments.sorted { $0.distanceFromHead > $1.distanceFromHead }
        var order = 0
        for segment in ordered {
            func map(_ id: Int64) -> Int64 {
                segment.distanceFromHead == 0
                    ? id : LineageRules.historyRowId(id, distanceFromHead: segment.distanceFromHead)
            }
            for row in segment.rows {
                let id = map(row.id)
                if let r = segment.refs[row.id] { refs[id] = r }
                merged.append((parseDate(row.createdAt), order, row.renumbered(id: id, replyTo: row.replyTo.map(map))))
                order += 1
            }
        }
        merged.sort { a, b in
            switch (a.at, b.at) {
            case let (x?, y?) where x != y: return x < y
            default: return a.order < b.order
            }
        }
        return (merged.map(\.row), refs)
    }

    static func parseDate(_ stored: String) -> Date? {
        let withFraction = ISO8601DateFormatter()
        withFraction.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return withFraction.date(from: stored) ?? ISO8601DateFormatter().date(from: stored)
    }

    /// A stored chat row, reduced to what the export reads.
    static func source(_ m: PersistedMessage) -> SourceMessage {
        let call = m.direction == "system" && CallTranscriptRow.isCallRow(m.text)
            ? CallTranscriptRow.parse(m.text)?.text : nil
        return SourceMessage(
            id: m.messageId,
            createdAt: m.createdAt,
            direction: m.direction,
            authorKeyB64: m.authorKeyB64,
            text: m.text,
            deleted: m.deleted,
            edited: m.edited,
            replyTo: m.reply?.target,
            forwardedFrom: m.forward?.author,
            reactions: reactionCounts(m.reactions),
            attachments: m.attachments.map { SourceAttachment(mime: $0.mime, size: $0.size, name: $0.name) },
            callLine: call,
            bookkeeping: m.direction == "system" && m.text.hasPrefix("[mls ") && m.text.hasSuffix("]"))
    }

    // MARK: - The other files

    struct Profile: Encodable {
        let name: String
        let username: String?
        /// `profile/photo.jpg` when the photo is in the file.
        let photo: String?
    }

    struct Contact: Encodable {
        let name: String
        let username: String?
        let accountKey: String

        enum CodingKeys: String, CodingKey {
            case name, username
            case accountKey = "account_key"
        }
    }

    struct Contacts: Encodable {
        let contacts: [Contact]
    }

    struct Folder: Encodable {
        let name: String
        /// Conversations added by hand (hex ids).
        let conversations: [String]
        let pinned: [String]
    }

    struct Blocked: Encodable {
        let accountKey: String
        let blockedAt: String

        enum CodingKeys: String, CodingKey {
            case accountKey = "account_key"
            case blockedAt = "blocked_at"
        }
    }

    struct WhoCanFindMe: Encodable {
        let mode: String
        let contactsOfContacts: Bool

        enum CodingKeys: String, CodingKey {
            case mode
            case contactsOfContacts = "contacts_of_contacts"
        }
    }

    struct Settings: Encodable {
        let folders: [Folder]
        let pinned: [String]
        let muted: [String]
        let archived: [String]
        let blocked: [Blocked]
        let whoCanFindMe: WhoCanFindMe

        enum CodingKeys: String, CodingKey {
            case folders, pinned, muted, archived, blocked
            case whoCanFindMe = "who_can_find_me"
        }
    }

    struct IndexEntry: Encodable {
        let n: Int
        let id: String
        let kind: ChatKind
        let title: String
        let json: String
        let html: String
    }

    struct Index: Encodable {
        let chats: [IndexEntry]
    }

    /// The archive's file name (spec 9.2): `lakko-export-<username>-<date>.zip`,
    /// ASCII only. A username is ASCII by its own rule; anything else, or none,
    /// reads `account`.
    static func archiveName(username: String, date: Date) -> String {
        let cleaned = username.unicodeScalars.filter {
            ($0 >= "a" && $0 <= "z") || ($0 >= "0" && $0 <= "9") || $0 == "_"
        }
        let user = cleaned.isEmpty ? "account" : String(String.UnicodeScalarView(cleaned))
        let f = DateFormatter()
        f.calendar = Calendar(identifier: .gregorian)
        f.locale = Locale(identifier: "en_US_POSIX")
        f.timeZone = TimeZone.current
        f.dateFormat = "yyyy-MM-dd"
        return "lakko-export-\(user)-\(f.string(from: date)).zip"
    }

    /// JSON bytes as every export file writes them: sorted keys, pretty,
    /// slashes not escaped.
    static func encode<T: Encodable>(_ value: T) throws -> Data {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys, .withoutEscapingSlashes]
        return try encoder.encode(value)
    }

    /// The name an attachment is written under inside `media/<n>/`: the
    /// message id and the attachment's place keep two names apart, the
    /// stored name (made safe) or `file` follows.
    static func mediaFileName(messageId: Int64, index: Int, name: String?, safe: (String) -> String) -> String {
        let base = name.map(safe) ?? "file"
        return "\(messageId)-\(index + 1)-\(base)"
    }
}
