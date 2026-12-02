// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import Foundation
import LakkoCore

// ADR-0078 section 7 (as built 2026-11-30) — the reset filter, the client
// half (R1 of the 2026-11-30 brief: a sealed reset's conversations come back
// within 3 minutes, at any scale).
//
// While the app is in the foreground, and once on every return to it, this
// device fetches the reset filters of the periods it has not seen
// (`GET /transparency/reset-filters/since/{held}`, or `.../latest` when it
// holds no head), verifies them against the transparency operator key and
// the witness keys it pins for the key-transparency checks, keeps the new
// head per account, and tests the account username hash of every person it
// knows. Only a hit leads to a directory fetch: the existing identity check
// of that one person, which accepts a sealed reset (ADR-0073 R.2). No request
// names an account, so the server learns nothing about who is whose contact.
//
// After an absence longer than the filters reach back (`checkContactsOnce`),
// every known person is checked once. A refused batch keeps the lazy checks
// (opening a one-to-one, before a send) and is logged without identifiers.

/// The verified head this device keeps per account: the last period and the
/// chain value through it. Public values, not secret.
struct ResetFilterHeadStore {
    static let prefix = "lakko.reset-filter-head.v1."

    struct Held: Codable, Equatable {
        let period: UInt64
        let chainB64: String
    }

    let defaults: UserDefaults

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
    }

    func read(accountIdB64: String) -> FfiResetFilterHead? {
        guard let data = defaults.data(forKey: Self.prefix + accountIdB64),
              let held = try? JSONDecoder().decode(Held.self, from: data),
              let chain = base64Decode(held.chainB64), chain.count == 32 else { return nil }
        return FfiResetFilterHead(period: held.period, chain: chain)
    }

    /// Kept behind the account's store gate: a sealed account takes no late
    /// write.
    func write(_ head: FfiResetFilterHead, accountIdB64: String) {
        guard let gate = AccountStoreGate.enter(accountIdB64) else { return }
        defer { gate.leave() }
        let held = Held(period: head.period, chainB64: base64Encode(head.chain))
        defaults.set(try? JSONEncoder().encode(held), forKey: Self.prefix + accountIdB64)
    }

    func clear(accountIdB64: String) {
        defaults.removeObject(forKey: Self.prefix + accountIdB64)
    }
}

/// One person this device knows: the account id the filter is tested with,
/// and the key a roster names them by (`nil` for a contact checked by pin).
struct ResetFilterPerson: Equatable {
    let accountId: Data
    let heldKeyB64: String?
}

/// What one verified batch says, as the watch uses it.
struct ResetFilterVerdict {
    let head: FfiResetFilterHead
    /// The server holds later periods than this batch carried.
    let more: Bool
    /// The indexes of `usernameHashes` the batch's filters hit.
    let hits: ([Data]) -> [UInt32]
}

/// How one pass of the watch ended (for tests and the log).
enum ResetFilterPassOutcome: Equatable {
    /// The transparency integration is off on this build.
    case off
    /// Nothing closed yet at the server.
    case nothingYet
    /// Verified; `checked` people were put through the identity check.
    case verified(checked: Int)
    /// A batch was refused (its frozen code); the lazy checks stay.
    case refused(code: String)
    /// No answer from the server.
    case unreachable
}

@MainActor
final class ResetFilterWatch {
    static let shared = ResetFilterWatch()

    /// At most this many batches per pass (a batch spans up to a day of
    /// periods; chosen).
    static let maxBatchesPerPass = 16

    struct Ports {
        /// `nil` since: the latest period. `nil` answer: 404.
        var fetch: (_ since: UInt64?) async throws -> Data?
        var verify: (_ batch: Data, _ held: FfiResetFilterHead?, _ nowSecs: UInt64) throws -> ResetFilterVerdict
        /// Every person this device holds a pin for or meets in a roster.
        var people: () -> [ResetFilterPerson]
        /// The identity check of one person (the R.2 path).
        var check: (ResetFilterPerson) async -> Void
        var nowSecs: () -> UInt64
    }

    private var running = false

    /// Fired to run a pass now (a return to the foreground).
    let wakeSignal = NetworkReturnSignal()

    /// A pass now: the app came back to the foreground.
    func wake() { wakeSignal.fire() }

    /// R1 — the foreground loop for the signed-in account: a pass at once,
    /// then every reset-filter period (`resetFilterPeriodSecs()`), and at
    /// once on a return to the foreground or of the network. Nothing runs
    /// in the background, or when the transparency integration is off.
    func runLoop(accountIdB64: String, chat: ChatRepository, isForeground: @escaping () -> Bool) async {
        guard let ports = Self.livePorts(chat: chat) else {
            NSLog("[reset-filter] off on this build: the lazy identity checks stay")
            return
        }
        while !Task.isCancelled {
            let since = wakeSignal.current
            if isForeground() {
                await pass(accountIdB64: accountIdB64, ports: ports)
            }
            await ConnectionState.sleepUnlessWoken(
                ms: resetFilterPeriodSecs() * 1_000, wake: wakeSignal, wakeSince: since)
        }
    }

    /// Whether the watch can run on this build: the transparency service and
    /// its operator key are configured.
    nonisolated static var isConfigured: Bool {
        TransparencyConfig.baseUrl != nil && TransparencyConfig.pinnedOperatorKey != nil
    }

    /// One pass for `accountIdB64`. Never throws.
    @discardableResult
    func pass(accountIdB64: String, ports: Ports, store: ResetFilterHeadStore = ResetFilterHeadStore())
        async -> ResetFilterPassOutcome {
        guard !running else { return .nothingYet }
        running = true
        defer { running = false }
        return await Self.run(accountIdB64: accountIdB64, ports: ports, store: store)
    }

    /// The pass itself, without the in-flight latch (tests call it directly).
    static func run(accountIdB64: String, ports: Ports, store: ResetFilterHeadStore) async -> ResetFilterPassOutcome {
        var held = store.read(accountIdB64: accountIdB64)
        var checked = 0
        var checkedEveryone = false
        func checkEveryone() async {
            guard !checkedEveryone else { return }
            checkedEveryone = true
            for person in ports.people() {
                await ports.check(person)
                checked += 1
            }
        }
        if case .checkContactsOnce = resetFilterCatchUp(heldPeriod: held?.period, nowUnixSecs: ports.nowSecs()) {
            // Away longer than the filters reach back: everyone once, then
            // from the head.
            await checkEveryone()
            held = nil
            store.clear(accountIdB64: accountIdB64)
        }
        var verifiedAny = false
        for _ in 0..<maxBatchesPerPass {
            let batch: Data?
            do {
                batch = try await ports.fetch(held?.period)
            } catch {
                return verifiedAny ? .verified(checked: checked) : .unreachable
            }
            guard let batch else { return verifiedAny ? .verified(checked: checked) : .nothingYet }
            let verdict: ResetFilterVerdict
            do {
                verdict = try ports.verify(batch, held, ports.nowSecs())
            } catch {
                let code = Self.code(of: error)
                NSLog("[reset-filter] a batch was refused (%@); the lazy checks stay", code)
                if code == "gap" {
                    // The server no longer serves the periods after the held
                    // one: everyone once, then from the head next pass.
                    store.clear(accountIdB64: accountIdB64)
                    await checkEveryone()
                }
                return .refused(code: code)
            }
            verifiedAny = true
            store.write(verdict.head, accountIdB64: accountIdB64)
            held = verdict.head
            if !checkedEveryone {
                let people = ports.people()
                let hashes = people.map { accountUsernameHash(accountId: $0.accountId) }
                for index in verdict.hits(hashes) where Int(index) < people.count {
                    await ports.check(people[Int(index)])
                    checked += 1
                }
            }
            if !verdict.more { break }
        }
        return .verified(checked: checked)
    }

    /// The frozen code of a reset-filter refusal ("<code>: <reason>").
    nonisolated static func code(of error: Error) -> String {
        if let ffi = error as? FfiError, case .ResetFilter(let message) = ffi {
            return message.split(separator: ":", maxSplits: 1).first.map(String.init) ?? "resetFilter"
        }
        return String(describing: type(of: error))
    }

    /// The ports the app uses: the transparency client, the pinned keys, and
    /// the chat layer's people and identity check.
    static func livePorts(chat: ChatRepository) -> Ports? {
        guard let client = TransparencyClient.forOptionalConfig(),
              let operatorKey = TransparencyConfig.pinnedOperatorKey else { return nil }
        let witnessKeys = TransparencyConfig.pinnedWitnessKeys
        let threshold = UInt32(clamping: TransparencyConfig.witnessThreshold)
        return Ports(
            fetch: { try await client.fetchResetFilters(since: $0) },
            verify: { batch, held, now in
                let result = try verifyResetFilterBatch(
                    batch: batch, held: held, operatorKey: operatorKey, witnessKeys: witnessKeys,
                    witnessThreshold: threshold, nowUnixSecs: now)
                return ResetFilterVerdict(
                    head: result.head(), more: result.more(), hits: { result.hits(usernameHashes: $0) })
            },
            people: { [weak chat] in chat?.resetFilterPeople() ?? [] },
            check: { [weak chat] person in await chat?.checkResetFilterPerson(person) },
            nowSecs: { UInt64(max(0, Date().timeIntervalSince1970)) })
    }
}

extension ChatRepository {
    /// R1 — every person this device knows: each account it holds a pin
    /// for, and each roster person of a held conversation whose account id
    /// is known (a contact row or the member's profile). One entry per
    /// account; a roster key is kept when known.
    func resetFilterPeople() -> [ResetFilterPerson] {
        var byAccount: [Data: ResetFilterPerson] = [:]
        for accountIdB64 in readmissionPins().allPins().keys {
            guard let id = base64Decode(accountIdB64), id.count == 16 else { continue }
            byAccount[id] = ResetFilterPerson(accountId: id, heldKeyB64: nil)
        }
        let own = currentAccountId
        let contacts = readmissionContactsProvider()
        for record in groups.values {
            guard let ownPerson = AuthorIdentity.own(group: record.group),
                  let members = try? record.group.members() else { continue }
            let candidates = DeviceReadmission.readmissionCandidates(
                rosterPersonKeysB64: PersonKey.people(members).map { base64Encode($0) },
                ownPersonKeyB64: ownPerson,
                contacts: contacts,
                profileAccountIdOf: { ProfileDirectory.shared.accountId(signatureKeyB64: $0) })
            for candidate in candidates where candidate.accountId != own {
                if byAccount[candidate.accountId]?.heldKeyB64 == nil {
                    byAccount[candidate.accountId] = ResetFilterPerson(
                        accountId: candidate.accountId, heldKeyB64: candidate.rosterKeyB64)
                }
            }
        }
        if let own { byAccount[own] = nil }
        return byAccount.values.sorted { $0.accountId.lexicographicallyPrecedes($1.accountId) }
    }

    /// R1 — a hit: the person's identity is checked now, through the gate
    /// that accepts a sealed reset (an accepted reset fires ``ResetEvents``,
    /// which moves the conversations). Silent whatever it answers.
    func checkResetFilterPerson(_ person: ResetFilterPerson) async {
        _ = try? await identityGateClient().checkContactIdentity(
            accountId: person.accountId, heldKeyB64: person.heldKeyB64)
    }
}
