// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import Foundation
import UserNotifications

/// Which account this device registered for push.
///
/// ADR-0042, "A wake is shown only for the signed-in account (amended
/// 2026-09-30)", with ADR-0078 section 3. A device has at most one active
/// account, and a background wake is handled only for it. There is no device
/// pseudonym any more: every wake carries `s`, the push-gw subscription id it
/// was delivered for, and the subscription ids live in the bound account's
/// route rows (``PushRoutingStore/subscriptionId(accountIdB64:pushGidHex:)``).
/// This record names the bound account, where the two background paths can
/// read it: the notification service extension (a separate process, hence
/// the App Group suite) and the VoIP handler in the app.
///
/// ## The rule
///
/// A wake is handled only when a binding exists, the wake carries a
/// well-formed `s`, and the bound account's route row for the wake's `g`
/// holds that same id. The account used is the BOUND account. Everything else
/// is refused: the extension shows its generic line with no content, and the
/// VoIP handler reports and immediately ends a nameless placeholder call.
///
/// ## Lifetime
///
/// Written when push is set up for the signed-in account
/// (``PushSubscriber/subscribe(accountIdB64:stillSignedIn:)``). Log out and
/// Forget device clear it FIRST, before anything else they do, so a wake that
/// lands while the rest of sign-out is still running already finds nothing to
/// decrypt as.
///
/// Foundation-only, so it compiles into the notification service extension as
/// a sibling source (see `project.yml`).
public struct PushAccountBinding: Equatable {
    /// The account key every per-account store uses (standard base64).
    public let accountIdB64: String

    public init(accountIdB64: String) {
        self.accountIdB64 = accountIdB64
    }

    /// The account a wake may be handled for, or `nil` when it may not.
    ///
    /// `nil` when there is no binding, or the wake carries no `s` or a
    /// malformed one. The caller must still require the bound account's route
    /// row to hold the same id (``PushRoutingStore/lookupRoute(accountIdB64:pushGidHex:subscriptionIdHex:)``).
    public static func boundAccount(
        wakeSubscriptionIdHex: String?,
        binding: PushAccountBinding?
    ) -> String? {
        guard let binding, !binding.accountIdB64.isEmpty,
              wakeSubscriptionIdHex.flatMap(normalizedSubscriptionIdHex) != nil else {
            return nil
        }
        return binding.accountIdB64
    }

    /// Trim + lowercase, then require exactly 32 hex characters (16 bytes).
    /// `nil` otherwise, so a malformed `s` can never match anything.
    public static func normalizedSubscriptionIdHex(_ hex: String) -> String? {
        let lowered = hex.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard lowered.count == 32,
              lowered.unicodeScalars.allSatisfy({ ("0"..."9").contains($0) || ("a"..."f").contains($0) })
        else {
            return nil
        }
        return lowered
    }

    /// Lowercase hex of raw bytes.
    public static func hex(_ bytes: Data) -> String {
        bytes.map { String(format: "%02x", $0) }.joined()
    }
}

/// The persisted binding, in the App Group suite both background paths read.
///
/// One row, overwritten on every bind: a device has at most one active
/// account. A `nil` suite (unprovisioned App Group) stores nothing and reads
/// nothing, so every wake is refused — the fail-closed direction.
public struct PushAccountBindingStore {

    /// Storage key: the bound account id. v2 since ADR-0078 (v1 carried a
    /// device pseudonym beside it).
    static let key = "me.lakko.push-account-binding.v2"

    private let defaults: UserDefaults?

    public init(defaults: UserDefaults?) {
        self.defaults = defaults
    }

    /// The store over the App Group suite, as the app and the extension use it.
    public static var live: PushAccountBindingStore {
        PushAccountBindingStore(defaults: SharedStorage.sharedDefaults())
    }

    /// Record that push is set up for `accountIdB64`.
    public func bind(accountIdB64: String) {
        guard !accountIdB64.isEmpty else { return }
        defaults?.set(accountIdB64, forKey: Self.key)
    }

    /// The current binding, or `nil` when none is recorded.
    public func current() -> PushAccountBinding? {
        guard let account = defaults?.string(forKey: Self.key), !account.isEmpty else {
            return nil
        }
        return PushAccountBinding(accountIdB64: account)
    }

    /// Drop the binding. Log out and Forget device call this first.
    public func clear() {
        defaults?.removeObject(forKey: Self.key)
    }
}

// MARK: - A wake for a subscription this account does not hold

/// A wake whose subscription no account signed in here holds (2026-12-04).
///
/// push-gw keeps a row per subscription and knows no account (ADR-0078
/// section 3), so a row an earlier account on this device left behind (its
/// sign-out could not reach push-gw, or the device signed in as someone else
/// without signing out) keeps waking this device for that account. Such a
/// wake is shown as nothing the person can read, and its id is owed an
/// unsubscribe (``OwedPushUnsubscribes``), which the app sends the next time
/// it runs with a session.
public enum ForeignPushWake {

    /// The normalised hex of the wake's `s` when it is a well-formed
    /// subscription id that the bound account does not hold, `nil` otherwise.
    ///
    /// Foreign means: no account is bound (nobody is signed in for push), or
    /// none of the bound account's route rows holds this id. A wake with no
    /// `s` or a malformed one is not foreign: it names nothing to unsubscribe.
    /// `heldIds` reads the bound account's subscription ids
    /// (``PushRoutingStore/subscriptionIds(accountIdB64:)``).
    public static func subscription(
        wakeSubscriptionIdHex: String?,
        binding: PushAccountBinding?,
        heldIds: (String) -> [Data]
    ) -> String? {
        guard let presented = wakeSubscriptionIdHex.flatMap(PushAccountBinding.normalizedSubscriptionIdHex) else {
            return nil
        }
        guard let binding, !binding.accountIdB64.isEmpty else { return presented }
        let held = heldIds(binding.accountIdB64).map(PushAccountBinding.hex)
        return held.contains(presented) ? nil : presented
    }
}

/// The marker on a notification delivered for a foreign wake: the extension
/// must deliver something for a mutable-content alert (Lakko holds no
/// filtering entitlement), so it delivers it passively and marks it; the
/// extension's next foreign wake and the app take it down.
public enum LakkoForeignWakeNotification {
    public static let userInfoKey = "lakko_foreign_wake"

    /// The identifiers of the delivered notifications that carry the marker.
    public static func identifiers(
        _ delivered: [(identifier: String, userInfo: [AnyHashable: Any])]
    ) -> [String] {
        delivered.filter { ($0.userInfo[userInfoKey] as? Bool) == true }.map(\.identifier)
    }

    /// Take every delivered one down. Fire-and-forget.
    public static func removeDelivered() {
        Task {
            let center = UNUserNotificationCenter.current()
            let delivered = await center.deliveredNotifications().map {
                (identifier: $0.request.identifier, userInfo: $0.request.content.userInfo)
            }
            let ids = identifiers(delivered)
            guard !ids.isEmpty else { return }
            center.removeDeliveredNotifications(withIdentifiers: ids)
        }
    }
}

/// push-gw subscription ids this device owes an unsubscribe (2026-12-04).
///
/// Device-level, not any account's: it lives in the App Group suite under its
/// own keys, outside every per-account prefix, so no account wipe removes it.
/// Written by a sign-out, Forget device, account deletion or key-reset wipe
/// (the ids of the account's route rows, before the rows go), by the app's
/// VoIP handler and by the notification service extension for a foreign wake
/// (``ForeignPushWake``). An id leaves the list only when push-gw answered the
/// unsubscribe; until then every run with a session tries again, whichever
/// account is signed in.
///
/// One key per id (`<prefix><hex>` -> the time it was owed, Unix ms), so the
/// extension and the app never rewrite each other's entries. At most
/// ``limit`` ids are kept (chosen); past it the oldest are dropped.
///
/// The extension's write here is the one write it makes outside the
/// notification center (C-59 note in `docs/security/invariant-index.md`): a
/// subscription id, no account, no key, no content.
public struct OwedPushUnsubscribes {

    static let keyPrefix = "me.lakko.push-sub.owed.v1."

    /// Chosen, not measured: far above what one device accumulates.
    public static let limit = 256

    private let defaults: UserDefaults?

    public init(defaults: UserDefaults?) {
        self.defaults = defaults
    }

    /// The list in the App Group suite, which the extension and the app share.
    /// An unprovisioned group falls back to the app's own defaults (the
    /// extension then records nothing the app can read; the next foreign wake
    /// still shows nothing readable).
    public static var live: OwedPushUnsubscribes {
        OwedPushUnsubscribes(defaults: SharedStorage.sharedDefaults() ?? .standard)
    }

    /// Record `ids` as owed.
    public func add(_ ids: [Data], nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)) {
        add(hexes: ids.map(PushAccountBinding.hex), nowMs: nowMs)
    }

    /// Record the ids given as hex; a malformed one is ignored.
    public func add(hexes: [String], nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)) {
        guard let defaults else { return }
        var wrote = false
        for hex in hexes {
            guard let normal = PushAccountBinding.normalizedSubscriptionIdHex(hex) else { continue }
            let key = Self.keyPrefix + normal
            if defaults.object(forKey: key) == nil {
                defaults.set(NSNumber(value: nowMs), forKey: key)
                wrote = true
            }
        }
        if wrote { trim(defaults) }
    }

    /// Every owed id, oldest first.
    public func all() -> [Data] {
        entries().map { Self.bytes(fromHex: $0.hex) }
    }

    /// Send the unsubscribe of each of `ids`, one after another. Each id is
    /// owed before it is tried and leaves the list only when `unsubscribe`
    /// returned (push-gw answered, whether or not it still had the row); a
    /// failure keeps it for the next run. An id the signed-in account holds
    /// now (`heldBySignedIn`) is never sent: it leaves the list unsent.
    public static func retry(
        _ ids: [Data],
        owed: OwedPushUnsubscribes,
        heldBySignedIn: Set<Data>,
        unsubscribe: (Data) async throws -> Void
    ) async {
        var seen: Set<Data> = []
        for id in ids where seen.insert(id).inserted {
            if heldBySignedIn.contains(id) {
                owed.remove(id)
                continue
            }
            owed.add([id])
            do {
                try await unsubscribe(id)
                owed.remove(id)
            } catch {
                NSLog("push unsubscribe failed; kept for the next run")
            }
        }
    }

    /// push-gw answered the unsubscribe of `id`: it is no longer owed.
    public func remove(_ id: Data) {
        defaults?.removeObject(forKey: Self.keyPrefix + PushAccountBinding.hex(id))
    }

    private func entries() -> [(hex: String, at: Int64)] {
        guard let defaults else { return [] }
        var out: [(hex: String, at: Int64)] = []
        for (key, value) in defaults.dictionaryRepresentation() where key.hasPrefix(Self.keyPrefix) {
            guard let hex = PushAccountBinding.normalizedSubscriptionIdHex(String(key.dropFirst(Self.keyPrefix.count)))
            else { continue }
            out.append((hex: hex, at: (value as? NSNumber)?.int64Value ?? 0))
        }
        return out.sorted { $0.at == $1.at ? $0.hex < $1.hex : $0.at < $1.at }
    }

    private func trim(_ defaults: UserDefaults) {
        let all = entries()
        guard all.count > Self.limit else { return }
        for entry in all.prefix(all.count - Self.limit) {
            defaults.removeObject(forKey: Self.keyPrefix + entry.hex)
        }
    }

    private static func bytes(fromHex hex: String) -> Data {
        var out = Data(capacity: hex.count / 2)
        var index = hex.startIndex
        while index < hex.endIndex {
            let next = hex.index(index, offsetBy: 2)
            out.append(UInt8(hex[index..<next], radix: 16) ?? 0)
            index = next
        }
        return out
    }
}
