// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import LakkoCore
import XCTest

@testable import Lakko

/// `docs/ux/settings.md` section 9.3 — the JSON an export writes.
final class ExportModelTests: XCTestCase {

    private func row(
        _ id: Int64, direction: String = "incoming", text: String = "hi", deleted: Bool = false,
        attachments: [ExportModel.SourceAttachment] = [], callLine: String? = nil, bookkeeping: Bool = false
    ) -> ExportModel.SourceMessage {
        ExportModel.SourceMessage(
            id: id, createdAt: "2026-12-02T13:45:30.123Z", direction: direction, authorKeyB64: "a2V5",
            text: text, deleted: deleted, replyTo: id == 2 ? 1 : nil,
            reactions: ["\u{1F44D}": 2], attachments: attachments, callLine: callLine, bookkeeping: bookkeeping)
    }

    private func json(_ messages: [ExportModel.Message]) throws -> [[String: Any]] {
        let chat = ExportModel.Chat(title: "Anna", kind: .oneToOne, messages: messages)
        let object = try JSONSerialization.jsonObject(with: ExportModel.encode(chat)) as? [String: Any]
        XCTAssertEqual(object?["title"] as? String, "Anna")
        XCTAssertEqual(object?["kind"] as? String, "one_to_one")
        return object?["messages"] as? [[String: Any]] ?? []
    }

    func testFieldNamesAreTheSharedOnes() throws {
        let out = ExportModel.messages(
            [row(1), row(2, direction: "outgoing")], ownName: "Me", author: { _ in "Anna" })
        let messages = try json(out)
        XCTAssertEqual(messages.count, 2)
        let first = messages[0]
        XCTAssertEqual(first["id"] as? Int, 1)
        XCTAssertEqual(first["sent_at"] as? String, "2026-12-02T13:45:30Z")
        XCTAssertEqual(first["author"] as? String, "Anna")
        XCTAssertEqual(first["author_is_me"] as? Bool, false)
        XCTAssertEqual(first["text"] as? String, "hi")
        XCTAssertEqual(first["edited"] as? Bool, false)
        XCTAssertEqual((first["reactions"] as? [String: Int])?["\u{1F44D}"], 2)
        XCTAssertNil(first["reply_to"], "an absent field is left out")
        XCTAssertEqual(messages[1]["author"] as? String, "Me")
        XCTAssertEqual(messages[1]["author_is_me"] as? Bool, true)
        XCTAssertEqual(messages[1]["reply_to"] as? Int, 1)
    }

    func testDeletedAndBookkeepingRowsAreLeftOut() {
        let out = ExportModel.messages(
            [row(1), row(2, deleted: true), row(3, direction: "system", text: "[mls commit]", bookkeeping: true)],
            ownName: "Me", author: { _ in "Anna" })
        XCTAssertEqual(out.map(\.id), [1])
    }

    func testACallRowIsAServiceRowWithItsLine() throws {
        let out = ExportModel.messages(
            [row(4, direction: "system", text: "[call ...]", callLine: "Missed call")],
            ownName: "Me", author: { _ in "Anna" })
        let m = try json(out)[0]
        XCTAssertEqual(m["kind"] as? String, "call")
        XCTAssertEqual(m["line"] as? String, "Missed call")
        XCTAssertEqual(m["text"] as? String, "")
    }

    func testAGoneAttachmentIsMarkedAndCarriesNoFile() throws {
        let attachments = [
            ExportModel.SourceAttachment(mime: "image/jpeg", size: 10, name: "a.jpg"),
            ExportModel.SourceAttachment(mime: nil, size: 20, name: nil),
        ]
        let out = ExportModel.messages(
            [row(5, attachments: attachments)], ownName: "Me", author: { _ in "Anna" },
            attachmentFile: { _, i in i == 0 ? "5-1-a.jpg" : "5-2-file" },
            attachmentGone: { _, i in i == 1 })
        let list = try json(out)[0]["attachments"] as? [[String: Any]] ?? []
        XCTAssertEqual(list.count, 2)
        XCTAssertEqual(list[0]["file"] as? String, "5-1-a.jpg")
        XCTAssertNil(list[0]["gone"])
        XCTAssertEqual(list[1]["gone"] as? Bool, true)
        XCTAssertNil(list[1]["file"])
        XCTAssertEqual(list[1]["mime"] as? String, "application/octet-stream")
        XCTAssertEqual(list[1]["size"] as? Int, 20)
    }

    func testTheCoreRendersWhatTheClientWrites() throws {
        let out = ExportModel.messages([row(1), row(2, direction: "outgoing")], ownName: "Me", author: { _ in "Anna" })
        let data = try ExportModel.encode(ExportModel.Chat(title: "Anna", kind: .group, messages: out))
        let html = try exportRenderChatHtml(
            chatJson: String(decoding: data, as: UTF8.self), index1based: 1, mediaPresent: false)
        XCTAssertTrue(html.contains("Anna"))
    }

    func testReactionsCountTheReactorsWhoseLastOpIsAnAdd() {
        let counts = ExportModel.reactionCounts([
            PersistedReaction(reactorKeyB64: "a", emoji: "x", at: 1),
            PersistedReaction(reactorKeyB64: "b", emoji: "x", at: 2),
            PersistedReaction(reactorKeyB64: "b", emoji: "x", remove: true, at: 3),
            PersistedReaction(reactorKeyB64: "a", emoji: "y", at: 4),
        ])
        XCTAssertEqual(counts, ["x": 1, "y": 1])
    }

    func testTheArchiveNameIsAscii() {
        var c = DateComponents()
        c.year = 2026
        c.month = 12
        c.day = 2
        c.hour = 12
        let date = Calendar(identifier: .gregorian).date(from: c)!
        XCTAssertEqual(ExportModel.archiveName(username: "anna_k", date: date), "lakko-export-anna_k-2026-12-02.zip")
        XCTAssertEqual(ExportModel.archiveName(username: "", date: date), "lakko-export-account-2026-12-02.zip")
    }

    func testMediaIsOffByDefault() {
        XCTAssertEqual(ExportModel.Part.allCases.filter(\.defaultOn), [.profile, .contacts, .chats, .settings])
    }

    func testTheStreamedArchiveIsAZipWithTheEntries() throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("export-test-\(UUID().uuidString).zip")
        defer { try? FileManager.default.removeItem(at: url) }
        let writer = try ExportZipWriter(url: url)
        try writer.entry("README.txt", Data("hello".utf8), modifiedMs: 0)
        try writer.entry("media/1/big.bin", Data(repeating: 7, count: ExportZipWriter.chunk * 2 + 5), modifiedMs: 0)
        let size = try writer.finish()
        let bytes = try Data(contentsOf: url)
        XCTAssertEqual(UInt64(bytes.count), size)
        XCTAssertEqual(Array(bytes.prefix(4)), [0x50, 0x4B, 0x03, 0x04], "a local file header first")
    }

    /// ADR-0073 R.5 — a conversation kept in two segments is one entry: the
    /// rows merged in time order, the older segment's ids (and the replies
    /// pointing at them) on the shared history ids, refs re-keyed.
    func testSegmentsOfOneConversationMergeInTimeOrder() {
        func r(_ id: Int64, _ at: String, replyTo: Int64? = nil) -> ExportModel.SourceMessage {
            ExportModel.SourceMessage(
                id: id, createdAt: at, direction: "incoming", authorKeyB64: nil, text: "m\(id)", replyTo: replyTo)
        }
        let old = ExportModel.Segment(
            distanceFromHead: 1,
            rows: [r(1, "2026-12-01T10:00:00Z"), r(2, "2026-12-01T12:00:00Z", replyTo: 1)],
            refs: [2: "old-ref"])
        let head = ExportModel.Segment(
            distanceFromHead: 0,
            rows: [r(1, "2026-12-01T11:00:00Z"), r(2, "2026-12-02T09:00:00Z")],
            refs: [1: "head-ref"])
        let merged = ExportModel.mergeSegments([head, old])
        let oldOne = LineageRules.historyRowId(1, distanceFromHead: 1)
        let oldTwo = LineageRules.historyRowId(2, distanceFromHead: 1)
        XCTAssertEqual(merged.rows.map(\.text), ["m1", "m1", "m2", "m2"])
        XCTAssertEqual(merged.rows.map(\.id), [oldOne, 1, oldTwo, 2])
        XCTAssertEqual(Set(merged.rows.map(\.id)).count, 4, "no id clashes across segments")
        XCTAssertEqual(merged.rows[2].replyTo, oldOne, "a reply keeps pointing inside its own segment")
        XCTAssertEqual(merged.refs[oldTwo], "old-ref")
        XCTAssertEqual(merged.refs[1], "head-ref")
        XCTAssertEqual(merged.refs.count, 2)
    }
}

/// UX 17.5 — the new-device notification asks Settings to show Devices once.
@MainActor
final class SettingsScrollRequestTests: XCTestCase {
    func testAnAskIsTakenOnce() {
        let request = SettingsScrollRequest()
        let before = request.generation
        request.ask(SettingsScrollRequest.devicesAnchor)
        XCTAssertNotEqual(request.generation, before)
        XCTAssertEqual(request.take(), SettingsScrollRequest.devicesAnchor)
        XCTAssertNil(request.take())
    }
}
