// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import XCTest
@testable import Lakko

/// `docs/ux/storage.md` section 8 — the message log stored per conversation:
/// one sealed file per conversation and an index of summaries, the one-time
/// split of the old single file, the wipe, the store gate, and the
/// one-conversation read the notification extension makes.
final class MessageLogPerConversationTests: XCTestCase {
    private var root: URL!
    private var store: MessageLogStore!
    private var account: String!

    override func setUp() {
        super.setUp()
        root = FileManager.default.temporaryDirectory
            .appendingPathComponent("message-log-tests-\(UUID().uuidString)", isDirectory: true)
        store = MessageLogStore(
            baseDir: root.appendingPathComponent("shared", isDirectory: true),
            legacyOldDir: root.appendingPathComponent("app-private", isDirectory: true))
        // A slash, as a real base64 account id can carry.
        account = "acct/\(UUID().uuidString)"
    }

    override func tearDown() {
        AccountStoreGate.open(account)
        store.deleteLog(accountIdB64: account)
        try? FileManager.default.removeItem(at: root)
        super.tearDown()
    }

    // MARK: - Fixtures

    private let groupA = String(repeating: "aa", count: 32)
    private let groupB = String(repeating: "bb", count: 32)
    private let groupC = String(repeating: "cc", count: 32)

    private func row(_ id: Int64, _ text: String = "m") -> PersistedMessage {
        PersistedMessage(
            messageId: id, direction: "incoming", text: "\(text) \(id)", attachments: [],
            createdAt: "2026-12-03T12:00:00Z", authorKeyB64: "a2V5")
    }

    private func group(_ ids: ClosedRange<Int64>, cursor: Int64? = nil) -> PersistedGroup {
        PersistedGroup(cursor: cursor ?? ids.upperBound, messages: ids.map { row($0) }, lastViewedMessageId: 1)
    }

    private var accountDir: URL { store.accountDir(account)! }

    private func file(_ hex: String) -> URL {
        accountDir.appendingPathComponent(MessageLogStore.conversationFileName(hex))
    }

    private var indexFile: URL { accountDir.appendingPathComponent(MessageLogStore.indexFileName) }

    /// The bytes of every file in the account directory, by name.
    private func snapshot() -> [String: Data] {
        let names = (try? FileManager.default.contentsOfDirectory(atPath: accountDir.path)) ?? []
        var out: [String: Data] = [:]
        for name in names { out[name] = try? Data(contentsOf: accountDir.appendingPathComponent(name)) }
        return out
    }

    // MARK: - Writes

    func testAChangeToOneConversationRewritesOnlyItsFileAndTheIndex() throws {
        let three = MessageLogPayload(groups: [groupA: group(1...3), groupB: group(1...2), groupC: group(1...5)])
        store.putLog(accountIdB64: account, payload: three)
        let before = snapshot()
        XCTAssertEqual(before.count, 4, "three conversation files and the index")

        var groups = three.groups
        groups[groupB] = group(1...3)
        store.putLog(accountIdB64: account, payload: MessageLogPayload(groups: groups))
        let after = snapshot()

        let nameA = MessageLogStore.conversationFileName(groupA)
        let nameB = MessageLogStore.conversationFileName(groupB)
        let nameC = MessageLogStore.conversationFileName(groupC)
        XCTAssertEqual(after[nameA], before[nameA], "an unchanged conversation is not rewritten")
        XCTAssertEqual(after[nameC], before[nameC])
        XCTAssertNotEqual(after[nameB], before[nameB], "the changed conversation is")
        XCTAssertNotEqual(after[MessageLogStore.indexFileName], before[MessageLogStore.indexFileName])

        // The same map again writes nothing at all, the index included.
        store.putLog(accountIdB64: account, payload: MessageLogPayload(groups: groups))
        XCTAssertEqual(snapshot(), after)

        XCTAssertEqual(store.getLog(accountIdB64: account)?.groups, groups)
    }

    func testAChangeThatLeavesTheSummaryAloneDoesNotRewriteTheIndex() {
        store.putLog(accountIdB64: account, payload: MessageLogPayload(groups: [groupA: group(1...3)]))
        let before = snapshot()
        var edited = group(1...3)
        edited = PersistedGroup(
            cursor: edited.cursor, messages: edited.messages, lastViewedMessageId: 1, feedSeen: [2])
        store.putLog(accountIdB64: account, payload: MessageLogPayload(groups: [groupA: edited]))
        let after = snapshot()
        XCTAssertNotEqual(after[MessageLogStore.conversationFileName(groupA)],
                          before[MessageLogStore.conversationFileName(groupA)])
        XCTAssertEqual(after[MessageLogStore.indexFileName], before[MessageLogStore.indexFileName])
    }

    func testPutGroupsWritesOnlyTheGivenConversations() {
        store.putLog(accountIdB64: account, payload: MessageLogPayload(groups: [groupA: group(1...3), groupB: group(1...2)]))
        let before = snapshot()
        store.putGroups(accountIdB64: account, groups: [groupC: group(1...1)])
        let after = snapshot()
        XCTAssertEqual(after[MessageLogStore.conversationFileName(groupA)], before[MessageLogStore.conversationFileName(groupA)])
        XCTAssertEqual(after[MessageLogStore.conversationFileName(groupB)], before[MessageLogStore.conversationFileName(groupB)])
        XCTAssertEqual(Set(store.getLog(accountIdB64: account)?.groups.keys.map { $0 } ?? []), [groupA, groupB, groupC])
        XCTAssertEqual(Set(store.getIndex(accountIdB64: account)?.conversations.keys.map { $0 } ?? []), [groupA, groupB, groupC])
    }

    func testAConversationLeftOutOfTheMapLosesItsFile() {
        store.putLog(accountIdB64: account, payload: MessageLogPayload(groups: [groupA: group(1...3), groupB: group(1...2)]))
        store.putLog(accountIdB64: account, payload: MessageLogPayload(groups: [groupA: group(1...3)]))
        XCTAssertFalse(FileManager.default.fileExists(atPath: file(groupB).path))
        XCTAssertEqual(store.getIndex(accountIdB64: account)?.conversations.keys.map { $0 } ?? [], [groupA])
    }

    func testDeleteGroupRemovesOneFileAndItsSummary() {
        store.putLog(accountIdB64: account, payload: MessageLogPayload(groups: [groupA: group(1...3), groupB: group(1...2)]))
        XCTAssertTrue(store.deleteGroup(accountIdB64: account, groupIdHex: groupB))
        XCTAssertFalse(store.deleteGroup(accountIdB64: account, groupIdHex: groupB), "nothing left to drop")
        XCTAssertNil(store.getGroup(accountIdB64: account, groupIdHex: groupB))
        XCTAssertNotNil(store.getGroup(accountIdB64: account, groupIdHex: groupA))
        XCTAssertNil(store.getIndex(accountIdB64: account)?.conversations[groupB])
    }

    func testTheIndexSummarisesEachConversation() throws {
        let slot = PersistedGroup(
            cursor: 9, messages: [row(3), row(7), row(5)], lastViewedMessageId: 5,
            syncedThroughMessageId: 2, cursorEpoch: 4, savedHistoryThroughMessageId: 3)
        store.putLog(accountIdB64: account, payload: MessageLogPayload(groups: [groupA: slot]))
        let summary = try XCTUnwrap(store.getIndex(accountIdB64: account)?.conversations[groupA])
        XCTAssertEqual(summary.cursor, 9)
        XCTAssertEqual(summary.cursorEpoch, 4)
        XCTAssertEqual(summary.lastViewedMessageId, 5)
        XCTAssertEqual(summary.syncedThroughMessageId, 2)
        XCTAssertEqual(summary.savedHistoryThroughMessageId, 3)
        XCTAssertEqual(summary.messageCount, 3)
        XCTAssertEqual(summary.newestMessageId, 7)
        XCTAssertEqual(summary.newest, row(7))
    }

    func testTheWatermarkRoundTripsAndAnOlderRowWithoutItDecodes() throws {
        let slot = PersistedGroup(cursor: 1, messages: [row(1)], savedHistoryThroughMessageId: 1)
        store.putGroups(accountIdB64: account, groups: [groupA: slot])
        XCTAssertEqual(store.getGroup(accountIdB64: account, groupIdHex: groupA)?.savedHistoryThroughMessageId, 1)

        let older = Data(#"{"cursor":4,"messages":[]}"#.utf8)
        let decoded = try JSONDecoder().decode(PersistedGroup.self, from: older)
        XCTAssertNil(decoded.savedHistoryThroughMessageId)
        XCTAssertEqual(decoded.cursor, 4)
    }

    // MARK: - Reads (what the notification extension does)

    func testOneConversationReadsWhileEveryOtherFileIsDamaged() {
        store.putLog(accountIdB64: account, payload: MessageLogPayload(groups: [groupA: group(1...3), groupB: group(1...2)]))
        try? Data("damaged".utf8).write(to: file(groupA))
        try? Data("damaged".utf8).write(to: indexFile)
        // A fresh store, as a separate process holds no cache.
        let reader = MessageLogStore(
            baseDir: root.appendingPathComponent("shared", isDirectory: true),
            legacyOldDir: root.appendingPathComponent("app-private", isDirectory: true))
        XCTAssertEqual(reader.getGroup(accountIdB64: account, groupIdHex: groupB), group(1...2))
        XCTAssertEqual(reader.getGroup(accountIdB64: account, groupIdHex: groupB)?.cursor, 2)
        XCTAssertNil(reader.getGroup(accountIdB64: account, groupIdHex: groupA))
        XCTAssertEqual(reader.getLog(accountIdB64: account)?.groups.keys.sorted(), [groupB],
                       "a damaged conversation is left out, not the whole log")
    }

    func testAFileMovedToAnotherConversationDoesNotOpen() throws {
        store.putLog(accountIdB64: account, payload: MessageLogPayload(groups: [groupA: group(1...3)]))
        try FileManager.default.copyItem(at: file(groupA), to: file(groupB))
        XCTAssertNil(store.getGroup(accountIdB64: account, groupIdHex: groupB))
    }

    func testReadingNeverWrites() {
        store.writeLegacyForTest(accountIdB64: account, payload: MessageLogPayload(groups: [groupA: group(1...3)]))
        let reader = MessageLogStore(
            baseDir: root.appendingPathComponent("shared", isDirectory: true),
            legacyOldDir: root.appendingPathComponent("app-private", isDirectory: true))
        XCTAssertEqual(reader.getGroup(accountIdB64: account, groupIdHex: groupA), group(1...3),
                       "before the split the old file is read")
        _ = reader.getLog(accountIdB64: account)
        _ = reader.getIndex(accountIdB64: account)
        XCTAssertFalse(FileManager.default.fileExists(atPath: accountDir.path), "a read made no directory")
        XCTAssertEqual(store.legacyURLs(account).count, 1, "and kept the old file")
    }

    // MARK: - The one-time split

    func testTheSplitWritesEveryConversationThenDeletesBothOldFiles() throws {
        let old = MessageLogPayload(groups: [groupA: group(1...3), groupB: group(1...40), groupC: group(2...2)])
        store.writeLegacyForTest(accountIdB64: account, payload: old)
        store.writeLegacyForTest(accountIdB64: account, payload: MessageLogPayload(groups: [:]), appPrivate: true)
        XCTAssertEqual(store.legacyURLs(account).count, 2)

        XCTAssertEqual(store.convertLegacyIfNeeded(accountIdB64: account), .converted(conversations: 3))

        XCTAssertTrue(store.legacyURLs(account).isEmpty, "both old files are gone")
        XCTAssertEqual(store.getLog(accountIdB64: account)?.groups, old.groups)
        XCTAssertEqual(store.getGroup(accountIdB64: account, groupIdHex: groupB), old.groups[groupB])
        XCTAssertEqual(store.getIndex(accountIdB64: account)?.conversations.count, 3)
        XCTAssertEqual(store.convertLegacyIfNeeded(accountIdB64: account), .nothingToConvert, "idempotent")
        XCTAssertEqual(store.getLog(accountIdB64: account)?.groups, old.groups)
    }

    func testTheSplitReadsTheAppPrivateCopyWhenItIsTheOnlyOne() {
        let old = MessageLogPayload(groups: [groupA: group(1...3)])
        store.writeLegacyForTest(accountIdB64: account, payload: old, appPrivate: true)
        XCTAssertEqual(store.convertLegacyIfNeeded(accountIdB64: account), .converted(conversations: 1))
        XCTAssertEqual(store.getLog(accountIdB64: account)?.groups, old.groups)
        XCTAssertTrue(store.legacyURLs(account).isEmpty)
    }

    func testASplitStoppedBeforeTheIndexLeavesTheOldFileInChargeAndFinishesNextTime() {
        let old = MessageLogPayload(groups: [groupA: group(1...3), groupB: group(1...2)])
        store.writeLegacyForTest(accountIdB64: account, payload: old)

        XCTAssertEqual(store.convert(accountIdB64: account, stopBefore: .index), .failed)
        XCTAssertEqual(store.legacyURLs(account).count, 1, "the old file stays")
        XCTAssertFalse(FileManager.default.fileExists(atPath: indexFile.path))
        // A new process (the extension, or the app relaunched) reads the old
        // file until the index exists.
        let reader = MessageLogStore(
            baseDir: root.appendingPathComponent("shared", isDirectory: true),
            legacyOldDir: root.appendingPathComponent("app-private", isDirectory: true))
        XCTAssertEqual(reader.getLog(accountIdB64: account)?.groups, old.groups)
        XCTAssertEqual(reader.getGroup(accountIdB64: account, groupIdHex: groupA), old.groups[groupA])

        XCTAssertEqual(store.convertLegacyIfNeeded(accountIdB64: account), .converted(conversations: 2))
        XCTAssertEqual(reader.getLog(accountIdB64: account)?.groups, old.groups)
        XCTAssertTrue(store.legacyURLs(account).isEmpty)
    }

    func testASplitStoppedBeforeTheDeleteIsFinishedWithNothingChanged() {
        let old = MessageLogPayload(groups: [groupA: group(1...3), groupB: group(1...2)])
        store.writeLegacyForTest(accountIdB64: account, payload: old)

        XCTAssertEqual(store.convert(accountIdB64: account, stopBefore: .deleteLegacy), .failed)
        XCTAssertTrue(FileManager.default.fileExists(atPath: indexFile.path))
        XCTAssertEqual(store.legacyURLs(account).count, 1)
        let written = snapshot()
        XCTAssertEqual(store.getLog(accountIdB64: account)?.groups, old.groups, "the new layout is in charge")

        XCTAssertEqual(store.convertLegacyIfNeeded(accountIdB64: account), .converted(conversations: 2))
        XCTAssertEqual(snapshot(), written, "no conversation and no index rewritten")
        XCTAssertTrue(store.legacyURLs(account).isEmpty)
    }

    func testAnUnreadableOldFileIsKeptAndReadsAsNoLog() throws {
        let dir = root.appendingPathComponent("shared", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let legacy = dir.appendingPathComponent("\(account.replacingOccurrences(of: "/", with: "_")).bin")
        try Data("not sealed".utf8).write(to: legacy)

        XCTAssertEqual(store.convertLegacyIfNeeded(accountIdB64: account), .legacyUnreadable)
        XCTAssertTrue(FileManager.default.fileExists(atPath: legacy.path), "kept for a later run")
        XCTAssertNil(store.getLog(accountIdB64: account))
    }

    func testWritesMadeWhileTheOldFileWasUnreadableAreMergedWithItLater() throws {
        // The old file does not open (say the wrap key could not be read):
        // the session writes the new layout anyway.
        let dir = root.appendingPathComponent("shared", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let legacy = dir.appendingPathComponent("\(account.replacingOccurrences(of: "/", with: "_")).bin")
        try Data("not sealed".utf8).write(to: legacy)
        let newer = PersistedGroup(cursor: 12, messages: [row(10), row(11), row(12)], lastViewedMessageId: 12)
        store.putLog(accountIdB64: account, payload: MessageLogPayload(groups: [groupA: newer]))

        // Next launch the old file opens: nothing in it is lost.
        try FileManager.default.removeItem(at: legacy)
        store.writeLegacyForTest(accountIdB64: account, payload: MessageLogPayload(groups: [
            groupA: PersistedGroup(cursor: 9, messages: [row(1), row(9)], lastViewedMessageId: 9, feedSeen: [7]),
            groupB: group(1...2),
        ]))
        XCTAssertEqual(store.convertLegacyIfNeeded(accountIdB64: account), .converted(conversations: 2))

        let merged = try XCTUnwrap(store.getGroup(accountIdB64: account, groupIdHex: groupA))
        XCTAssertEqual(merged.messages.map(\.messageId), [1, 9, 10, 11, 12])
        XCTAssertEqual(merged.cursor, 12)
        XCTAssertEqual(merged.lastViewedMessageId, 12)
        XCTAssertEqual(merged.feedSeen, [7])
        XCTAssertEqual(store.getGroup(accountIdB64: account, groupIdHex: groupB), group(1...2))
        XCTAssertTrue(store.legacyURLs(account).isEmpty)
    }

    func testAWriteSplitsTheOldFileFirstSoNoConversationIsLost() {
        store.writeLegacyForTest(accountIdB64: account, payload: MessageLogPayload(groups: [
            groupA: group(1...3), groupB: group(1...2),
        ]))
        store.putGroups(accountIdB64: account, groups: [groupC: group(1...1)])
        XCTAssertEqual(Set(store.getLog(accountIdB64: account)?.groups.keys.map { $0 } ?? []), [groupA, groupB, groupC])
        XCTAssertTrue(store.legacyURLs(account).isEmpty)
    }

    // MARK: - Wipe and gate

    func testDeleteLogRemovesTheDirectoryAndTheOldFiles() {
        store.putLog(accountIdB64: account, payload: MessageLogPayload(groups: [groupA: group(1...3)]))
        store.writeLegacyForTest(accountIdB64: account, payload: MessageLogPayload(groups: [:]), appPrivate: true)
        store.deleteLog(accountIdB64: account)
        XCTAssertFalse(FileManager.default.fileExists(atPath: accountDir.path))
        XCTAssertTrue(store.legacyURLs(account).isEmpty)
        XCTAssertNil(store.getLog(accountIdB64: account))
        XCTAssertNil(store.getGroup(accountIdB64: account, groupIdHex: groupA))

        // Writing again after the wipe starts from nothing (the process kept
        // no stale idea of what is on disk).
        store.putLog(accountIdB64: account, payload: MessageLogPayload(groups: [groupA: group(1...3)]))
        XCTAssertEqual(store.getGroup(accountIdB64: account, groupIdHex: groupA), group(1...3))
    }

    func testASealedAccountIsNotWrittenOrSplit() {
        store.putLog(accountIdB64: account, payload: MessageLogPayload(groups: [groupA: group(1...3)]))
        let before = snapshot()
        AccountStoreGate.seal(account)

        store.putLog(accountIdB64: account, payload: MessageLogPayload(groups: [groupA: group(1...4)]))
        store.putGroups(accountIdB64: account, groups: [groupB: group(1...1)])
        XCTAssertFalse(store.deleteGroup(accountIdB64: account, groupIdHex: groupA))
        store.writeLegacyForTest(accountIdB64: account, payload: MessageLogPayload(groups: [groupC: group(1...1)]))
        XCTAssertEqual(store.convertLegacyIfNeeded(accountIdB64: account), .sealed)
        XCTAssertEqual(snapshot(), before)

        AccountStoreGate.open(account)
        store.putLog(accountIdB64: account, payload: MessageLogPayload(groups: [groupA: group(1...4)]))
        XCTAssertEqual(store.getGroup(accountIdB64: account, groupIdHex: groupA), group(1...4))
    }

    // MARK: - File names

    func testANonHexKeyGetsAFileNameItReadsBackFrom() {
        let odd = "weird/key+="
        XCTAssertTrue(MessageLogStore.conversationFileName(odd).hasPrefix("x-"))
        store.putLog(accountIdB64: account, payload: MessageLogPayload(groups: [odd: group(1...2)]))
        XCTAssertEqual(store.getLog(accountIdB64: account)?.groups[odd], group(1...2))
    }
}
