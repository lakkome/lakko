// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import LakkoCore
import XCTest
@testable import Lakko

/// A call invitation after the call ended (`docs/ux/call-links.md` section
/// 3.1, ADR-0032 amendment of 2026-12-01): the `call ended` message, the
/// card's three states, the standalone row, and who tells the chats.
@MainActor
final class CallLinkEndTests: XCTestCase {

    private let origin = "https://lakko.test"
    private let slug = "AbCd-12_"
    private let otherSlug = "ZyXw9876"
    private let hour: Int64 = 3_600_000

    private func card(_ slug: String, id: Int64, at createdAt: String, deleted: Bool = false) -> ChatMessage {
        ChatMessage(
            messageId: id, direction: .incoming, text: "\(origin)/c/\(slug)#secretsecret12",
            createdAt: createdAt, deleted: deleted)
    }

    private func ended(_ slug: String, id: Int64, at createdAt: String) -> ChatMessage {
        ChatMessage(
            messageId: id, direction: .system, text: CallLinkEnd.marker(linkId: slug), createdAt: createdAt)
    }

    // MARK: - The wire, through the core

    func testTheEnvelopeClassifiesAsACallEndedOpNamingTheLink() throws {
        let envelope = try composeCallEndedEnvelope(linkId: slug)
        let event = ChatClient.toEvent(
            messageId: 41,
            createdAt: "2026-12-01T10:00:00Z",
            processed: .application(data: envelope, senderLeaf: 3, senderAccount: nil),
            resolveSender: { "member-\($0)" })
        guard case .op(let id, .callEnded(let linkId), _, _, _, let sender, let createdAt) = event else {
            return XCTFail("a call ended envelope must classify as the callEnded op, got \(event)")
        }
        XCTAssertEqual(id, 41)
        XCTAssertEqual(linkId, slug)
        XCTAssertEqual(sender, "member-3")
        XCTAssertEqual(createdAt, "2026-12-01T10:00:00Z")
        // Never an unread message.
        XCTAssertEqual(UnreadCounting.incomingMessages(in: [event]), 0)
    }

    func testABadLinkIdIsRefusedByTheComposer() {
        XCTAssertThrowsError(try composeCallEndedEnvelope(linkId: "short"))
        XCTAssertFalse(CallLinkEnd.isValidLinkId("short"))
        XCTAssertFalse(CallLinkEnd.isValidLinkId("AbCd+12/"))
        XCTAssertTrue(CallLinkEnd.isValidLinkId(slug))
    }

    // MARK: - The stored row

    func testTheMarkerRoundTripsAndIsHiddenEverywhere() {
        let row = ended(slug, id: 5, at: "2026-12-01T10:00:00Z")
        XCTAssertEqual(CallLinkEnd.linkId(of: row), slug)
        XCTAssertNil(CallLinkEnd.linkId(ofMarker: "[mls call-ended short]"))
        XCTAssertTrue(ChatTimeline.isHiddenSystemRow(row))
        XCTAssertTrue(ChatTimeline.isHiddenSystemRow(row, isGroup: true))
        XCTAssertFalse(ChatTimeline.isListPreviewRow(row), "never the chat list's preview")
        // Kept out of history bundles, which carry no `call ended` element.
        XCTAssertTrue(HistoryBundleCodec.isBookkeepingSystemRow(PersistedMessage(from: row)))
    }

    func testAReceivedEventIsFiledOnceAsASystemRow() throws {
        let identity = try Identity.fromSeed(seed: Data(repeating: 0x61, count: 32))
        let group = try Group.create(identity: identity, kind: .group)
        let record = GroupRecord(group: group, groupId: Data(repeating: 0x62, count: 32))
        let event = IncomingChatEvent.op(
            messageId: 9, op: .callEnded(linkId: slug), target: 0, text: "", emoji: nil,
            senderKey: "member-1", createdAt: "2026-12-01T10:00:00Z")
        record.consumeEvents([event])
        record.consumeEvents([event])
        XCTAssertEqual(record.messages.count, 1)
        XCTAssertEqual(record.messages[0].direction, .system)
        XCTAssertEqual(record.messages[0].messageId, 9)
        XCTAssertEqual(CallLinkEnd.linkId(of: record.messages[0]), slug)
    }

    // MARK: - The summary

    func testTheEarliestEndWinsAndTheCardHidesTheRow() {
        let messages = [
            card(slug, id: 1, at: "2026-12-01T09:00:00Z"),
            ended(slug, id: 2, at: "2026-12-01T10:05:00Z"),
            ended(slug, id: 3, at: "2026-12-01T10:00:00Z"),
        ]
        let summary = CallLinkEnd.summary(messages, ownOrigin: origin, parseMs: ChatRepository.parseDsTimestampMs)
        XCTAssertEqual(summary.endedAtMs[slug], ChatRepository.parseDsTimestampMs("2026-12-01T10:00:00Z"))
        XCTAssertEqual(summary.standaloneRowIds, [], "the card is shown, so no row is")
    }

    func testWithNoCardOnlyTheEarliestRowIsDrawn() {
        let messages = [
            ended(slug, id: 2, at: "2026-12-01T10:05:00Z"),
            ended(slug, id: 3, at: "2026-12-01T10:00:00Z"),
            card(otherSlug, id: 4, at: "2026-12-01T10:06:00Z"),
        ]
        let summary = CallLinkEnd.summary(messages, ownOrigin: origin, parseMs: ChatRepository.parseDsTimestampMs)
        XCTAssertEqual(summary.standaloneRowIds, [3])
        XCTAssertNil(summary.endedAtMs[otherSlug])
    }

    func testADeletedCardIsNoCard() {
        let messages = [
            card(slug, id: 1, at: "2026-12-01T09:00:00Z", deleted: true),
            ended(slug, id: 2, at: "2026-12-01T10:00:00Z"),
        ]
        let summary = CallLinkEnd.summary(messages, ownOrigin: origin, parseMs: ChatRepository.parseDsTimestampMs)
        XCTAssertEqual(summary.standaloneRowIds, [2])
    }

    func testAChatIsToldOnlyWhenItHoldsTheCardAndNoEndYet() {
        let withCard = [card(slug, id: 1, at: "2026-12-01T09:00:00Z")]
        XCTAssertEqual(CallLinkEnd.linkIdsToReport(withCard, linkIds: [slug, otherSlug], ownOrigin: origin), [slug])
        let alreadyTold = withCard + [ended(slug, id: 2, at: "2026-12-01T10:00:00Z")]
        XCTAssertEqual(CallLinkEnd.linkIdsToReport(alreadyTold, linkIds: [slug], ownOrigin: origin), [])
        let foreign = [ChatMessage(
            messageId: 1, direction: .incoming, text: "https://other.test/c/\(slug)#secretsecret12",
            createdAt: "2026-12-01T09:00:00Z")]
        XCTAssertEqual(CallLinkEnd.linkIdsToReport(foreign, linkIds: [slug], ownOrigin: origin), [])
    }

    // MARK: - The card's states (the shared rule)

    func testTheCardsThreeStates() {
        let sent: Int64 = 1_000 * hour
        XCTAssertEqual(CallLinkEnd.cardState(sentAtMs: sent, endedAtMs: nil, nowMs: sent + hour), .live)
        XCTAssertEqual(
            CallLinkEnd.cardState(sentAtMs: sent, endedAtMs: sent + hour, nowMs: sent + 2 * hour), .ended)
        XCTAssertEqual(CallLinkEnd.cardState(sentAtMs: sent, endedAtMs: nil, nowMs: sent + 12 * hour), .expired)
        // An end beats the age: an old card with an end says when.
        XCTAssertEqual(
            CallLinkEnd.cardState(sentAtMs: sent, endedAtMs: sent + hour, nowMs: sent + 40 * hour), .ended)
        XCTAssertEqual(CallLinkEnd.expiryMs(sentAtMs: sent, endedAtMs: nil), sent + 12 * hour)
        XCTAssertNil(CallLinkEnd.expiryMs(sentAtMs: sent, endedAtMs: sent + hour))
    }

    func testTheEndTimeIsTheTimeAloneTodayElseADateAndTime() {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(identifier: "UTC")!
        let locale = Locale(identifier: "en_GB")
        let now = ChatRepository.parseDsTimestampMs("2026-12-01T18:00:00Z")!
        let today = ChatRepository.parseDsTimestampMs("2026-12-01T14:32:00Z")!
        let earlier = ChatRepository.parseDsTimestampMs("2026-11-28T14:32:00Z")!
        XCTAssertEqual(CallLinkEnd.endedTimeLabel(ms: today, nowMs: now, calendar: calendar, locale: locale), "14:32")
        XCTAssertEqual(
            CallLinkEnd.endedTimeLabel(ms: earlier, nowMs: now, calendar: calendar, locale: locale),
            "28 Nov, 14:32")
        // Another year than now: the year is added.
        let lastYear = ChatRepository.parseDsTimestampMs("2025-11-28T14:32:00Z")!
        XCTAssertEqual(
            CallLinkEnd.endedTimeLabel(ms: lastYear, nowMs: now, calendar: calendar, locale: locale),
            "28 Nov 2025, 14:32")
    }

    // MARK: - Who tells the chats

    func testTheRule() {
        typealias R = LinkCallHostRules
        XCTAssertTrue(R.reportsCallEnd(phase: .live, othersInCall: 0, endedForEveryone: false))
        XCTAssertFalse(R.reportsCallEnd(phase: .live, othersInCall: 1, endedForEveryone: false))
        XCTAssertFalse(R.reportsCallEnd(phase: .waiting, othersInCall: 0, endedForEveryone: false))
        XCTAssertTrue(R.reportsCallEnd(phase: .live, othersInCall: 3, endedForEveryone: true))
        XCTAssertEqual(R.knownLinkIds(openedFrom: slug, minted: [slug, otherSlug, "bad"]), [slug, otherSlug])
        XCTAssertEqual(R.knownLinkIds(openedFrom: nil, minted: []), [])
    }

    private func host(
        uis: CallEndBox<[CallUiState]>,
        callbacks: CallEndBox<[MultiJoinerCall.Callbacks]>
    ) -> LinkCallHost {
        LinkCallHost(ports: LinkCallHost.Ports(
            session: { (Data(repeating: 1, count: 64), "token") },
            sfuBaseUrl: { "wss://sfu.test" },
            microphoneGranted: { true },
            cameraGranted: { _ in true },
            startCall: { _, _, _, _, ui, cbs in
                uis.value.append(ui)
                callbacks.value.append(cbs)
                return FakeLinkCallHandle()
            },
            ownIdentity: { (Data(repeating: 2, count: 16), Data(repeating: 3, count: 32)) },
            mintInviteLink: { _ in "\(CallInviteUrl.defaultOrigin)/c/Mint1234#secretsecret12" },
            isGuest: { false }
        ))
    }

    private func request(slug: String?, owner: Bool) -> LinkCallHost.Request {
        LinkCallHost.Request(
            slug: slug, callId: Data(repeating: 0xC2, count: 16),
            ownerAccountId: Data(repeating: 0x0A, count: 16),
            ownerSignatureKey: Data(repeating: 0x0B, count: 32),
            mediaVideo: false, isOwner: owner)
    }

    private func participant(_ id: String, local: Bool) -> CallUiState.Participant {
        CallUiState.Participant(
            id: id, displayName: id, isLocal: local, micOn: true, camOn: false,
            handRaised: false, quality: .good, speaking: false, screenSharing: false)
    }

    func testLeavingLastTellsTheChatsOfTheLinkItCameFrom() async {
        let uis = CallEndBox<[CallUiState]>([])
        let callbacks = CallEndBox<[MultiJoinerCall.Callbacks]>([])
        let host = host(uis: uis, callbacks: callbacks)
        var reported: [[String]] = []
        host.reportCallEnded = { reported.append($0) }
        _ = await host.start(request(slug: slug, owner: false))
        callbacks.value[0].onJoined?()
        uis.value[0].setParticipants([participant("local", local: true)])
        host.leave()
        XCTAssertEqual(reported, [[slug]])
    }

    func testLeavingWithSomeoneStillInTellsNobody() async {
        let uis = CallEndBox<[CallUiState]>([])
        let callbacks = CallEndBox<[MultiJoinerCall.Callbacks]>([])
        let host = host(uis: uis, callbacks: callbacks)
        var reported: [[String]] = []
        host.reportCallEnded = { reported.append($0) }
        _ = await host.start(request(slug: slug, owner: false))
        callbacks.value[0].onJoined?()
        uis.value[0].setParticipants([participant("local", local: true), participant("peer-x", local: false)])
        host.leave()
        XCTAssertEqual(reported, [])
    }

    func testASignOutTellsNobody() async {
        let uis = CallEndBox<[CallUiState]>([])
        let callbacks = CallEndBox<[MultiJoinerCall.Callbacks]>([])
        let host = host(uis: uis, callbacks: callbacks)
        var reported: [[String]] = []
        host.reportCallEnded = { reported.append($0) }
        _ = await host.start(request(slug: slug, owner: false))
        callbacks.value[0].onJoined?()
        host.reset()
        XCTAssertEqual(reported, [])
    }

    func testTheStarterEndingForEveryoneTellsTheChatsOfTheLinkItMinted() async {
        let uis = CallEndBox<[CallUiState]>([])
        let callbacks = CallEndBox<[MultiJoinerCall.Callbacks]>([])
        let host = host(uis: uis, callbacks: callbacks)
        var reported: [[String]] = []
        host.reportCallEnded = { reported.append($0) }
        _ = await host.start(request(slug: nil, owner: true))
        callbacks.value[0].onJoined?()
        await host.invite?.copyLink()
        uis.value[0].setParticipants([participant("local", local: true), participant("peer-x", local: false)])
        host.endForEveryone()
        XCTAssertEqual(reported, [["Mint1234"]])
    }
}

private final class CallEndBox<T> {
    var value: T
    init(_ value: T) { self.value = value }
}
