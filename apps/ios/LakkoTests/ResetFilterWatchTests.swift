// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import XCTest
@testable import Lakko
import LakkoCore

// 2026-11-30 — a sealed reset's conversations come back within 3 minutes:
// the reset filter watch (R1), the re-admission arm without its identity
// re-check (R2), the immediate journal read after a claim (R3) and the
// fast reads of a reset device (R4).

@MainActor
final class ResetFilterWatchTests: XCTestCase {

    private var defaults: UserDefaults!
    private let account = "rf-account"

    override func setUp() {
        super.setUp()
        defaults = UserDefaults(suiteName: "ResetFilterWatchTests")
        defaults.removePersistentDomain(forName: "ResetFilterWatchTests")
    }

    private var store: ResetFilterHeadStore { ResetFilterHeadStore(defaults: defaults) }

    private func person(_ byte: UInt8) -> ResetFilterPerson {
        ResetFilterPerson(accountId: Data(repeating: byte, count: 16), heldKeyB64: nil)
    }

    private func head(_ period: UInt64) -> FfiResetFilterHead {
        FfiResetFilterHead(period: period, chain: Data(repeating: UInt8(period & 0xff), count: 32))
    }

    /// A fake server: batches answered in order, each a verdict naming the
    /// people whose username hash hits.
    private final class World {
        var fetched: [UInt64?] = []
        var verifiedHeld: [UInt64?] = []
        var checked: [Data] = []
        var answers: [(head: UInt64, more: Bool, hits: Set<Data>)?] = []
        var refusal: Error?
        var people: [ResetFilterPerson] = []
        var now: UInt64 = 1_800_000_000
    }

    private func ports(_ w: World) -> ResetFilterWatch.Ports {
        ResetFilterWatch.Ports(
            fetch: { since in
                w.fetched.append(since)
                guard !w.answers.isEmpty, let next = w.answers.first else { return nil }
                guard next != nil else { w.answers.removeFirst(); return nil }
                return Data([1])
            },
            verify: { _, held, _ in
                w.verifiedHeld.append(held?.period)
                if let refusal = w.refusal { throw refusal }
                let next = w.answers.removeFirst()!
                let hitHashes = Set(next.hits.map { accountUsernameHash(accountId: $0) })
                return ResetFilterVerdict(
                    head: FfiResetFilterHead(period: next.head, chain: Data(repeating: 7, count: 32)),
                    more: next.more,
                    hits: { hashes in
                        hashes.enumerated().compactMap { hitHashes.contains($0.element) ? UInt32($0.offset) : nil }
                    })
            },
            people: { w.people },
            check: { w.checked.append($0.accountId) },
            nowSecs: { w.now })
    }

    // MARK: - R1

    /// No head held: the latest period, its head kept, and only the person
    /// the filter hits is checked.
    func testAFirstPassStartsAtTheHeadAndChecksOnlyAHit() async {
        let w = World()
        let eve = person(1), tom = person(2)
        w.people = [eve, tom]
        w.answers = [(head: 100, more: false, hits: [eve.accountId])]
        let outcome = await ResetFilterWatch.run(accountIdB64: account, ports: ports(w), store: store)
        XCTAssertEqual(outcome, .verified(checked: 1))
        XCTAssertEqual(w.fetched, [nil])
        XCTAssertEqual(w.checked, [eve.accountId])
        XCTAssertEqual(store.read(accountIdB64: account)?.period, 100)
    }

    /// A held head: the periods since it, verified against it; a batch that
    /// says there is more is followed at once.
    func testAHeldHeadCatchesUpBatchByBatch() async {
        let w = World()
        let now = resetFilterPeriodAt(unixSecs: w.now)
        store.write(head(now - 5), accountIdB64: account)
        w.answers = [(head: now - 2, more: true, hits: []), (head: now, more: false, hits: [])]
        let outcome = await ResetFilterWatch.run(accountIdB64: account, ports: ports(w), store: store)
        XCTAssertEqual(outcome, .verified(checked: 0))
        XCTAssertEqual(w.fetched, [now - 5, now - 2])
        XCTAssertEqual(w.verifiedHeld, [now - 5, now - 2])
        XCTAssertEqual(store.read(accountIdB64: account)?.period, now)
        XCTAssertTrue(w.checked.isEmpty, "no hit, no directory fetch")
    }

    /// A refused batch keeps the head and checks nobody (the lazy checks
    /// stay); a gap starts over with everyone checked once.
    func testARefusalKeepsTheLazyChecksAndAGapChecksEveryoneOnce() async {
        let w = World()
        let now = resetFilterPeriodAt(unixSecs: w.now)
        store.write(head(now - 1), accountIdB64: account)
        w.people = [person(1), person(2)]
        w.answers = [(head: now, more: false, hits: [])]
        w.refusal = FfiError.ResetFilter(message: "forkedChain: the chain differs")
        let refused = await ResetFilterWatch.run(accountIdB64: account, ports: ports(w), store: store)
        XCTAssertEqual(refused, .refused(code: "forkedChain"))
        XCTAssertTrue(w.checked.isEmpty)
        XCTAssertEqual(store.read(accountIdB64: account)?.period, now - 1)

        w.answers = [(head: now, more: false, hits: [])]
        w.refusal = FfiError.ResetFilter(message: "gap: starts later")
        let gap = await ResetFilterWatch.run(accountIdB64: account, ports: ports(w), store: store)
        XCTAssertEqual(gap, .refused(code: "gap"))
        XCTAssertEqual(w.checked.count, 2)
        XCTAssertNil(store.read(accountIdB64: account))
    }

    /// Away longer than the filters reach back: everyone is checked once,
    /// then the watch starts again at the head.
    func testALongAbsenceChecksEveryoneOnceThenStartsAtTheHead() async {
        let w = World()
        let now = resetFilterPeriodAt(unixSecs: w.now)
        store.write(head(now - resetFilterMaxAbsencePeriods() - 10), accountIdB64: account)
        w.people = [person(1), person(2), person(3)]
        w.answers = [(head: now, more: false, hits: [person(1).accountId])]
        let outcome = await ResetFilterWatch.run(accountIdB64: account, ports: ports(w), store: store)
        XCTAssertEqual(outcome, .verified(checked: 3), "each once, the hit not twice")
        XCTAssertEqual(w.fetched, [nil])
        XCTAssertEqual(store.read(accountIdB64: account)?.period, now)
    }

    func testNothingClosedYetAndAnUnreachableServerChangeNothing() async {
        let w = World()
        w.answers = [nil]
        let nothing = await ResetFilterWatch.run(accountIdB64: account, ports: ports(w), store: store)
        XCTAssertEqual(nothing, .nothingYet)
        var failing = ports(w)
        failing.fetch = { _ in throw URLError(.notConnectedToInternet) }
        let offline = await ResetFilterWatch.run(accountIdB64: account, ports: failing, store: store)
        XCTAssertEqual(offline, .unreachable)
        XCTAssertNil(store.read(accountIdB64: account))
    }

    func testTheRefusalCodeIsTheFrozenOne() {
        XCTAssertEqual(ResetFilterWatch.code(of: FfiError.ResetFilter(message: "witnessQuorum: 1 of 2")), "witnessQuorum")
        struct Other: Error {}
        XCTAssertEqual(ResetFilterWatch.code(of: Other()), "Other")
    }

    /// A pass is asked for now (a return to the foreground): the loop's
    /// sleep ends at once, also for a wake that came during the pass.
    func testAWakeEndsTheSleepAtOnce() async {
        let signal = NetworkReturnSignal()
        let since = signal.current
        signal.fire()
        let started = Date()
        await ConnectionState.sleepUnlessWoken(ms: 60_000, wake: signal, wakeSince: since)
        XCTAssertLessThan(Date().timeIntervalSince(started), 1)
        let next = signal.current
        Task { try? await Task.sleep(nanoseconds: 50_000_000); signal.fire() }
        let waited = Date()
        await ConnectionState.sleepUnlessWoken(ms: 60_000, wake: signal, wakeSince: next)
        XCTAssertLessThan(Date().timeIntervalSince(waited), 5)
    }

    // MARK: - R2, R3

    func testTheReadmissionArmChecksIdentityOnlyWhereTheFilterDoesNotRun() {
        XCTAssertFalse(ChatRepository.readmissionChecksIdentity(resetFilterRuns: true))
        XCTAssertTrue(ChatRepository.readmissionChecksIdentity(resetFilterRuns: false))
    }

    func testAPostedClaimReadsTheOldJournalAtOnce() {
        XCTAssertTrue(ChatRepository.readsOldJournalAtOnce(after: .claimed))
        for step: ContinuityStep in [.nothing, .adopted, .waitingForJournal, .built, .settled, .failed, .lost] {
            XCTAssertFalse(ChatRepository.readsOldJournalAtOnce(after: step))
        }
    }

    // MARK: - R4

    func testTheFastReadsRunForTenMinutesAfterASealedReset() {
        let signedAt: Int64 = 1_800_000_000_000
        let record = ResetContinuity(
            expiresAtMs: ResetContinuityRules.expiryMs(signedAtMs: signedAt), previousKeyB64: nil,
            keyGeneration: 2, sealed: true)
        XCTAssertTrue(ResetContinuityRules.fastReadOpen(record, nowMs: signedAt + 1_000))
        XCTAssertTrue(ResetContinuityRules.fastReadOpen(record, nowMs: signedAt + 10 * 60 * 1000 - 1))
        XCTAssertFalse(ResetContinuityRules.fastReadOpen(record, nowMs: signedAt + 10 * 60 * 1000))
        var unsealed = record
        unsealed.sealed = false
        XCTAssertFalse(ResetContinuityRules.fastReadOpen(unsealed, nowMs: signedAt + 1_000))
        var unknown = record
        unknown.expiresAtMs = 0
        XCTAssertFalse(ResetContinuityRules.fastReadOpen(unknown, nowMs: signedAt + 1_000))
        XCTAssertFalse(ResetContinuityRules.fastReadOpen(nil, nowMs: signedAt))
    }

    func testAHistoryLookRunsEveryFiveSecondsInTheFastWindow() {
        let look = ReentryGapLook(
            groupIdHex: "aa", keys: [], gapFromMs: 0, gapToMs: 1_000_000, lastLookMs: 1_000_000,
            route: "history-return")
        XCTAssertEqual(ConversationReentryRules.gapLookVerdict(look, nowMs: 1_004_999, intervalMs: 5_000), .wait)
        XCTAssertEqual(ConversationReentryRules.gapLookVerdict(look, nowMs: 1_005_000, intervalMs: 5_000), .look)
        XCTAssertEqual(ConversationReentryRules.gapLookVerdict(look, nowMs: 1_005_000), .wait, "otherwise once a minute")
    }
}
