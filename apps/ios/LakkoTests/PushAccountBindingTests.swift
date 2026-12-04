// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import XCTest
@testable import Lakko

/// ADR-0042, "A wake is shown only for the signed-in account (amended
/// 2026-09-30)" with ADR-0078 section 3 — the iOS half.
///
/// Covers the gate rule both background paths share
/// (``PushAccountBinding/boundAccount(wakeSubscriptionIdHex:binding:)`` plus
/// the subscription-checked route lookup), the persisted binding, the reverse
/// index keyed by `(account, push_gid)` with two accounts in one group, and
/// Log out / Forget device clearing the binding first and removing delivered
/// notifications. The extension's use of the gate is covered in
/// `NsePushDecryptTests`, the VoIP handler's in `MutedCallRingTests`.
@MainActor
final class PushAccountBindingTests: XCTestCase {

    private var suiteName: String!
    private var defaults: UserDefaults!

    private let subId = Data((0..<16).map { UInt8($0) })
    private var subIdHex: String { PushAccountBinding.hex(subId) }
    private let accountA = "AAAAAAAAAAAAAAAAAAAAAA=="
    private let accountB = "BBBBBBBBBBBBBBBBBBBBBB=="

    override func setUp() {
        super.setUp()
        suiteName = "push-account-binding-\(UUID().uuidString)"
        defaults = UserDefaults(suiteName: suiteName)
    }

    override func tearDown() {
        defaults.removePersistentDomain(forName: suiteName)
        UserDefaults(suiteName: "\(suiteName!)-session")?
            .removePersistentDomain(forName: "\(suiteName!)-session")
        defaults = nil
        super.tearDown()
    }

    // MARK: - The gate

    func testNoBindingRefusesEveryWake() {
        XCTAssertNil(PushAccountBinding.boundAccount(wakeSubscriptionIdHex: subIdHex, binding: nil))
    }

    func testAWakeWithoutSOrWithAMalformedSIsRefused() {
        let binding = PushAccountBinding(accountIdB64: accountA)
        XCTAssertNil(PushAccountBinding.boundAccount(wakeSubscriptionIdHex: nil, binding: binding))
        XCTAssertNil(PushAccountBinding.boundAccount(wakeSubscriptionIdHex: "", binding: binding))
        XCTAssertNil(PushAccountBinding.boundAccount(
            wakeSubscriptionIdHex: String(subIdHex.dropLast()), binding: binding))
        XCTAssertNil(PushAccountBinding.boundAccount(
            wakeSubscriptionIdHex: String(repeating: "z", count: 32), binding: binding))
        // A 32-byte device pseudonym (the retired `d`) is not a subscription id.
        XCTAssertNil(PushAccountBinding.boundAccount(
            wakeSubscriptionIdHex: String(repeating: "e", count: 64), binding: binding))
    }

    func testAWellFormedSYieldsTheBoundAccount() {
        let binding = PushAccountBinding(accountIdB64: accountA)
        XCTAssertEqual(
            PushAccountBinding.boundAccount(wakeSubscriptionIdHex: subIdHex, binding: binding),
            accountA)
        XCTAssertEqual(
            PushAccountBinding.boundAccount(
                wakeSubscriptionIdHex: " \(subIdHex.uppercased())\n", binding: binding),
            accountA)
    }

    func testABindingWithNoAccountRefuses() {
        let binding = PushAccountBinding(accountIdB64: "")
        XCTAssertNil(PushAccountBinding.boundAccount(wakeSubscriptionIdHex: subIdHex, binding: binding))
    }

    func testTheRouteLookupRequiresTheAccountsOwnSubscriptionId() {
        let routes = PushRoutingStore(defaults: defaults)
        let pushGid = String(repeating: "f", count: 64)
        routes.putRouting(
            accountIdB64: accountA, groupIdHex: "aa", secret: Data(repeating: 1, count: 32),
            pushGidHex: pushGid, distributed: true, mintEpoch: 0)
        let held = routes.ensureSubscriptionId(accountIdB64: accountA, pushGidHex: pushGid)
        XCTAssertEqual(held.count, 16)
        XCTAssertEqual(routes.ensureSubscriptionId(accountIdB64: accountA, pushGidHex: pushGid), held,
                       "one id per subscription, kept")
        XCTAssertEqual(
            routes.lookupRoute(
                accountIdB64: accountA, pushGidHex: pushGid,
                subscriptionIdHex: PushAccountBinding.hex(held)),
            "aa")
        XCTAssertNil(routes.lookupRoute(
            accountIdB64: accountA, pushGidHex: pushGid, subscriptionIdHex: subIdHex),
            "a subscription this account does not hold is a miss")
        XCTAssertNil(routes.lookupRoute(
            accountIdB64: accountA, pushGidHex: pushGid, subscriptionIdHex: nil))
        XCTAssertEqual(routes.subscriptionIds(accountIdB64: accountA), [held])

        routes.clear(accountIdB64: accountA)
        XCTAssertTrue(routes.subscriptionIds(accountIdB64: accountA).isEmpty)
    }

    // MARK: - The persisted binding

    func testTheStoreRoundTripsAndOneBindingReplacesTheLast() {
        let store = PushAccountBindingStore(defaults: defaults)
        XCTAssertNil(store.current())

        store.bind(accountIdB64: accountA)
        XCTAssertEqual(store.current(), PushAccountBinding(accountIdB64: accountA))

        store.bind(accountIdB64: accountB)
        XCTAssertEqual(
            store.current(), PushAccountBinding(accountIdB64: accountB),
            "a device has at most one active account")

        store.clear()
        XCTAssertNil(store.current())
    }

    func testTheStoreRefusesAnEmptyAccount() {
        let store = PushAccountBindingStore(defaults: defaults)
        store.bind(accountIdB64: "")
        XCTAssertNil(store.current())
    }

    func testAnUnprovisionedSuiteStoresNothingSoEveryWakeIsRefused() {
        let store = PushAccountBindingStore(defaults: nil)
        store.bind(accountIdB64: accountA)
        XCTAssertNil(store.current())
        XCTAssertNil(PushAccountBinding.boundAccount(
            wakeSubscriptionIdHex: subIdHex, binding: store.current()))
    }

    // MARK: - The reverse index, per account

    func testTwoAccountsInOneGroupEachKeepTheirOwnRoute() {
        let routes = PushRoutingStore(defaults: defaults)
        let pushGid = String(repeating: "f", count: 64)
        let groupA = String(repeating: "1", count: 64)
        let groupB = String(repeating: "2", count: 64)
        let secret = Data(repeating: 0x44, count: 32)

        routes.putRouting(
            accountIdB64: accountA, groupIdHex: groupA, secret: secret, pushGidHex: pushGid,
            distributed: true, mintEpoch: 0)
        routes.putRouting(
            accountIdB64: accountB, groupIdHex: groupB, secret: secret, pushGidHex: pushGid,
            distributed: true, mintEpoch: 0)

        // The second write did not replace the first: each account reads its own.
        XCTAssertEqual(routes.lookupRoute(accountIdB64: accountA, pushGidHex: pushGid), groupA)
        XCTAssertEqual(routes.lookupRoute(accountIdB64: accountB, pushGidHex: pushGid), groupB)
        // An account with no row misses, whoever else holds one.
        XCTAssertNil(routes.lookupRoute(accountIdB64: "CCCCCCCCCCCCCCCCCCCCCC==", pushGidHex: pushGid))
    }

    func testARouteDeleteIsScopedToTheAccount() {
        let routes = PushRoutingStore(defaults: defaults)
        let pushGid = String(repeating: "f", count: 64)
        let secret = Data(repeating: 0x44, count: 32)
        routes.putRouting(
            accountIdB64: accountA, groupIdHex: "aa", secret: secret, pushGidHex: pushGid,
            distributed: true, mintEpoch: 0)
        routes.putRouting(
            accountIdB64: accountB, groupIdHex: "bb", secret: secret, pushGidHex: pushGid,
            distributed: true, mintEpoch: 0)

        routes.removeRoute(accountIdB64: accountA, pushGidHex: pushGid)
        XCTAssertNil(routes.lookupRoute(accountIdB64: accountA, pushGidHex: pushGid))
        XCTAssertEqual(routes.lookupRoute(accountIdB64: accountB, pushGidHex: pushGid), "bb")

        routes.clear(accountIdB64: accountB)
        XCTAssertNil(routes.lookupRoute(accountIdB64: accountB, pushGidHex: pushGid))
    }

    func testTheLookupIgnoresTheCaseOfThePushGid() {
        let routes = PushRoutingStore(defaults: defaults)
        let pushGid = String(repeating: "f", count: 64)
        routes.putRouting(
            accountIdB64: accountA, groupIdHex: "aa", secret: Data(repeating: 1, count: 32),
            pushGidHex: pushGid, distributed: true, mintEpoch: 0)
        XCTAssertEqual(routes.lookupRoute(accountIdB64: accountA, pushGidHex: pushGid.uppercased()), "aa")
    }

    // MARK: - Log out and Forget device

    func testLogoutClearsTheBindingFirstAndRemovesDeliveredNotifications() {
        let store = PushAccountBindingStore(defaults: defaults)
        store.bind(accountIdB64: accountA)
        let persistence = FakePersistence()
        var bindingAtRemoval: PushAccountBinding?? = .none
        var tokensDeletedAtRemoval: [String]?
        var removals = 0
        let repo = makeRepository(persistence: persistence, binding: store) {
            removals += 1
            bindingAtRemoval = .some(store.current())
            tokensDeletedAtRemoval = persistence.deletedTokens
        }
        XCTAssertEqual(repo.signedInAccountIdB64, accountA)

        repo.logout()

        XCTAssertNil(store.current(), "the binding is gone")
        XCTAssertEqual(removals, 1, "delivered notifications removed")
        XCTAssertEqual(bindingAtRemoval, .some(nil), "the binding was cleared before anything else")
        XCTAssertEqual(tokensDeletedAtRemoval, [], "before the session token was dropped")
        XCTAssertNil(repo.signedInAccountIdB64)
    }

    func testEndSessionAfterWipeClearsTheBindingFirstAndRemovesDeliveredNotifications() {
        let store = PushAccountBindingStore(defaults: defaults)
        store.bind(accountIdB64: accountA)
        let persistence = FakePersistence()
        let sessionStore = makeSessionStore()
        var bindingAtRemoval: PushAccountBinding?? = .none
        var markerAtRemoval: PersistedSession?
        var removals = 0
        let repo = makeRepository(
            persistence: persistence, binding: store, sessionStore: sessionStore
        ) {
            removals += 1
            bindingAtRemoval = .some(store.current())
            markerAtRemoval = sessionStore.load()
        }

        repo.endSessionAfterLocalWipe()

        XCTAssertNil(store.current())
        XCTAssertEqual(removals, 1)
        XCTAssertEqual(bindingAtRemoval, .some(nil))
        XCTAssertNotNil(markerAtRemoval, "before the on-device wipe started")
        XCTAssertNil(sessionStore.load(), "the wipe still ran")
    }

    // MARK: - Fixtures

    private final class FakePersistence: SessionPersistence {
        private(set) var deletedTokens: [String] = []
        func hasDeviceKey(accountIdB64: String) -> Bool { true }
        func accountIdentitySeed(accountIdB64: String) -> Data? { Data(repeating: 0x5A, count: 64) }
        func exportKey(accountIdB64: String) -> Data? { Data(repeating: 0xE7, count: 32) }
        func sessionToken(accountIdB64: String) -> PersistedSessionToken? {
            PersistedSessionToken(sessionToken: "tok-live", sessionExpiresAtMs: 2_000_000)
        }
        func putSessionToken(_ token: PersistedSessionToken, accountIdB64: String) throws {}
        func deleteSessionToken(accountIdB64: String) { deletedTokens.append(accountIdB64) }
    }

    private final class NoDirectory: AccountDirectory {
        func registerUsername(accountId: Data, username: String, sessionToken: String) async throws -> RegisterResult {
            throw AuthClientError.argument("discovery must not be reached")
        }
        func publishIdentityBundle(
            accountId: Data, signaturePubkey: Data, x25519Pubkey: Data, x25519Binding: Data,
            leafAuth: Data?, genesisAttest: Data?, keyResetAttest: Data?, sessionToken: String
        ) async throws {
            throw AuthClientError.argument("discovery must not be reached")
        }
    }

    private func makeSessionStore() -> SessionStore {
        let store = SessionStore(defaults: UserDefaults(suiteName: "\(suiteName!)-session")!)
        store.save(PersistedSession(accountIdB64: accountA, username: "alice"))
        return store
    }

    private func makeRepository(
        persistence: FakePersistence,
        binding: PushAccountBindingStore,
        sessionStore: SessionStore? = nil,
        removeDeliveredNotifications: @escaping () -> Void
    ) -> AuthRepository {
        AuthRepository(
            sessionStore: sessionStore ?? makeSessionStore(),
            authClientFactory: { Offline.auth() },
            persistence: persistence,
            nowMs: { 1_000_000 },
            accountDirectory: NoDirectory(),
            restoreDirectory: OfflineRestoreDirectory(),
            pushBinding: binding,
            removeDeliveredNotifications: removeDeliveredNotifications,
            earlierKeysInputs: skipEarlierKeysGate
        )
    }
}

/// 2026-12-04 — a wake for a subscription the signed-in account does not hold
/// (an account that used this device before), and the device-level list of
/// unsubscribes the device owes push-gw.
@MainActor
final class ForeignPushWakeTests: XCTestCase {

    private var suiteName: String!
    private var defaults: UserDefaults!
    private let accountA = "AAAAAAAAAAAAAAAAAAAAAA=="
    private let accountB = "BBBBBBBBBBBBBBBBBBBBBB=="
    private let gidOne = String(repeating: "1", count: 64)
    private let gidTwo = String(repeating: "2", count: 64)

    override func setUp() {
        super.setUp()
        suiteName = "foreign-push-wake-\(UUID().uuidString)"
        defaults = UserDefaults(suiteName: suiteName)
    }

    override func tearDown() {
        defaults.removePersistentDomain(forName: suiteName)
        defaults = nil
        super.tearDown()
    }

    private func id(_ byte: UInt8) -> Data { Data(repeating: byte, count: 16) }

    func testAWakeForAnotherAccountsSubscriptionIsForeign() {
        let routes = PushRoutingStore(defaults: defaults)
        let mine = routes.ensureSubscriptionId(accountIdB64: accountA, pushGidHex: gidOne)
        let theirs = routes.ensureSubscriptionId(accountIdB64: accountB, pushGidHex: gidOne)
        let binding = PushAccountBinding(accountIdB64: accountA)
        let held = { routes.subscriptionIds(accountIdB64: $0) }

        XCTAssertNil(ForeignPushWake.subscription(
            wakeSubscriptionIdHex: PushAccountBinding.hex(mine), binding: binding, heldIds: held))
        XCTAssertEqual(ForeignPushWake.subscription(
            wakeSubscriptionIdHex: PushAccountBinding.hex(theirs).uppercased(), binding: binding, heldIds: held),
            PushAccountBinding.hex(theirs))
        XCTAssertEqual(ForeignPushWake.subscription(
            wakeSubscriptionIdHex: PushAccountBinding.hex(id(9)), binding: binding, heldIds: held),
            PushAccountBinding.hex(id(9)), "an id no account here holds is foreign")
    }

    func testWithNoAccountSignedInEveryWellFormedWakeIsForeign() {
        let hex = PushAccountBinding.hex(id(7))
        XCTAssertEqual(ForeignPushWake.subscription(
            wakeSubscriptionIdHex: hex, binding: nil, heldIds: { _ in [] }), hex)
    }

    func testAWakeWithoutAWellFormedSIsNotForeign() {
        let binding = PushAccountBinding(accountIdB64: accountA)
        XCTAssertNil(ForeignPushWake.subscription(wakeSubscriptionIdHex: nil, binding: binding, heldIds: { _ in [] }))
        XCTAssertNil(ForeignPushWake.subscription(wakeSubscriptionIdHex: "zz", binding: nil, heldIds: { _ in [] }))
    }

    func testTheOwedListSurvivesTheAccountWipe() {
        let routes = PushRoutingStore(defaults: defaults)
        let sub = routes.ensureSubscriptionId(accountIdB64: accountA, pushGidHex: gidOne)
        let owed = OwedPushUnsubscribes(defaults: defaults)
        owed.add(routes.subscriptionIds(accountIdB64: accountA))
        routes.clear(accountIdB64: accountA)

        XCTAssertTrue(routes.subscriptionIds(accountIdB64: accountA).isEmpty)
        XCTAssertEqual(owed.all(), [sub], "the wipe leaves the device-level list")
    }

    func testAStashedWipeGoesToTheOwedList() {
        let owed = OwedPushUnsubscribes(defaults: defaults)
        PendingPushUnsubscribes.stash([id(3), id(3)], owed: owed)
        XCTAssertEqual(owed.all(), [id(3)])
    }

    func testTheOwedListIsBoundedOldestFirst() {
        let owed = OwedPushUnsubscribes(defaults: defaults)
        for n in 0..<(OwedPushUnsubscribes.limit + 2) {
            var bytes = Data(repeating: 0, count: 14)
            bytes.append(UInt8(n >> 8))
            bytes.append(UInt8(n & 0xff))
            owed.add([bytes], nowMs: Int64(1_000 + n))
        }
        let all = owed.all()
        XCTAssertEqual(all.count, OwedPushUnsubscribes.limit)
        XCTAssertEqual(all.first?.suffix(2), Data([0, 2]), "the two oldest were dropped")
    }

    func testARetryKeepsWhatFailedAndDropsWhatPushGwAnswered() async {
        let owed = OwedPushUnsubscribes(defaults: defaults)
        owed.add([id(1), id(2), id(3)], nowMs: 1)
        struct Offline: Error {}
        var sent: [Data] = []
        await OwedPushUnsubscribes.retry(
            owed.all(), owed: owed, heldBySignedIn: [id(3)]
        ) { subId in
            sent.append(subId)
            if subId == self.id(2) { throw Offline() }
        }
        XCTAssertEqual(sent, [id(1), id(2)], "the signed-in account's own id is never sent")
        XCTAssertEqual(owed.all(), [id(2)], "a failure stays owed; an answered or held id leaves")

        // The next run (a session landed) sends the rest.
        await OwedPushUnsubscribes.retry(owed.all(), owed: owed, heldBySignedIn: []) { _ in }
        XCTAssertTrue(owed.all().isEmpty)
    }

    func testOnlyMarkedNotificationsAreTakenDown() {
        let ids = LakkoForeignWakeNotification.identifiers([
            (identifier: "a", userInfo: [LakkoForeignWakeNotification.userInfoKey: true]),
            (identifier: "b", userInfo: [LakkoQuietNotification.userInfoKey: true]),
            (identifier: "c", userInfo: [:]),
        ])
        XCTAssertEqual(ids, ["a"])
    }
}
