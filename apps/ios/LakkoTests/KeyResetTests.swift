// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import LakkoCore
import XCTest

@testable import Lakko

// ADR-0073 "Reset account keys": the pure rules, the token provider and the
// signed-out device, driven without a server.

// MARK: - The landing rule (section 4.2)

final class KeyResetLandingTests: XCTestCase {

    private let ours = Data(repeating: 0x0A, count: 32)
    private let theirs = Data(repeating: 0x0B, count: 32)

    private func decide(
        _ observed: KeyResetLanding.Observation, generation: UInt64 = 1, upload: Bool = true
    ) -> KeyResetLanding.Verdict {
        KeyResetLanding.decide(
            observed: observed, derivedSignaturePubkey: ours, ownKeyGeneration: generation, uploads: upload)
    }

    func testAnUnreachableDirectoryLandsWithoutAnUpload() {
        XCTAssertEqual(decide(.unreachable), .land(publish: .skip))
        XCTAssertEqual(decide(.unreachable, upload: false), .land(publish: .skip))
    }

    func testNothingPublishedIsTheFirstPublishOnAnExplicitSignInOnly() {
        XCTAssertEqual(decide(.absent), .land(publish: .firstPublish))
        XCTAssertEqual(decide(.absent, upload: false), .land(publish: .skip))
    }

    func testOurOwnKeyLandsAndRepublishesOnlyOnAnExplicitSignIn() {
        XCTAssertEqual(decide(.present(signaturePubkey: ours, keyGeneration: 1)), .land(publish: .republish))
        XCTAssertEqual(
            decide(.present(signaturePubkey: ours, keyGeneration: 1), upload: false), .land(publish: .skip))
        // A higher published generation with OUR key cannot happen; it is
        // still ours, so it lands.
        XCTAssertEqual(decide(.present(signaturePubkey: ours, keyGeneration: 5)), .land(publish: .republish))
    }

    func testOtherKeysOfAHigherGenerationAreStaleKeys() {
        XCTAssertEqual(decide(.present(signaturePubkey: theirs, keyGeneration: 2), generation: 1), .staleKeys)
        XCTAssertEqual(decide(.present(signaturePubkey: theirs, keyGeneration: 9), generation: 3), .staleKeys)
        XCTAssertEqual(
            decide(.present(signaturePubkey: theirs, keyGeneration: 2), generation: 1, upload: false), .staleKeys)
    }

    func testOtherKeysAtTheSameOrALowerGenerationAreAMismatch() {
        XCTAssertEqual(decide(.present(signaturePubkey: theirs, keyGeneration: 1), generation: 1), .mismatch)
        XCTAssertEqual(decide(.present(signaturePubkey: theirs, keyGeneration: 1), generation: 2), .mismatch)
        XCTAssertEqual(decide(.present(signaturePubkey: nil, keyGeneration: 1), generation: 1), .mismatch)
        XCTAssertEqual(decide(.present(signaturePubkey: nil, keyGeneration: 3), generation: 1), .staleKeys)
    }

    // Brief 3 (2026-11-28) — the device that reset holds an owed publish.

    private func decideOwed(
        _ observed: KeyResetLanding.Observation, owed: UInt64, generation: UInt64 = 2
    ) -> KeyResetLanding.Verdict {
        KeyResetLanding.decide(
            observed: observed, derivedSignaturePubkey: ours, ownKeyGeneration: generation, uploads: false,
            owedResetGeneration: owed)
    }

    func testTheKeysOfBeforeWhileThePublishIsOwedAreThisDevicesOwnReset() {
        // The directory still serves the old key at the old generation, or at
        // the same one (the walk of 2026-11-28).
        XCTAssertEqual(decideOwed(.present(signaturePubkey: theirs, keyGeneration: 1), owed: 2), .publishOwed)
        XCTAssertEqual(decideOwed(.present(signaturePubkey: theirs, keyGeneration: 2), owed: 2), .publishOwed)
        XCTAssertEqual(decideOwed(.present(signaturePubkey: nil, keyGeneration: 2), owed: 2), .publishOwed)
        XCTAssertEqual(decideOwed(.absent, owed: 2), .publishOwed)
        XCTAssertEqual(decideOwed(.unreachable, owed: 2), .land(publish: .skip))
        XCTAssertEqual(
            decideOwed(.present(signaturePubkey: ours, keyGeneration: 2), owed: 2), .land(publish: .skip),
            "the owed publish landed")
    }

    func testAHigherGenerationThanTheOwedAttestationStillWipes() {
        XCTAssertEqual(decideOwed(.present(signaturePubkey: theirs, keyGeneration: 3), owed: 2), .staleKeys)
        XCTAssertEqual(decideOwed(.present(signaturePubkey: nil, keyGeneration: 3), owed: 2), .staleKeys)
    }

    func testWithoutAnOwedRecordTheSameGenerationStillBlocks() {
        XCTAssertEqual(decide(.present(signaturePubkey: theirs, keyGeneration: 2), generation: 2), .mismatch)
    }
}

// MARK: - The token rules (section 3.3)

final class KeyResetAttestationLengthTests: XCTestCase {
    /// ADR-0078 phase 6 took the journal id out of the attestation. A client
    /// that still expects the longer form refuses a reset the server has
    /// already done, and the device then wipes itself.
    func testTheLengthIsTheOneTheServerSends() {
        XCTAssertEqual(KeyResetResult.attestationLength, 145)
    }
}

final class SessionTokenRuleTests: XCTestCase {

    private let now: Int64 = 1_000_000

    func testTheAccessTokenIsUsedWhileMoreThanTwoMinutesRemain() {
        let pair = SessionPair.fixture(accessExpiresAtMs: now + SessionTokenRule.refreshAheadMs + 1)
        XCTAssertEqual(SessionTokenRule.decide(pair: pair, nowMs: now), .useCurrent)
    }

    func testTheAccessTokenIsRefreshedAtTwoMinutesOrLess() {
        let edge = SessionPair.fixture(accessExpiresAtMs: now + SessionTokenRule.refreshAheadMs)
        XCTAssertEqual(SessionTokenRule.decide(pair: edge, nowMs: now), .refreshFirst)
        let expired = SessionPair.fixture(accessExpiresAtMs: now - 1)
        XCTAssertEqual(SessionTokenRule.decide(pair: expired, nowMs: now), .refreshFirst)
    }

    func testWithoutAUsableRefreshCredentialTheTokenIsPresentedAnyway() {
        let none = SessionPair.accessOnly(sessionToken: "tok", sessionExpiresAtMs: now - 1)
        XCTAssertEqual(SessionTokenRule.decide(pair: none, nowMs: now), .noRefreshCredential)
        let expiredRefresh = SessionPair.fixture(accessExpiresAtMs: now - 1, refreshExpiresAtMs: now)
        XCTAssertEqual(SessionTokenRule.decide(pair: expiredRefresh, nowMs: now), .noRefreshCredential)
    }

    func testA401IsReadByItsBody() {
        XCTAssertEqual(
            SessionTokenRule.classify401(body: Data(#"{"error":"key-generation-superseded"}"#.utf8)),
            .keyGenerationSuperseded)
        XCTAssertEqual(
            SessionTokenRule.classify401(body: Data(#"{"error":"refresh-invalid"}"#.utf8)), .refreshInvalid)
        XCTAssertEqual(SessionTokenRule.classify401(body: Data()), .other)
        XCTAssertEqual(SessionTokenRule.classify401(body: Data("invalid credentials".utf8)), .other)
        XCTAssertEqual(SessionTokenRule.classify401(body: Data(#"{"error":"handle-taken"}"#.utf8)), .other)
        XCTAssertEqual(SessionTokenRule.classify401(body: Data(#"["key-generation-superseded"]"#.utf8)), .other)
    }

    func testASupersededGenerationSignsOutAndIsNeverRetried() {
        XCTAssertEqual(
            SessionTokenRule.afterBearer401(meaning: .keyGenerationSuperseded, alreadyRetried: false),
            .signOutSuperseded)
        XCTAssertEqual(
            SessionTokenRule.afterBearer401(meaning: .keyGenerationSuperseded, alreadyRetried: true),
            .signOutSuperseded)
    }

    func testAnyOther401EarnsExactlyOneRefreshAndRetry() {
        XCTAssertEqual(SessionTokenRule.afterBearer401(meaning: .other, alreadyRetried: false), .refreshAndRetry)
        XCTAssertEqual(SessionTokenRule.afterBearer401(meaning: .other, alreadyRetried: true), .report)
        XCTAssertEqual(
            SessionTokenRule.afterBearer401(meaning: .refreshInvalid, alreadyRetried: false), .refreshAndRetry)
        XCTAssertEqual(SessionTokenRule.afterBearer401(meaning: .refreshInvalid, alreadyRetried: true), .report)
    }
}

// MARK: - The token provider

final class SessionTokenProviderTests: XCTestCase {

    private let now: Int64 = 1_000_000

    /// The scripted refresher: `answers` are consumed in order; a refresh
    /// past the script fails as offline.
    private final class Script: @unchecked Sendable {
        private let lock = NSLock()
        private var remaining: [Result<SessionPair, Error>]
        private var calls = 0
        let delayNs: UInt64
        init(_ answers: [Result<SessionPair, Error>], delayNs: UInt64) {
            remaining = answers
            self.delayNs = delayNs
        }
        func next() -> Result<SessionPair, Error>? {
            lock.lock(); defer { lock.unlock() }
            calls += 1
            return remaining.isEmpty ? nil : remaining.removeFirst()
        }
        var count: Int { lock.lock(); defer { lock.unlock() }; return calls }
    }

    /// A provider whose clock and refresher are scripted.
    private func provider(
        pair: SessionPair,
        answers: [Result<SessionPair, Error>],
        delayNs: UInt64 = 0
    ) -> (SessionTokenProvider, () -> Int) {
        let provider = SessionTokenProvider()
        provider.nowMs = { [now] in now }
        let script = Script(answers, delayNs: delayNs)
        provider.refresher = { _ in
            let next = script.next()
            if script.delayNs > 0 { try await Task.sleep(nanoseconds: script.delayNs) }
            guard let next else { throw URLError(.notConnectedToInternet) }
            return try next.get()
        }
        provider.install(pair, accountIdB64: "acct")
        return (provider, { script.count })
    }

    private func superseded() -> Error {
        AuthClientError.http(
            status: 401, endpoint: "/auth/session/refresh", body: #"{"error":"key-generation-superseded"}"#)
    }

    private func invalid() -> Error {
        AuthClientError.http(status: 401, endpoint: "/auth/session/refresh", body: #"{"error":"refresh-invalid"}"#)
    }

    func testALiveTokenIsServedWithoutARefresh() async {
        let (p, calls) = provider(
            pair: .fixture(access: "live", accessExpiresAtMs: now + 600_000), answers: [])
        let outcome = await p.accessToken()
        XCTAssertEqual(outcome, .token("live"))
        XCTAssertEqual(calls(), 0)
    }

    func testAnExpiringTokenIsRefreshedAndTheNewPairInstalled() async {
        let fresh = SessionPair.fixture(access: "fresh", accessExpiresAtMs: now + 900_000, generation: 1)
        let (p, calls) = provider(
            pair: .fixture(access: "stale", accessExpiresAtMs: now + 1_000), answers: [.success(fresh)])
        var announced: [SessionPair] = []
        let announcedLock = NSLock()
        p.onPairRefreshed = { pair, _ in announcedLock.lock(); announced.append(pair); announcedLock.unlock() }
        let outcome = await p.accessToken()
        XCTAssertEqual(outcome, .token("fresh"))
        XCTAssertEqual(calls(), 1)
        XCTAssertEqual(p.current, fresh)
        XCTAssertTrue(p.isKnownAccessToken("stale"), "an earlier token of this session stays recognised")
        XCTAssertTrue(p.isKnownAccessToken("fresh"))
        announcedLock.lock(); defer { announcedLock.unlock() }
        XCTAssertEqual(announced, [fresh])
    }

    func testConcurrentCallersShareOneRefreshInFlight() async {
        let fresh = SessionPair.fixture(access: "fresh", accessExpiresAtMs: now + 900_000)
        let (p, calls) = provider(
            pair: .fixture(access: "stale", accessExpiresAtMs: now - 1),
            answers: [.success(fresh), .success(fresh)], delayNs: 50_000_000)
        async let a = p.accessToken()
        async let b = p.accessToken()
        async let c = p.refresh()
        let (ra, rb, rc) = await (a, b, c)
        XCTAssertEqual(ra, .token("fresh"))
        XCTAssertEqual(rb, .token("fresh"))
        XCTAssertEqual(rc, .refreshed(fresh))
        XCTAssertEqual(calls(), 1, "one refresh in flight at a time")
    }

    func testATransportFailureKeepsTheCurrentToken() async {
        let (p, calls) = provider(pair: .fixture(access: "stale", accessExpiresAtMs: now - 1), answers: [])
        let outcome = await p.accessToken()
        XCTAssertEqual(outcome, .token("stale"), "offline: the caller fails as it does today")
        XCTAssertEqual(calls(), 1)
        XCTAssertFalse(p.isSuperseded)
    }

    func testASupersededGenerationIsReportedOnceAndSticks() async {
        let (p, calls) = provider(
            pair: .fixture(access: "stale", accessExpiresAtMs: now - 1), answers: [.failure(superseded())])
        var fired: [String] = []
        let lock = NSLock()
        p.onSuperseded = { account in lock.lock(); fired.append(account); lock.unlock() }
        let first = await p.accessToken()
        XCTAssertEqual(first, .superseded)
        XCTAssertTrue(p.isSuperseded)
        // No further network call: the session is over.
        let second = await p.accessToken()
        XCTAssertEqual(second, .superseded)
        let third = await p.refresh()
        XCTAssertEqual(third, .superseded)
        XCTAssertEqual(calls(), 1)
        p.noteSuperseded(refused: nil)
        lock.lock(); defer { lock.unlock() }
        XCTAssertEqual(fired, ["acct"], "fired once")
    }

    func testAnInvalidRefreshCredentialIsReportedAndNothingIsWiped() async {
        let (p, _) = provider(
            pair: .fixture(access: "stale", accessExpiresAtMs: now - 1), answers: [.failure(invalid())])
        var fired: [String] = []
        let lock = NSLock()
        p.onRefreshInvalid = { account in lock.lock(); fired.append(account); lock.unlock() }
        let outcome = await p.accessToken()
        XCTAssertEqual(outcome, .invalid)
        XCTAssertFalse(p.isSuperseded)
        lock.lock(); defer { lock.unlock() }
        XCTAssertEqual(fired, ["acct"])
    }

    func testNoRefreshCredentialMeansNoRefresh() async {
        let (p, calls) = provider(
            pair: .accessOnly(sessionToken: "only", sessionExpiresAtMs: now - 1), answers: [])
        let access = await p.accessToken()
        XCTAssertEqual(access, .token("only"))
        let refresh = await p.refresh()
        XCTAssertEqual(refresh, .noCredential)
        XCTAssertEqual(calls(), 0)
    }

    // MARK: The transport hook

    private func request(bearer: String?) -> URLRequest {
        var request = URLRequest(url: URL(string: "https://example.test/x")!)
        if let bearer { request.setValue("Bearer \(bearer)", forHTTPHeaderField: "Authorization") }
        return request
    }

    private func response(_ status: Int, body: String = "") -> (Data, URLResponse) {
        (Data(body.utf8), HTTPURLResponse(
            url: URL(string: "https://example.test/x")!, statusCode: status, httpVersion: nil, headerFields: nil)!)
    }

    func testARequestWithoutASessionBearerPassesThroughUntouched() async throws {
        let (p, _) = provider(pair: .fixture(access: "live", accessExpiresAtMs: now + 600_000), answers: [])
        var seen: [String?] = []
        _ = try await p.perform(request(bearer: nil)) { r in
            seen.append(r.value(forHTTPHeaderField: "Authorization")); return self.response(200)
        }
        _ = try await p.perform(request(bearer: "call-jwt")) { r in
            seen.append(r.value(forHTTPHeaderField: "Authorization")); return self.response(401)
        }
        XCTAssertEqual(seen, [nil, "Bearer call-jwt"])
    }

    func testAStaleSessionBearerIsSwappedForTheCurrentToken() async throws {
        let fresh = SessionPair.fixture(access: "fresh", accessExpiresAtMs: now + 900_000)
        let (p, _) = provider(
            pair: .fixture(access: "stale", accessExpiresAtMs: now + 1_000), answers: [.success(fresh)])
        var seen: [String?] = []
        let (_, resp) = try await p.perform(request(bearer: "stale")) { r in
            seen.append(r.value(forHTTPHeaderField: "Authorization")); return self.response(204)
        }
        XCTAssertEqual(seen, ["Bearer fresh"])
        XCTAssertEqual((resp as? HTTPURLResponse)?.statusCode, 204)
    }

    func testAPlain401OnABearerRouteRefreshesOnceAndRetriesOnce() async throws {
        let fresh = SessionPair.fixture(access: "fresh", accessExpiresAtMs: now + 900_000)
        let (p, calls) = provider(
            pair: .fixture(access: "live", accessExpiresAtMs: now + 600_000), answers: [.success(fresh)])
        var seen: [String?] = []
        let (_, resp) = try await p.perform(request(bearer: "live")) { r in
            seen.append(r.value(forHTTPHeaderField: "Authorization"))
            return seen.count == 1 ? self.response(401) : self.response(200)
        }
        XCTAssertEqual(seen, ["Bearer live", "Bearer fresh"])
        XCTAssertEqual(calls(), 1)
        XCTAssertEqual((resp as? HTTPURLResponse)?.statusCode, 200)

        // A second 401 after the retry is reported, not retried again.
        let (p2, calls2) = provider(
            pair: .fixture(access: "live", accessExpiresAtMs: now + 600_000), answers: [.success(fresh)])
        seen = []
        let (_, again) = try await p2.perform(request(bearer: "live")) { r in
            seen.append(r.value(forHTTPHeaderField: "Authorization")); return self.response(401)
        }
        XCTAssertEqual((again as? HTTPURLResponse)?.statusCode, 401)
        XCTAssertEqual(seen, ["Bearer live", "Bearer fresh"], "one refresh, one retry, then the 401 stands")
        XCTAssertEqual(calls2(), 1)

        // A refresh that fails leaves the 401 as it is, with no retry.
        let (p3, _) = provider(pair: .fixture(access: "live", accessExpiresAtMs: now + 600_000), answers: [])
        seen = []
        let (_, offline) = try await p3.perform(request(bearer: "live")) { r in
            seen.append(r.value(forHTTPHeaderField: "Authorization")); return self.response(401)
        }
        XCTAssertEqual((offline as? HTTPURLResponse)?.statusCode, 401)
        XCTAssertEqual(seen.count, 1)
    }

    func testASupersededBodyOnABearerRouteSignsOutWithoutARetry() async throws {
        let (p, calls) = provider(pair: .fixture(access: "live", accessExpiresAtMs: now + 600_000), answers: [])
        var fired = 0
        let lock = NSLock()
        p.onSuperseded = { _ in lock.lock(); fired += 1; lock.unlock() }
        var sends = 0
        let (_, resp) = try await p.perform(request(bearer: "live")) { _ in
            sends += 1
            return self.response(401, body: #"{"error":"key-generation-superseded"}"#)
        }
        XCTAssertEqual((resp as? HTTPURLResponse)?.statusCode, 401)
        XCTAssertEqual(sends, 1)
        XCTAssertEqual(calls(), 0, "no refresh is attempted")
        XCTAssertTrue(p.isSuperseded)
        lock.lock(); XCTAssertEqual(fired, 1); lock.unlock()

        // Nothing is sent under a superseded session.
        do {
            _ = try await p.perform(request(bearer: "live")) { _ in XCTFail("must not send"); return self.response(200) }
            XCTFail("a superseded session sends nothing")
        } catch {
            XCTAssertTrue(error is SessionSupersededError)
        }
    }
}

// MARK: - The publish a reset owes

final class KeyResetPublishTests: XCTestCase {

    private var record: KeyResetPublishRecord {
        KeyResetPublishRecord(
            attestation: Data(repeating: 1, count: 145), keyGeneration: 2, signedAtMs: 1_000,
            newSignaturePubkey: Data(repeating: 2, count: 32))
    }

    func testEveryStepIsOwedAtFirstWithVerifyAhead() {
        XCTAssertEqual(KeyResetPublish.remaining(record), [.verify, .discovery, .keyPackage, .deviceGroup])
        XCTAssertFalse(KeyResetPublish.isComplete(record))
    }

    func testALandedStepIsNotRepeatedAndVerifyIsNeverRecorded() {
        var r = KeyResetPublish.marking(record, done: .discovery)
        XCTAssertEqual(KeyResetPublish.remaining(r), [.verify, .keyPackage, .deviceGroup])
        r = KeyResetPublish.marking(r, done: .verify)
        XCTAssertEqual(KeyResetPublish.remaining(r), [.verify, .keyPackage, .deviceGroup])
        r = KeyResetPublish.marking(r, done: .deviceGroup)
        XCTAssertEqual(KeyResetPublish.remaining(r), [.verify, .keyPackage])
        r = KeyResetPublish.marking(r, done: .keyPackage)
        XCTAssertEqual(KeyResetPublish.remaining(r), [])
        XCTAssertTrue(KeyResetPublish.isComplete(r))
    }

    func testTheThirtyDayBoundAppliesOnlyWhenAsked() {
        let day: Int64 = 24 * 60 * 60 * 1000
        XCTAssertEqual(
            KeyResetPublish.freshness(signedAtMs: 0, nowMs: 31 * day, requireFresh: true), .signInRequired)
        XCTAssertEqual(KeyResetPublish.freshness(signedAtMs: 0, nowMs: 30 * day, requireFresh: true), .fresh)
        XCTAssertEqual(KeyResetPublish.freshness(signedAtMs: 0, nowMs: 31 * day, requireFresh: false), .fresh)
    }

    func testTheDirectorysAnswersAreReadByTheirCode() {
        func http(_ status: Int, _ body: String) -> Error {
            DiscoveryClientError.http(status: status, endpoint: "/discovery/identity", body: body)
        }
        XCTAssertEqual(
            KeyResetPublish.discoveryOutcome(http(409, #"{"error":"key-generation-not-newer"}"#)), .done)
        XCTAssertEqual(
            KeyResetPublish.discoveryOutcome(http(401, #"{"error":"key-generation-superseded"}"#)), .superseded)
        XCTAssertEqual(
            KeyResetPublish.discoveryOutcome(http(409, #"{"error":"identity-change-needs-attestation"}"#)), .retry)
        XCTAssertEqual(KeyResetPublish.discoveryOutcome(http(503, #"{"error":"key-reset-disabled"}"#)), .retry)
        XCTAssertEqual(KeyResetPublish.discoveryOutcome(URLError(.notConnectedToInternet)), .retry)

        XCTAssertEqual(IdentityUploadRefusal.classify(status: 400, body: #"{"error":"key-reset-attestation-invalid"}"#), .attestationInvalid)
        XCTAssertEqual(
            IdentityUploadRefusal.classify(status: 429, body: #"{"error":"identity-changed-too-recently","retry_after_secs":90}"#),
            .changedTooRecently(retryAfterSecs: 90))
        XCTAssertEqual(IdentityUploadRefusal.classify(status: 503, body: #"{"error":"key-reset-disabled"}"#), .keyResetDisabled)
        XCTAssertEqual(IdentityUploadRefusal.classify(status: 409, body: "conflict"), .other)
        XCTAssertNil(IdentityUploadRefusal.of(URLError(.timedOut)))
    }

    func testTheRecordRoundTripsThroughItsStore() {
        let defaults = UserDefaults(suiteName: "key-reset-\(UUID().uuidString)")!
        let markers = RecoveryMarkers(defaults: defaults)
        XCTAssertNil(markers.publishOwed(accountIdB64: "a"))
        XCTAssertFalse(markers.isPublishOwed(accountIdB64: "a"))
        var r = record
        r.discoveryDone = true
        markers.markPublishOwed(r, accountIdB64: "a")
        XCTAssertEqual(markers.publishOwed(accountIdB64: "a"), r)
        XCTAssertNil(markers.publishOwed(accountIdB64: "b"))
        markers.clear(accountIdB64: "a")
        XCTAssertNil(markers.publishOwed(accountIdB64: "a"))
        // An unreadable record reads as nothing owed and is dropped.
        defaults.set(Data("garbage".utf8), forKey: RecoveryMarkers.publishOwedKey(accountIdB64: "c"))
        XCTAssertNil(markers.publishOwed(accountIdB64: "c"))
        XCTAssertNil(defaults.data(forKey: RecoveryMarkers.publishOwedKey(accountIdB64: "c")))
    }

    func testTheDsRefusalsName503KeyResetDisabled() {
        XCTAssertEqual(
            DsStatementError.from(status: 503, body: #"{"error":"key-reset-disabled"}"#), .keyResetDisabled)
        // ADR-0078 retired the push binding: its old refusal is a plain 503.
        XCTAssertEqual(
            DsStatementError.from(status: 503, body: #"{"error":"push-binding-disabled"}"#),
            .http(status: 503, body: #"{"error":"push-binding-disabled"}"#))
    }

    func testTheConfirmationWordIsTheSameLatinLettersTrimmed() {
        XCTAssertTrue(KeyResetConfirmation.matches("RESET"))
        XCTAssertTrue(KeyResetConfirmation.matches("  RESET\n"))
        XCTAssertFalse(KeyResetConfirmation.matches("reset"))
        XCTAssertFalse(KeyResetConfirmation.matches(""))
        XCTAssertFalse(KeyResetConfirmation.matches("RESET1"))
    }
}

// MARK: - The signed-out device (section 3.5)

@MainActor
final class KeysSignOutTests: XCTestCase {

    private final class Persistence: SessionPersistence {
        var seed: Data? = Data(repeating: 0x5A, count: 64)
        var token: PersistedSessionToken?
        private(set) var deleted: [String] = []
        func hasDeviceKey(accountIdB64: String) -> Bool { true }
        func accountIdentitySeed(accountIdB64: String) -> Data? { seed }
        func exportKey(accountIdB64: String) -> Data? { nil }
        func sessionToken(accountIdB64: String) -> PersistedSessionToken? { token }
        func putSessionToken(_ token: PersistedSessionToken, accountIdB64: String) throws { self.token = token }
        func deleteSessionToken(accountIdB64: String) { deleted.append(accountIdB64) }
    }

    /// Discovery, scripted: what it publishes for the account.
    private final class Directory: AccountDirectory, DeviceRestoreDirectory {
        var published: (key: Data, generation: UInt64)?
        /// The X25519 key and binding the row carries (none by default).
        var publishedX25519: Data?
        var publishedBinding: Data?
        var fetchError: Error?
        var uploadError: Error?
        private(set) var uploads = 0
        private(set) var lastUpload: (
            signaturePubkey: Data, x25519Pubkey: Data, x25519Binding: Data,
            leafAuth: Data?, genesisAttest: Data?, keyResetAttest: Data?
        )?
        func fetchIdentityBundle(accountId: Data, sessionToken: String?) async throws -> IdentityFetchResponse? {
            if let fetchError { throw fetchError }
            guard let published else { return nil }
            return IdentityFetchResponse(
                signaturePubkey: base64Encode(published.key),
                x25519Pubkey: publishedX25519.map { base64Encode($0) } ?? "",
                x25519Binding: publishedBinding.map { base64Encode($0) },
                keyGeneration: published.generation)
        }
        func lookupAccount(username: String, accountId: Data, sessionToken: String) async throws -> Data? { nil }
        func registerUsername(accountId: Data, username: String, sessionToken: String) async throws -> RegisterResult {
            RegisterResult(normalisedUsername: username)
        }
        func publishIdentityBundle(
            accountId: Data, signaturePubkey: Data, x25519Pubkey: Data, x25519Binding: Data,
            leafAuth: Data?, genesisAttest: Data?, keyResetAttest: Data?, sessionToken: String
        ) async throws {
            uploads += 1
            lastUpload = (signaturePubkey, x25519Pubkey, x25519Binding, leafAuth, genesisAttest, keyResetAttest)
            if let uploadError { throw uploadError }
        }
    }

    /// The attestation of an owed reset, accepted as naming generation 1
    /// (the tests' owed record); no JWKS is fetched.
    private final class OwedVerifier: KeyResetAttestationVerifying {
        func verify(
            attestation: Data, accountId: Data, newSignaturePubkey: Data, nowMs: Int64, maxAgeMs: Int64?
        ) async throws -> KeyResetClaims {
            KeyResetClaims(keyGeneration: 1, signedAtMs: 900_000)
        }
    }

    /// Discovery's cool-down refusal of an unproven key change.
    private static let coolDown = DiscoveryClientError.http(
        status: 429, endpoint: "/discovery/identity",
        body: #"{"error":"identity-changed-too-recently","retry_after_secs":1620}"#)

    private final class WipeLog {
        private(set) var accounts: [String] = []
        func note(_ account: String) { accounts.append(account) }
    }

    private let accountId = Data((0..<16).map { UInt8($0) })
    private var accountIdB64: String { base64Encode(accountId) }
    private let seed = Data(repeating: 0x5A, count: 64)
    private var suites: [String] = []

    override func tearDown() async throws {
        for suite in suites { UserDefaults().removePersistentDomain(forName: suite) }
        try await super.tearDown()
    }

    private func defaults(_ name: String) -> UserDefaults {
        let suite = "\(name)-\(UUID().uuidString)"
        suites.append(suite)
        return UserDefaults(suiteName: suite)!
    }

    private struct Harness {
        let repository: AuthRepository
        let tokens: SessionTokenProvider
        let directory: Directory
        let persistence: Persistence
        let wiped: WipeLog
        let store: SessionStore
        let recalls: InMemoryRecallRecordStore
    }

    private func restoredSession(
        refresh: Result<SessionPair, Error>? = nil,
        directory: Directory = Directory(),
        holdsKeys: Bool = true,
        bindingMarks: X25519BindingConfirmedMarks? = nil,
        owed: KeyResetPublishRecord? = nil
    ) -> Harness {
        let store = SessionStore(defaults: defaults("keys-signout"))
        store.save(PersistedSession(accountIdB64: accountIdB64, username: "alice"))
        let persistence = Persistence()
        persistence.token = PersistedSessionToken(pair: .fixture(access: "tok-old", accessExpiresAtMs: 2_000_000))
        let tokens = SessionTokenProvider()
        tokens.nowMs = { 1_000_000 }
        let wiped = WipeLog()
        let recalls = InMemoryRecallRecordStore()
        if !holdsKeys { persistence.seed = nil }
        let repository = AuthRepository(
            sessionStore: store,
            authClientFactory: { NameRouteStub.client(NameRouteStub.scope { _, _, _ in (503, "") }) },
            persistence: persistence,
            nowMs: { 1_000_000 },
            accountDirectory: directory,
            loginHandleBinds: LoginHandleBindLedger(),
            restoreDirectory: directory,
            markers: {
                let markers = RecoveryMarkers(defaults: defaults("keys-signout-markers"))
                if let owed { markers.markPublishOwed(owed, accountIdB64: accountIdB64) }
                return markers
            }(),
            tokenProvider: tokens,
            attestationVerifier: OwedVerifier(),
            wipeAfterKeyReset: { account in wiped.note(account) },
            recallRecords: recalls,
            recallOperations: .unreachable,
            x25519BindingMarks: bindingMarks
                ?? X25519BindingConfirmedMarks(defaults: defaults("keys-signout-binding")),
            earlierKeysInputs: skipEarlierKeysGate
        )
        if let refresh {
            tokens.refresher = { _ in try refresh.get() }
        }
        return Harness(
            repository: repository, tokens: tokens, directory: directory, persistence: persistence,
            wiped: wiped, store: store, recalls: recalls)
    }

    private func waitUntil(_ condition: @MainActor () -> Bool, timeout: TimeInterval = 5) async -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            if condition() { return true }
            try? await Task.sleep(nanoseconds: 20_000_000)
        }
        return condition()
    }

    /// A device that never held the account's keys (signed in, keys not
    /// restored): the existing signed-out screen and the full wipe.
    func testARefreshRefusedAsSupersededShowsTheScreenAndWipesByItself() async {
        let h = restoredSession(
            refresh: .failure(AuthClientError.http(
                status: 401, endpoint: "/auth/session/refresh", body: #"{"error":"key-generation-superseded"}"#)),
            holdsKeys: false)
        // Without the keys the launch state is the sign-in screen; the
        // superseded signal is delivered for the account of the record.
        h.repository.handleKeysSuperseded(accountIdB64: accountIdB64)
        let shown = await waitUntil { h.repository.keysSignOut != nil }
        XCTAssertTrue(shown)
        XCTAssertEqual(h.repository.keysSignOutUsername, "alice")
        let wiped = await waitUntil { h.repository.keysSignOut == .removed }
        XCTAssertTrue(wiped)
        XCTAssertEqual(h.wiped.accounts, [accountIdB64], "the full wipe ran by itself, once")
        XCTAssertNil(h.repository.recall, "no keys, so nothing to take the account back with")
        XCTAssertNil(h.recalls.record)
        XCTAssertNil(h.tokens.current, "the superseded pair is gone")
        XCTAssertEqual(h.directory.uploads, 0, "nothing is published first")
        // "Sign in" dismisses the screen; the session behind it is over.
        h.repository.dismissKeysSignOut()
        XCTAssertNil(h.repository.keysSignOut)
    }

    /// ADR-0074 section 1.1: a device that holds the keys learns of the
    /// reset at launch, deletes what the account kept, and asks.
    func testARefreshRefusedAsSupersededOnADeviceWithKeysAsksWasItYou() async {
        let h = restoredSession(refresh: .failure(AuthClientError.http(
            status: 401, endpoint: "/auth/session/refresh", body: #"{"error":"key-generation-superseded"}"#)))
        XCTAssertEqual(h.repository.state, .session(SessionAccount(accountIdB64: accountIdB64, username: "alice")))
        let shown = await waitUntil { h.repository.recall != nil }
        XCTAssertTrue(shown, "the silent restore refreshes and learns of the reset at launch")
        XCTAssertEqual(h.repository.recall?.username, "alice")
        XCTAssertNil(h.repository.keysSignOut)
        let wiped = await waitUntil { h.wiped.accounts == [self.accountIdB64] }
        XCTAssertTrue(wiped, "the staged wipe ran by itself, once")
        XCTAssertNil(h.tokens.current, "the superseded pair is gone")
        XCTAssertEqual(h.directory.uploads, 0, "nothing is published first")
    }

    func testAPublishedHigherGenerationWithOtherKeysIsStaleKeys() async {
        let directory = Directory()
        directory.published = (Data(repeating: 0xBB, count: 32), 2)
        let h = restoredSession(directory: directory)
        let shown = await waitUntil { h.repository.recall != nil }
        XCTAssertTrue(shown, "the landing rule's stale keys lead to the same staged wipe")
        let wiped = await waitUntil { h.wiped.accounts == [accountIdB64] }
        XCTAssertTrue(wiped)
        XCTAssertNotNil(h.recalls.record)
        XCTAssertEqual(h.directory.uploads, 0, "the old bundle is never uploaded")
    }

    func testAPublishedOtherKeyAtTheSameGenerationIsAMismatchWipedOnTheTap() async {
        let directory = Directory()
        directory.published = (Data(repeating: 0xBB, count: 32), 1)
        let h = restoredSession(directory: directory)
        let shown = await waitUntil { h.repository.keysSignOut == .mismatch }
        XCTAssertTrue(shown)
        try? await Task.sleep(nanoseconds: 100_000_000)
        XCTAssertTrue(h.wiped.accounts.isEmpty, "the anomaly wipes on the tap only")
        XCTAssertEqual(h.directory.uploads, 0)
        h.repository.signOutAfterKeysMismatch()
        let wiped = await waitUntil { h.repository.keysSignOut == .removed }
        XCTAssertTrue(wiped)
        XCTAssertEqual(h.wiped.accounts, [accountIdB64])
    }

    /// Brief 3 (2026-11-28) — a relaunch while this device's own reset is
    /// still owed (the directory's cool-down): the directory serves the keys
    /// of before; the account is kept, nothing is wiped, and the owed
    /// record stays for the publish to run with the same attestation.
    func testARelaunchDuringTheOwedWindowKeepsTheAccount() async {
        let directory = Directory()
        directory.published = (Data(repeating: 0xBB, count: 32), 1)
        let owed = KeyResetPublishRecord(
            attestation: Data(repeating: 0x01, count: 145), keyGeneration: 1, signedAtMs: 900_000,
            newSignaturePubkey: try! Identity.fromSeed(seed: seed).signaturePublicKey())
        directory.uploadError = Self.coolDown
        let h = restoredSession(directory: directory, owed: owed)
        let waiting = await waitUntil { h.repository.keyResetPublishWait != nil }
        XCTAssertTrue(waiting, "the owed publish ran with the same attestation and met the cool-down")
        XCTAssertEqual(h.directory.lastUpload?.keyResetAttest, owed.attestation)
        XCTAssertNil(h.repository.keysSignOut, "never the keys-were-reset or blocking screen")
        XCTAssertNil(h.repository.recall)
        XCTAssertTrue(h.wiped.accounts.isEmpty)
        XCTAssertEqual(h.repository.state, .session(SessionAccount(accountIdB64: accountIdB64, username: "alice")))
        XCTAssertTrue(h.repository.keyResetPublishOwed(accountIdB64: accountIdB64), "the owed record is kept")
    }

    /// The same relaunch, but another device reset the account after this
    /// one: the directory publishes a HIGHER generation than the owed
    /// attestation's. This device's keys are stale; the staged wipe runs.
    func testAHigherGenerationThanTheOwedResetStillWipes() async {
        let directory = Directory()
        directory.published = (Data(repeating: 0xBB, count: 32), 2)
        directory.uploadError = Self.coolDown
        let owed = KeyResetPublishRecord(
            attestation: Data(repeating: 0x01, count: 145), keyGeneration: 1, signedAtMs: 900_000,
            newSignaturePubkey: try! Identity.fromSeed(seed: seed).signaturePublicKey())
        let h = restoredSession(directory: directory, owed: owed)
        let shown = await waitUntil { h.repository.recall != nil }
        XCTAssertTrue(shown)
        let wiped = await waitUntil { h.wiped.accounts == [self.accountIdB64] }
        XCTAssertTrue(wiped)
    }

    func testOurOwnPublishedKeyLandsAndASilentRestoreUploadsNothing() async {
        let directory = Directory()
        directory.published = (try! Identity.fromSeed(seed: seed).signaturePublicKey(), 1)
        let h = restoredSession(directory: directory)
        try? await Task.sleep(nanoseconds: 200_000_000)
        XCTAssertNil(h.repository.keysSignOut)
        XCTAssertEqual(h.directory.uploads, 0, "a silent restore does not re-publish an unchanged key")
        XCTAssertEqual(h.repository.state, .session(SessionAccount(accountIdB64: accountIdB64, username: "alice")))
    }

    // MARK: Security review 2026-11-21 — the X25519 binding of an old row

    /// A directory row that holds this device's keys.
    private func ownRow(binding: Bool) -> Directory {
        let identity = try! Identity.fromSeed(seed: seed)
        let directory = Directory()
        directory.published = (identity.signaturePublicKey(), 1)
        directory.publishedX25519 = identity.x25519PublicKey()
        if binding { directory.publishedBinding = signX25519Binding(accountIdentity: identity) }
        return directory
    }

    func testASilentRestoreRepublishesTheSameKeysWithTheBindingWhenTheRowHasNone() async {
        let marks = X25519BindingConfirmedMarks(defaults: defaults("binding-marks"))
        let h = restoredSession(directory: ownRow(binding: false), bindingMarks: marks)
        let marked = await waitUntil { marks.isConfirmed(accountIdB64: self.accountIdB64) }
        XCTAssertTrue(marked, "a successful re-upload records the binding")
        XCTAssertEqual(h.directory.uploads, 1)
        let identity = try! Identity.fromSeed(seed: seed)
        let upload = h.directory.lastUpload
        XCTAssertEqual(upload?.signaturePubkey, identity.signaturePublicKey(), "the same keys")
        XCTAssertEqual(upload?.x25519Pubkey, identity.x25519PublicKey())
        XCTAssertTrue(verifyX25519Binding(
            binding: upload?.x25519Binding ?? Data(),
            ed25519PublicKey: identity.signaturePublicKey(),
            x25519PublicKey: identity.x25519PublicKey()), "the upload carries a binding that verifies")
        XCTAssertNil(upload?.leafAuth, "a same-key upload names nothing else; discovery keeps what it stores")
        XCTAssertNil(upload?.genesisAttest)
        XCTAssertNil(upload?.keyResetAttest)
        XCTAssertNil(h.repository.keysSignOut)
    }

    func testARowThatCarriesAValidBindingIsRecordedAndNothingIsUploaded() async {
        let marks = X25519BindingConfirmedMarks(defaults: defaults("binding-marks"))
        let h = restoredSession(directory: ownRow(binding: true), bindingMarks: marks)
        let marked = await waitUntil { marks.isConfirmed(accountIdB64: self.accountIdB64) }
        XCTAssertTrue(marked)
        XCTAssertEqual(h.directory.uploads, 0)
    }

    func testAConfirmedBindingIsNotAskedAgain() async {
        let marks = X25519BindingConfirmedMarks(defaults: defaults("binding-marks"))
        marks.markConfirmed(accountIdB64: accountIdB64)
        let h = restoredSession(directory: ownRow(binding: false), bindingMarks: marks)
        try? await Task.sleep(nanoseconds: 300_000_000)
        XCTAssertEqual(h.directory.uploads, 0, "the mark stops the re-upload")
    }

    func testARowWithAnotherX25519KeyIsLeftAlone() async {
        let marks = X25519BindingConfirmedMarks(defaults: defaults("binding-marks"))
        let directory = ownRow(binding: false)
        directory.publishedX25519 = Data(repeating: 0x33, count: 32)
        let h = restoredSession(directory: directory, bindingMarks: marks)
        try? await Task.sleep(nanoseconds: 300_000_000)
        XCTAssertEqual(h.directory.uploads, 0, "keys that are not this device's are the landing rule's business")
        XCTAssertFalse(marks.isConfirmed(accountIdB64: accountIdB64))
    }

    func testAFailedRepublishLeavesTheMarkUnsetForTheNextLaunch() async {
        let marks = X25519BindingConfirmedMarks(defaults: defaults("binding-marks"))
        let directory = ownRow(binding: false)
        directory.uploadError = URLError(.notConnectedToInternet)
        let h = restoredSession(directory: directory, bindingMarks: marks)
        let tried = await waitUntil { h.directory.uploads == 1 }
        XCTAssertTrue(tried)
        try? await Task.sleep(nanoseconds: 100_000_000)
        XCTAssertFalse(marks.isConfirmed(accountIdB64: accountIdB64))
        XCTAssertNil(h.repository.keysSignOut, "nothing on screen changes")
        XCTAssertEqual(h.repository.state, .session(SessionAccount(accountIdB64: accountIdB64, username: "alice")))
    }

    func testAnUnreachableDirectoryLandsTheSessionAndWipesNothing() async {
        let directory = Directory()
        directory.fetchError = URLError(.notConnectedToInternet)
        let h = restoredSession(directory: directory)
        try? await Task.sleep(nanoseconds: 200_000_000)
        XCTAssertNil(h.repository.keysSignOut)
        XCTAssertTrue(h.wiped.accounts.isEmpty)
        XCTAssertEqual(h.repository.state, .session(SessionAccount(accountIdB64: accountIdB64, username: "alice")))
    }

    func testARefreshRefusedAsInvalidSignsOutWithoutAWipe() async {
        let h = restoredSession(refresh: .failure(AuthClientError.http(
            status: 401, endpoint: "/auth/session/refresh", body: #"{"error":"refresh-invalid"}"#)))
        let out = await waitUntil { h.repository.state == .anon(cachedUsername: "alice") }
        XCTAssertTrue(out)
        XCTAssertTrue(h.repository.sessionExpiredNotice)
        XCTAssertNil(h.repository.keysSignOut)
        XCTAssertTrue(h.wiped.accounts.isEmpty, "the keys are still this account's")
        XCTAssertEqual(h.persistence.deleted, [accountIdB64], "the dead pair is dropped")
        h.repository.clearSessionExpiredNotice()
        XCTAssertFalse(h.repository.sessionExpiredNotice)
    }

    func testARefreshedPairReplacesTheLiveSecretsAndIsPersisted() async {
        let fresh = SessionPair.fixture(access: "tok-new", accessExpiresAtMs: 3_000_000, generation: 1)
        let h = restoredSession(refresh: .success(fresh))
        let swapped = await waitUntil { h.repository.identitySecrets?.session == fresh }
        XCTAssertTrue(swapped)
        XCTAssertEqual(h.persistence.token?.sessionToken, "tok-new")
        XCTAssertTrue(h.tokens.isKnownAccessToken("tok-old"))
        XCTAssertNil(h.repository.keysSignOut)
    }
}

// MARK: - Waiting for the directory (UX 15.4, amended 2026-11-12)

final class PublishOwedDisplayTests: XCTestCase {

    private let owed = "recovery_phrase.fresh.publish_owed"
    private let signIn = "recovery_phrase.fresh.sign_in_to_finish"
    private let words = "recovery_phrase.fresh.publish_waiting"
    private let wordless = "account.keys_changed.waiting"

    private func refusal(_ body: String, status: Int = 429) -> Error {
        KeyResetPublishFailed(
            step: "discovery",
            underlying: DiscoveryClientError.http(status: status, endpoint: "/discovery/identity", body: body))
    }

    func testRetryAfterIsReadWhateverNumberTypeTheJsonGave() {
        XCTAssertEqual(IdentityUploadRefusal.retryAfterSecs(NSNumber(value: 90)), 90)
        XCTAssertEqual(IdentityUploadRefusal.retryAfterSecs(NSNumber(value: Int64(3600))), 3600)
        XCTAssertEqual(IdentityUploadRefusal.retryAfterSecs(NSNumber(value: 90.0)), 90)
        XCTAssertEqual(IdentityUploadRefusal.retryAfterSecs(NSNumber(value: 89.2)), 90, "rounded up")
        XCTAssertNil(IdentityUploadRefusal.retryAfterSecs(NSNumber(value: 0)))
        XCTAssertNil(IdentityUploadRefusal.retryAfterSecs(NSNumber(value: -5)))
        XCTAssertNil(IdentityUploadRefusal.retryAfterSecs(NSNumber(value: true)), "a boolean is not a time")
        XCTAssertNil(IdentityUploadRefusal.retryAfterSecs("90"))
        XCTAssertNil(IdentityUploadRefusal.retryAfterSecs(nil))
        // Through the real JSON parser.
        XCTAssertEqual(
            IdentityUploadRefusal.classify(
                status: 429, body: #"{"error":"identity-changed-too-recently","retry_after_secs":2400}"#),
            .changedTooRecently(retryAfterSecs: 2400))
        XCTAssertEqual(
            IdentityUploadRefusal.classify(
                status: 429, body: #"{"error":"identity-changed-too-recently","retry_after_secs":2400.0}"#),
            .changedTooRecently(retryAfterSecs: 2400))
        XCTAssertEqual(
            IdentityUploadRefusal.classify(status: 429, body: #"{"error":"identity-changed-too-recently"}"#),
            .changedTooRecently(retryAfterSecs: nil))
    }

    func testOnlyTheCoolDownWithATimeStartsAWait() {
        let now: Int64 = 5_000_000
        let wait = KeyResetPublishWait.after(
            refusal(#"{"error":"identity-changed-too-recently","retry_after_secs":2400}"#),
            accountIdB64: "acc", nowMs: now)
        XCTAssertEqual(wait, KeyResetPublishWait(accountIdB64: "acc", untilMs: now + 2_400_000))
        // The bare error too (not wrapped by the publish run).
        XCTAssertNotNil(KeyResetPublishWait.after(
            DiscoveryClientError.http(
                status: 429, endpoint: "/discovery/identity",
                body: #"{"error":"identity-changed-too-recently","retry_after_secs":5}"#),
            accountIdB64: "acc", nowMs: now))
        // No readable time: "could not finish" and Try again.
        XCTAssertNil(KeyResetPublishWait.after(
            refusal(#"{"error":"identity-changed-too-recently"}"#), accountIdB64: "acc", nowMs: now))
        XCTAssertNil(KeyResetPublishWait.after(
            refusal(#"{"error":"identity-changed-too-recently","retry_after_secs":"soon"}"#),
            accountIdB64: "acc", nowMs: now))
        // Any other refusal, or a network failure.
        XCTAssertNil(KeyResetPublishWait.after(
            refusal(#"{"error":"key-reset-disabled"}"#, status: 503), accountIdB64: "acc", nowMs: now))
        XCTAssertNil(KeyResetPublishWait.after(
            refusal(#"{"error":"too-many-attempts","retry_after_secs":60}"#), accountIdB64: "acc", nowMs: now))
        XCTAssertNil(KeyResetPublishWait.after(
            KeyResetPublishFailed(step: "discovery", underlying: URLError(.notConnectedToInternet)),
            accountIdB64: "acc", nowMs: now))
        // An absurd time is bounded.
        XCTAssertEqual(
            KeyResetPublishWait.after(
                refusal(#"{"error":"identity-changed-too-recently","retry_after_secs":99999999}"#),
                accountIdB64: "acc", nowMs: 0)?.untilMs,
            Int64(KeyResetPublishWait.maxWaitSecs) * 1000)
    }

    func testMinutesAreRoundedUpAndAtLeastOne() {
        XCTAssertEqual(PublishOwedDisplay.minutes(remainingMs: 2_400_000), 40)
        XCTAssertEqual(PublishOwedDisplay.minutes(remainingMs: 2_399_001), 40)
        XCTAssertEqual(PublishOwedDisplay.minutes(remainingMs: 2_340_001), 40)
        XCTAssertEqual(PublishOwedDisplay.minutes(remainingMs: 2_340_000), 39)
        XCTAssertEqual(PublishOwedDisplay.minutes(remainingMs: 60_001), 2)
        XCTAssertEqual(PublishOwedDisplay.minutes(remainingMs: 60_000), 1)
        XCTAssertEqual(PublishOwedDisplay.minutes(remainingMs: 1), 1)
        XCTAssertEqual(PublishOwedDisplay.minutes(remainingMs: 0), 1)
        XCTAssertEqual(PublishOwedDisplay.minutes(remainingMs: -30_000), 1)
    }

    func testWithoutAWaitTheScreenSaysCouldNotFinishWithTryAgain() {
        let display = PublishOwedDisplay.decide(copyKey: owed, showsWords: true, waitUntilMs: nil, needsSignIn: false, nowMs: 1)
        XCTAssertEqual(display, PublishOwedDisplay(message: .copy(key: owed), showsTryAgain: true, retryDue: false))
    }

    func testDuringTheWaitTheMinutesCountDownWithNoTryAgain() {
        let until: Int64 = 10_000_000
        let early = PublishOwedDisplay.decide(
            copyKey: owed, showsWords: true, waitUntilMs: until, needsSignIn: false, nowMs: until - 2_400_000)
        XCTAssertEqual(early.message, .waiting(key: words, minutes: 40))
        XCTAssertFalse(early.showsTryAgain)
        XCTAssertFalse(early.retryDue)
        let later = PublishOwedDisplay.decide(
            copyKey: owed, showsWords: true, waitUntilMs: until, needsSignIn: false, nowMs: until - 61_000)
        XCTAssertEqual(later.message, .waiting(key: words, minutes: 2))
        let last = PublishOwedDisplay.decide(
            copyKey: owed, showsWords: true, waitUntilMs: until, needsSignIn: false, nowMs: until - 30_000)
        XCTAssertEqual(last.message, .waiting(key: words, minutes: 1))
        XCTAssertFalse(last.retryDue)
    }

    func testTheRetryIsDueOnceTheTimeAndTheMarginArePast() {
        let until: Int64 = 10_000_000
        let atTime = PublishOwedDisplay.decide(copyKey: owed, showsWords: true, waitUntilMs: until, needsSignIn: false, nowMs: until)
        XCTAssertFalse(atTime.retryDue, "the server's time may be rounded down")
        XCTAssertEqual(atTime.message, .waiting(key: words, minutes: 1))
        XCTAssertFalse(atTime.showsTryAgain)
        let due = PublishOwedDisplay.decide(
            copyKey: owed, showsWords: true, waitUntilMs: until, needsSignIn: false, nowMs: until + PublishOwedDisplay.retryMarginMs)
        XCTAssertTrue(due.retryDue)
        XCTAssertFalse(due.showsTryAgain, "the app retries by itself, not the person")
    }

    func testAnAccountWithNoSavedPhraseWaitsWithTheWordlessCopy() {
        let finishing = KeysChangedCopy.publishOwedKey(showsWords: false, needsSignIn: false)
        XCTAssertEqual(finishing, "account.keys_changed.finishing")
        let until: Int64 = 10_000_000
        let waiting = PublishOwedDisplay.decide(
            copyKey: finishing, showsWords: false, waitUntilMs: until, needsSignIn: false, nowMs: until - 2_400_000)
        XCTAssertEqual(waiting.message, .waiting(key: wordless, minutes: 40))
        XCTAssertFalse(waiting.showsTryAgain)
        XCTAssertFalse(waiting.retryDue)
        let due = PublishOwedDisplay.decide(
            copyKey: finishing, showsWords: false, waitUntilMs: until, needsSignIn: false,
            nowMs: until + PublishOwedDisplay.retryMarginMs)
        XCTAssertEqual(due.message, .waiting(key: wordless, minutes: 1))
        XCTAssertTrue(due.retryDue)
        XCTAssertFalse(due.showsTryAgain)
        // No wait: the finishing copy and Try again, as before.
        XCTAssertEqual(
            PublishOwedDisplay.decide(copyKey: finishing, showsWords: false, waitUntilMs: nil, needsSignIn: false, nowMs: 1),
            PublishOwedDisplay(message: .copy(key: finishing), showsTryAgain: true, retryDue: false))
        XCTAssertEqual(PublishOwedDisplay.waitingKey(showsWords: true), words)
        XCTAssertEqual(PublishOwedDisplay.waitingKey(showsWords: false), wordless)
    }

    func testASignInRequiredOutranksTheWait() {
        let display = PublishOwedDisplay.decide(
            copyKey: signIn, showsWords: true, waitUntilMs: 10_000_000, needsSignIn: true, nowMs: 1)
        XCTAssertEqual(display.message, .copy(key: signIn))
        XCTAssertFalse(display.retryDue)
    }
}

// MARK: - The return key on the reset warning (UX 15.1)

final class KeyResetReturnKeyTests: XCTestCase {

    func testTheButtonIsEnabledOnlyWhenNotBusyReadyAndNotWaiting() {
        XCTAssertTrue(KeyResetReturnKey.buttonEnabled(busy: false, canReset: true, waiting: false))
        XCTAssertFalse(KeyResetReturnKey.buttonEnabled(busy: true, canReset: true, waiting: false))
        XCTAssertFalse(KeyResetReturnKey.buttonEnabled(busy: false, canReset: false, waiting: false))
        XCTAssertFalse(KeyResetReturnKey.buttonEnabled(busy: false, canReset: true, waiting: true))
    }

    func testReturnInTheWordFieldDoesWhatTheButtonDoes() {
        XCTAssertEqual(KeyResetReturnKey.action(from: .word, buttonEnabled: true, wordTyped: true), .submit)
        XCTAssertEqual(KeyResetReturnKey.action(from: .word, buttonEnabled: false, wordTyped: true), .nothing)
        XCTAssertEqual(KeyResetReturnKey.action(from: .word, buttonEnabled: false, wordTyped: false), .nothing)
    }

    func testReturnInThePasswordFieldMovesToTheWordUntilItIsTyped() {
        XCTAssertEqual(KeyResetReturnKey.action(from: .password, buttonEnabled: false, wordTyped: false), .focusWord)
        XCTAssertEqual(KeyResetReturnKey.action(from: .password, buttonEnabled: true, wordTyped: true), .submit)
        // The word is typed but the button is not enabled (the password is
        // missing, a wait runs): nothing, as the disabled button.
        XCTAssertEqual(KeyResetReturnKey.action(from: .password, buttonEnabled: false, wordTyped: true), .nothing)
    }
}

// MARK: - The baseline backup of a parked pair (base scenario 4b)

final class BaselineBackupGateTests: XCTestCase {

    func testOnlyARefreshedPairUploadsAndASignOutAnswerSendsNothing() {
        XCTAssertEqual(BaselineBackupGate.decide(.refreshed(.fixture())), .upload)
        XCTAssertEqual(BaselineBackupGate.decide(.failed("offline")), .cacheOnly)
        XCTAssertEqual(BaselineBackupGate.decide(.noCredential), .cacheOnly)
        XCTAssertEqual(BaselineBackupGate.decide(.superseded), .skip)
        XCTAssertEqual(BaselineBackupGate.decide(.revoked), .skip)
        XCTAssertEqual(BaselineBackupGate.decide(.invalid), .skip)
    }

    func testAMintRefusalThatSignsTheDeviceOutIsNotSoft() {
        let body = { (code: String) in Data(#"{"error":"\#(code)"}"#.utf8) }
        XCTAssertEqual(backupHeadMintRefusal(status: 401, body: body("key-generation-superseded")), .signedOut)
        XCTAssertEqual(backupHeadMintRefusal(status: 401, body: body("device-revoked")), .signedOut)
        XCTAssertEqual(backupHeadMintRefusal(status: 401, body: body("refresh-invalid")), .http(401))
        XCTAssertEqual(backupHeadMintRefusal(status: 401, body: Data()), .http(401))
        XCTAssertEqual(backupHeadMintRefusal(status: 503, body: body("key-generation-superseded")), .http(503))
    }
}

// MARK: - The one read of a superseded device (ADR-0074 section 3.3)

final class DeviceGroupJournalOneShotTests: XCTestCase {

    private typealias OneShot = DeviceGroupJournalOneShot

    /// A journal of pages; each row's payload is its own "service envelope"
    /// when it starts with 0x01.
    private final class Journal {
        var pages: [Result<OneShot.Page, OneShot.FetchFailure>]
        private(set) var asked: [Int64] = []
        init(_ pages: [Result<OneShot.Page, OneShot.FetchFailure>]) { self.pages = pages }

        func reader(start: Int64 = 7) -> OneShot.Reader {
            OneShot.Reader(
                startCursor: start,
                fetch: { [self] after in
                    asked.append(after)
                    return try pages.removeFirst().get()
                },
                serviceEnvelope: { $0.first == 0x01 ? $0 : nil })
        }
    }

    private func row(_ id: Int64, envelope: Bool) -> OneShot.Row {
        OneShot.Row(id: id, payload: Data([envelope ? 0x01 : 0x02, UInt8(id)]))
    }

    func testTheReadGoesFromThePersistedCursorToTheHeadAndHandsEveryEnvelopeOver() async {
        let journal = Journal([
            .success(OneShot.Page(rows: [row(8, envelope: false), row(9, envelope: true)], hasMore: true)),
            .success(OneShot.Page(rows: [row(12, envelope: true)], hasMore: false)),
        ])
        var delivered: [Data] = []
        let outcome = await OneShot.drain(reader: journal.reader()) { delivered.append($0) }
        XCTAssertEqual(outcome, .reached, "adopt: the envelope reached the intake")
        XCTAssertEqual(journal.asked, [7, 9], "from the persisted cursor, page by page")
        XCTAssertEqual(delivered, [Data([0x01, 9]), Data([0x01, 12])])
    }

    func testADrainedJournalWithNoEnvelopeReachesTheHeadAndDeliversNothing() async {
        let journal = Journal([.success(OneShot.Page(rows: [row(8, envelope: false)], hasMore: false))])
        var delivered: [Data] = []
        let outcome = await OneShot.drain(reader: journal.reader()) { delivered.append($0) }
        XCTAssertEqual(outcome, .reached, "reset: nothing was held")
        XCTAssertTrue(delivered.isEmpty)
    }

    func testNoStateAndARefusalAreTheirOwnAnswers() async {
        let none = await OneShot.drain(reader: nil) { _ in XCTFail("nothing to deliver") }
        XCTAssertEqual(none, .noState)
        let refused = await OneShot.drain(reader: Journal([.failure(.refused)]).reader()) { _ in }
        XCTAssertEqual(refused, .refused)
    }

    func testNoAnswerIsLaterAndAnEnvelopeAlreadyReadIsStillHandedOver() async {
        let journal = Journal([
            .success(OneShot.Page(rows: [row(8, envelope: true)], hasMore: true)),
            .failure(.noAnswer),
        ])
        var delivered: [Data] = []
        let outcome = await OneShot.drain(reader: journal.reader()) { delivered.append($0) }
        XCTAssertEqual(outcome, .noAnswer)
        XCTAssertEqual(delivered, [Data([0x01, 8])])
    }

    func testAFetchThatHangsPastTheBoundIsNoAnswer() async {
        let reader = OneShot.Reader(
            startCursor: 0,
            fetch: { _ in
                try await Task.sleep(nanoseconds: 5_000_000_000)
                return OneShot.Page(rows: [], hasMore: false)
            },
            serviceEnvelope: { _ in nil })
        let started = Date()
        let outcome = await OneShot.drain(reader: reader, deliver: { _ in }, deadlineMs: 200)
        XCTAssertEqual(outcome, .noAnswer)
        XCTAssertLessThan(Date().timeIntervalSince(started), 2, "the bound ended the read")
    }

    func testThePublishedBoundIsFortySeconds() {
        XCTAssertEqual(OneShot.deadlineMs, 40_000)
    }
}


// MARK: - The X25519 binding rule (security review 2026-11-21)

final class X25519BindingRepublishTests: XCTestCase {
    private let identity = try! Identity.fromSeed(seed: Data(repeating: 0x5A, count: 64))

    private func row(sig: Data? = nil, x: Data? = nil, binding: Data?) -> IdentityFetchResponse {
        IdentityFetchResponse(
            signaturePubkey: base64Encode(sig ?? identity.signaturePublicKey()),
            x25519Pubkey: base64Encode(x ?? identity.x25519PublicKey()),
            x25519Binding: binding.map { base64Encode($0) })
    }

    private func decide(_ bundle: IdentityFetchResponse?, confirmed: Bool = false) -> X25519BindingRepublish.Step {
        X25519BindingRepublish.decide(
            bundle: bundle,
            ownSignaturePubkey: identity.signaturePublicKey(),
            ownX25519Pubkey: identity.x25519PublicKey(),
            alreadyConfirmed: confirmed)
    }

    func testOwnKeysWithoutABindingAreRepublished() {
        XCTAssertEqual(decide(row(binding: nil)), .republish)
    }

    func testABindingThatDoesNotVerifyIsRepublished() {
        XCTAssertEqual(decide(row(binding: Data(repeating: 1, count: 64))), .republish)
    }

    func testAValidBindingIsConfirmed() {
        XCTAssertEqual(decide(row(binding: signX25519Binding(accountIdentity: identity))), .confirmed)
    }

    func testTheMarkSkipsEverything() {
        XCTAssertEqual(decide(row(binding: nil), confirmed: true), .nothing)
    }

    func testNoRowOrOtherKeysDoNothing() {
        XCTAssertEqual(decide(nil), .nothing)
        XCTAssertEqual(decide(row(sig: Data(repeating: 0xBB, count: 32), binding: nil)), .nothing)
        XCTAssertEqual(decide(row(x: Data(repeating: 0x33, count: 32), binding: nil)), .nothing)
    }

    func testTheMarkIsPerAccountAndCleared() {
        let suite = "binding-marks-\(UUID().uuidString)"
        defer { UserDefaults().removePersistentDomain(forName: suite) }
        let marks = X25519BindingConfirmedMarks(defaults: UserDefaults(suiteName: suite)!)
        let account = "acct-\(UUID().uuidString)"
        AccountStoreGate.open(account)
        XCTAssertFalse(marks.isConfirmed(accountIdB64: account))
        marks.markConfirmed(accountIdB64: account)
        XCTAssertTrue(marks.isConfirmed(accountIdB64: account))
        XCTAssertFalse(marks.isConfirmed(accountIdB64: "other"))
        marks.clear(accountIdB64: account)
        XCTAssertFalse(marks.isConfirmed(accountIdB64: account))
    }
}
