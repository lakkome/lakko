// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import CryptoKit
import Foundation
import Security

/// Persistent plaintext-message log on iOS (Phase 2a3f1), stored per
/// conversation (`docs/ux/storage.md` section 8, ADR-0064 amendment of
/// 2026-12-03).
///
/// Mirror of (lands alongside):
///
///   * `apps/android/.../chat/MessageLogStore.kt`
///   * `apps/web/src/chat/message-log-store.ts`
///
/// Persists the per-account `{ groupIdHex → (cursor, messages) }`
/// map the in-memory ``ChatRepository`` keeps in
/// ``GroupRecord/messages``. Without this layer the timeline
/// vanishes on every app launch (MLS state survives via
/// ``IdentitySnapshotStore`` but cannot decrypt already-
/// consumed wire bytes — forward secrecy intentionally wipes
/// the chain keys).
///
/// ## Threat model
///
/// The stored bytes ARE plaintext messages — text + attachment
/// refs. They are wrapped under a Keychain-resident key (the same
/// `me.lakko.message-log-wrap.v1` item as before the split), AES-256-GCM
/// around the inner serialised JSON. Each file's associated data names
/// the account and the conversation (or the index), so a file moved to
/// another name does not open.
///
/// ## On-disk format
///
/// ```text
///   <App Group container>/lakko-message-logs/
///     <account>/                 one directory per account
///       c-<groupIdHex>.bin       one sealed PersistedGroup per conversation
///       index.bin                sealed MessageLogIndex (one summary each)
///     <account>.bin              LEGACY: every conversation in one file;
///                                split once by ``convertLegacyIfNeeded``
/// ```
///
/// Each file is `12-byte IV || ciphertext || 16-byte tag`; files are
/// excluded from backup. A conversation key that is not plain
/// alphanumeric is stored as `x-<base64url>.bin`.
///
/// ## Writes
///
/// ``putLog(accountIdB64:payload:)`` takes the whole map (what the
/// repository holds) but writes only the conversations that differ from
/// what this process last wrote or read, removes the files of
/// conversations no longer in the map, and rewrites the index only when a
/// summary changed. ``putGroups(accountIdB64:groups:)`` writes given
/// conversations only. A change to one conversation therefore writes one
/// conversation file (and the small index when its summary moved).
///
/// ## The one-time split
///
/// The old layout kept every conversation in `<account>.bin` (in the App
/// Group container and, before ADR-0041, in app-private Application
/// Support). ``convertLegacyIfNeeded(accountIdB64:)`` reads it, merges it
/// with any per-conversation files already there, writes and reads back
/// every conversation, writes the index, and only then deletes the old
/// file(s). Interrupted at any point it is run again from the start and
/// changes nothing it already did; an unreadable old file is kept. Until
/// the index exists the readers use the old file, so the notification
/// service extension (which never converts, C-59) reads either layout.
public final class MessageLogStore {

    /// Keychain service tag for the AES wrap key. Versioned so
    /// a future rotation has somewhere to go without colliding
    /// with v1 entries on upgrade.
    public static let wrapKeyService: String = "me.lakko.message-log-wrap.v1"

    /// Keychain account marker — one wrap key per app
    /// installation (not per Lakko account). Per-account
    /// isolation comes from the file path, not the wrap key.
    static let wrapKeyAccount: String = "wrap-key"

    /// Container subdirectory holding the per-account envelopes.
    private static let subdir: String = "lakko-message-logs"

    /// The index file inside an account directory.
    static let indexFileName = "index.bin"

    /// Version of the per-conversation layout (the index records it).
    public static let layoutVersion = 2

    /// Old app-private location (`Application Support/lakko-message-logs`).
    /// Read only as a source of the one-time split, then deleted.
    private let oldEnvelopeDir: URL?

    /// Overrides the base directory (tests).
    private let baseDirOverride: URL?

    public init() {
        self.oldEnvelopeDir = Self.oldEnvelopeDir()
        self.baseDirOverride = nil
    }

    /// A store rooted somewhere else, legacy location included (tests).
    init(baseDir: URL, legacyOldDir: URL?) {
        self.oldEnvelopeDir = legacyOldDir
        self.baseDirOverride = baseDir
    }

    // MARK: - Wrap key helpers

    /// ADR-0073 R.7 case 1 — seal / open bytes under the SAME Keychain wrap
    /// key the message log uses, for the held-message queue: a held message
    /// is message plaintext and is at rest under the same protection.
    public static func sealUnderWrapKey(_ plaintext: Data) throws -> Data {
        let wrapKey = SymmetricKey(data: KeychainWrapKey.loadOrCreate(
            service: wrapKeyService, account: wrapKeyAccount))
        guard let combined = try AES.GCM.seal(plaintext, using: wrapKey).combined else {
            throw CocoaError(.coderInvalidValue)
        }
        return combined
    }

    /// The inverse of ``sealUnderWrapKey(_:)``.
    public static func openUnderWrapKey(_ sealed: Data) throws -> Data {
        let wrapKey = SymmetricKey(data: KeychainWrapKey.loadOrCreate(
            service: wrapKeyService, account: wrapKeyAccount))
        return try AES.GCM.open(try AES.GCM.SealedBox(combined: sealed), using: wrapKey)
    }

    // MARK: - Writes (app only; the extension never writes, C-59)

    /// Persist the message log for `accountIdB64` as a whole map: the
    /// conversations in `payload` are what the log holds afterwards.
    ///
    /// Only conversations that differ from what this process last wrote or
    /// read are written; files of conversations no longer in the map are
    /// removed; the index is rewritten when a summary changed. Best-effort:
    /// a failed conversation is written again by the next call. Refused
    /// while the account is sealed (ADR-0077).
    public func putLog(accountIdB64: String, payload: MessageLogPayload) {
        guard let gate = AccountStoreGate.enter(accountIdB64) else { return }
        defer { gate.leave() }
        Self.lock.lock()
        defer { Self.lock.unlock() }
        guard let dir = accountDir(accountIdB64) else { return }
        _ = convertLocked(accountIdB64: accountIdB64, dir: dir, stopBefore: nil)
        let key = writeKey()
        guard ensureDir(dir) else { return }
        let account = Self.safeAccount(accountIdB64)
        let cacheKey = cacheKey(dir)
        // Nothing read or written here yet in this process: the files on
        // disk are listed (names only) so removals still happen, and every
        // conversation is written once.
        var entry = Self.cache[cacheKey]
            ?? CacheEntry(groups: [:], index: nil, onDisk: Set(conversationKeysOnDisk(dir)))
        for (hex, group) in payload.groups {
            let url = dir.appendingPathComponent(Self.conversationFileName(hex))
            if entry.groups[hex] == group, FileManager.default.fileExists(atPath: url.path) { continue }
            if writeSealed(group, aad: Self.conversationAAD(account, hex), to: url, key: key) {
                entry.groups[hex] = group
                entry.onDisk.insert(hex)
            } else {
                entry.groups[hex] = nil
            }
        }
        for gone in entry.onDisk.subtracting(payload.groups.keys) {
            let url = dir.appendingPathComponent(Self.conversationFileName(gone))
            try? FileManager.default.removeItem(at: url)
            entry.onDisk.remove(gone)
            entry.groups[gone] = nil
        }
        let index = MessageLogIndex(conversations: payload.groups.mapValues(ConversationSummary.init))
        writeIndexIfChanged(index, entry: &entry, dir: dir, account: account, key: key)
        Self.cache[cacheKey] = entry
    }

    /// Write the given conversations only; every other conversation stays
    /// as it is on disk. Refused while the account is sealed (ADR-0077).
    public func putGroups(accountIdB64: String, groups: [String: PersistedGroup]) {
        guard !groups.isEmpty, let gate = AccountStoreGate.enter(accountIdB64) else { return }
        defer { gate.leave() }
        Self.lock.lock()
        defer { Self.lock.unlock() }
        guard let dir = accountDir(accountIdB64) else { return }
        _ = convertLocked(accountIdB64: accountIdB64, dir: dir, stopBefore: nil)
        let key = writeKey()
        guard ensureDir(dir) else { return }
        let account = Self.safeAccount(accountIdB64)
        let cacheKey = cacheKey(dir)
        var entry = Self.cache[cacheKey]
            ?? CacheEntry(groups: [:], index: nil, onDisk: Set(conversationKeysOnDisk(dir)))
        for (hex, group) in groups {
            let url = dir.appendingPathComponent(Self.conversationFileName(hex))
            if entry.groups[hex] == group, FileManager.default.fileExists(atPath: url.path) { continue }
            if writeSealed(group, aad: Self.conversationAAD(account, hex), to: url, key: key) {
                entry.groups[hex] = group
                entry.onDisk.insert(hex)
            } else {
                entry.groups[hex] = nil
            }
        }
        var conversations = (entry.index ?? readIndex(dir: dir, account: account))?.conversations
        if conversations == nil {
            // No index yet: summarise every conversation on disk once.
            conversations = readAllConversations(dir: dir, account: account)
                .mapValues(ConversationSummary.init)
        }
        var summaries = conversations ?? [:]
        for (hex, group) in groups where entry.onDisk.contains(hex) {
            summaries[hex] = ConversationSummary(group)
        }
        writeIndexIfChanged(
            MessageLogIndex(conversations: summaries), entry: &entry, dir: dir, account: account, key: key)
        Self.cache[cacheKey] = entry
    }

    /// ADR-0045 UX §6.2.4 — drop ONE group's transcript from this device.
    ///
    /// Returns `false` when there was nothing to drop (no file for this
    /// group), so the caller can tell "deleted" from "there was nothing
    /// there" without a second read.
    ///
    /// **What this does NOT remove, stated because the confirmation copy is
    /// exact rather than sweeping:** the inactive MLS group stays in the
    /// provider snapshot as inert bytes (``Group/deleteLocally`` is the
    /// repository's).
    public func deleteGroup(accountIdB64: String, groupIdHex: String) -> Bool {
        guard let gate = AccountStoreGate.enter(accountIdB64) else { return false }
        defer { gate.leave() }
        Self.lock.lock()
        defer { Self.lock.unlock() }
        guard let dir = accountDir(accountIdB64) else { return false }
        _ = convertLocked(accountIdB64: accountIdB64, dir: dir, stopBefore: nil)
        let url = dir.appendingPathComponent(Self.conversationFileName(groupIdHex))
        guard FileManager.default.fileExists(atPath: url.path) else { return false }
        do { try FileManager.default.removeItem(at: url) } catch { return false }
        let account = Self.safeAccount(accountIdB64)
        let cacheKey = cacheKey(dir)
        var entry = Self.cache[cacheKey]
            ?? CacheEntry(groups: [:], index: nil, onDisk: Set(conversationKeysOnDisk(dir)))
        entry.groups[groupIdHex] = nil
        entry.onDisk.remove(groupIdHex)
        if var index = entry.index ?? readIndex(dir: dir, account: account) {
            index.conversations[groupIdHex] = nil
            writeIndexIfChanged(index, entry: &entry, dir: dir, account: account, key: writeKey())
        }
        Self.cache[cacheKey] = entry
        return true
    }

    /// Erase the log for `accountIdB64`: the account directory and both
    /// legacy files. No-op when absent. Called from `forgetDevice`
    /// (inside the account's seal).
    public func deleteLog(accountIdB64: String) {
        Self.lock.lock()
        defer { Self.lock.unlock() }
        if let dir = accountDir(accountIdB64) {
            try? FileManager.default.removeItem(at: dir)
            Self.cache[cacheKey(dir)] = nil
        }
        for url in legacyURLs(accountIdB64) {
            try? FileManager.default.removeItem(at: url)
        }
    }

    /// ADR-0041 Phase 1 — move the wrap key into the shared Keychain access
    /// group (copy-not-move), then split the old single-file log into
    /// per-conversation files.
    public func migrateToSharedStorage(accountIdB64: String) {
        KeychainWrapKey.migrate(service: Self.wrapKeyService, account: Self.wrapKeyAccount)
        _ = convertLegacyIfNeeded(accountIdB64: accountIdB64)
    }

    // MARK: - The one-time split

    /// What a run of ``convertLegacyIfNeeded(accountIdB64:)`` did.
    public enum ConversionOutcome: Equatable {
        /// No old single-file log: nothing to do.
        case nothingToConvert
        /// The old log was split into this many conversations and deleted.
        case converted(conversations: Int)
        /// The old log exists but does not open (the wrap key cannot be
        /// read, or the file is damaged). It is kept for a later run.
        case legacyUnreadable
        /// A conversation or the index did not write or read back. The old
        /// log is kept; the next run starts again.
        case failed
        /// The account is sealed (ADR-0077): nothing written.
        case sealed
    }

    /// Steps of the split, for tests that stop it part way (a crash).
    enum ConversionStep {
        case index
        case deleteLegacy
    }

    /// Split the old `<account>.bin` into one file per conversation. Safe to
    /// run on every launch and from any write; see the type comment.
    @discardableResult
    public func convertLegacyIfNeeded(accountIdB64: String) -> ConversionOutcome {
        convert(accountIdB64: accountIdB64, stopBefore: nil)
    }

    /// ``convertLegacyIfNeeded(accountIdB64:)`` that stops before `step`
    /// (tests model an interrupted split with it).
    func convert(accountIdB64: String, stopBefore: ConversionStep?) -> ConversionOutcome {
        guard let gate = AccountStoreGate.enter(accountIdB64) else { return .sealed }
        defer { gate.leave() }
        Self.lock.lock()
        defer { Self.lock.unlock() }
        guard let dir = accountDir(accountIdB64) else { return .failed }
        return convertLocked(accountIdB64: accountIdB64, dir: dir, stopBefore: stopBefore)
    }

    private func convertLocked(
        accountIdB64: String, dir: URL, stopBefore: ConversionStep?
    ) -> ConversionOutcome {
        let legacy = legacyURLs(accountIdB64)
        guard !legacy.isEmpty else { return .nothingToConvert }
        guard let old = readLegacy(legacy) else { return .legacyUnreadable }
        guard ensureDir(dir) else { return .failed }
        let account = Self.safeAccount(accountIdB64)
        let key = writeKey()
        // What a part-way run, or writes made while the old file could not
        // be read, already put in the new layout.
        let present = readAllConversations(dir: dir, account: account)
        var merged = present
        for (hex, slot) in old.groups {
            merged[hex] = present[hex].map { Self.mergeLegacy(current: $0, legacy: slot) } ?? slot
        }
        for (hex, group) in merged where present[hex] != group {
            let url = dir.appendingPathComponent(Self.conversationFileName(hex))
            guard writeSealed(group, aad: Self.conversationAAD(account, hex), to: url, key: key) else {
                return .failed
            }
        }
        // Every conversation must read back as written before anything old
        // is let go.
        guard readAllConversations(dir: dir, account: account) == merged else { return .failed }
        if stopBefore == .index { return .failed }
        let index = MessageLogIndex(conversations: merged.mapValues(ConversationSummary.init))
        let indexURL = dir.appendingPathComponent(Self.indexFileName)
        if readIndex(dir: dir, account: account) != index {
            guard writeSealed(index, aad: Self.indexAAD(account), to: indexURL, key: key),
                  readIndex(dir: dir, account: account) == index else { return .failed }
        }
        if stopBefore == .deleteLegacy { return .failed }
        for url in legacy {
            try? FileManager.default.removeItem(at: url)
        }
        Self.cache[cacheKey(dir)] = CacheEntry(groups: merged, index: index, onDisk: Set(merged.keys))
        return .converted(conversations: merged.count)
    }

    /// A conversation that has both a new-layout file and an entry in the
    /// old file: every row of either, the new file's version of a row both
    /// hold, and the further of each position.
    static func mergeLegacy(current: PersistedGroup, legacy: PersistedGroup) -> PersistedGroup {
        let held = Set(current.messages.map(\.messageId))
        var rows = current.messages
        rows.append(contentsOf: legacy.messages.filter { !held.contains($0.messageId) })
        if rows.count != current.messages.count {
            rows = rows.enumerated().sorted {
                $0.element.messageId != $1.element.messageId
                    ? $0.element.messageId < $1.element.messageId : $0.offset < $1.offset
            }.map(\.element)
        }
        let seen = Set((current.feedSeen ?? []) + (legacy.feedSeen ?? []))
        return PersistedGroup(
            cursor: max(current.cursor, legacy.cursor),
            messages: rows,
            lastViewedMessageId: maxOptional(current.lastViewedMessageId, legacy.lastViewedMessageId),
            feedSeen: seen.isEmpty ? nil : seen.sorted(),
            syncedThroughMessageId: maxOptional(current.syncedThroughMessageId, legacy.syncedThroughMessageId),
            cursorEpoch: maxOptional(current.cursorEpoch, legacy.cursorEpoch),
            savedHistoryThroughMessageId: current.savedHistoryThroughMessageId
                ?? legacy.savedHistoryThroughMessageId
        )
    }

    private static func maxOptional<T: Comparable>(_ a: T?, _ b: T?) -> T? {
        switch (a, b) {
        case let (x?, y?): return max(x, y)
        case let (x?, nil): return x
        case let (nil, y?): return y
        default: return nil
        }
    }

    // MARK: - Reads (shared with the extension; never write)

    /// Read every conversation of `accountIdB64`. `nil` when the account has
    /// no log at all, or (old layout) the old file does not open. A
    /// conversation file that does not open is left out; the others read.
    /// Prefer ``getGroup(accountIdB64:groupIdHex:)`` or
    /// ``getIndex(accountIdB64:)`` when one conversation or the summaries
    /// will do.
    public func getLog(accountIdB64: String) -> MessageLogPayload? {
        guard let dir = accountDir(accountIdB64) else { return nil }
        let legacy = legacyURLs(accountIdB64)
        guard usesNewLayout(dir: dir, legacy: legacy) else { return readLegacy(legacy) }
        guard FileManager.default.fileExists(atPath: dir.path) else { return nil }
        let account = Self.safeAccount(accountIdB64)
        let groups = readAllConversations(dir: dir, account: account)
        // The app keeps what it read, so its next write rewrites only what
        // changed. The extension keeps nothing it does not ask for.
        Self.lock.lock()
        let cacheKey = cacheKey(dir)
        var entry = Self.cache[cacheKey]
            ?? CacheEntry(groups: [:], index: nil, onDisk: Set(conversationKeysOnDisk(dir)))
        for (hex, group) in groups { entry.groups[hex] = group }
        Self.cache[cacheKey] = entry
        Self.lock.unlock()
        return MessageLogPayload(groups: groups)
    }

    /// Read ONE conversation: its file alone in the per-conversation layout
    /// (what a push wake reads), or its entry of the old single file while
    /// the split has not run. `nil` when absent or unreadable.
    public func getGroup(accountIdB64: String, groupIdHex: String) -> PersistedGroup? {
        guard let dir = accountDir(accountIdB64) else { return nil }
        let legacy = legacyURLs(accountIdB64)
        guard usesNewLayout(dir: dir, legacy: legacy) else {
            return readLegacy(legacy)?.groups[groupIdHex]
        }
        guard let key = readKey() else { return nil }
        let url = dir.appendingPathComponent(Self.conversationFileName(groupIdHex))
        return openSealed(
            PersistedGroup.self, at: url, aad: Self.conversationAAD(Self.safeAccount(accountIdB64), groupIdHex),
            key: key)
    }

    /// The summaries of every conversation, without reading any
    /// conversation file. In the old layout the old file is read to build
    /// them. `nil` when the account has no log.
    public func getIndex(accountIdB64: String) -> MessageLogIndex? {
        guard let dir = accountDir(accountIdB64) else { return nil }
        let legacy = legacyURLs(accountIdB64)
        guard usesNewLayout(dir: dir, legacy: legacy) else {
            return readLegacy(legacy).map {
                MessageLogIndex(conversations: $0.groups.mapValues(ConversationSummary.init))
            }
        }
        return readIndex(dir: dir, account: Self.safeAccount(accountIdB64))
    }

    // MARK: - Layout

    /// The per-conversation layout is in use once its index exists, or when
    /// there is no old file at all. An old file without an index is a split
    /// not yet made (or interrupted): it is still what holds the log.
    private func usesNewLayout(dir: URL, legacy: [URL]) -> Bool {
        legacy.isEmpty || FileManager.default.fileExists(atPath: dir.appendingPathComponent(Self.indexFileName).path)
    }

    private static func safeAccount(_ accountIdB64: String) -> String {
        accountIdB64.replacingOccurrences(of: "/", with: "_")
    }

    private func baseDir() -> URL? {
        if let baseDirOverride { return baseDirOverride }
        return SharedStorage.containerURL()?.appendingPathComponent(Self.subdir) ?? oldEnvelopeDir
    }

    /// The account's directory. Visible to tests.
    func accountDir(_ accountIdB64: String) -> URL? {
        baseDir()?.appendingPathComponent(Self.safeAccount(accountIdB64), isDirectory: true)
    }

    /// The old single-file logs that exist, preferred first: the App Group
    /// container copy, then the pre-ADR-0041 app-private copy.
    func legacyURLs(_ accountIdB64: String) -> [URL] {
        let name = "\(Self.safeAccount(accountIdB64)).bin"
        var urls: [URL] = []
        if let base = baseDir() { urls.append(base.appendingPathComponent(name)) }
        if let old = oldEnvelopeDir?.appendingPathComponent(name), !urls.contains(old) { urls.append(old) }
        return urls.filter { FileManager.default.fileExists(atPath: $0.path) }
    }

    /// `c-<key>.bin` for an alphanumeric key (every group id is hex),
    /// `x-<base64url key>.bin` otherwise.
    static func conversationFileName(_ groupKey: String) -> String {
        let plain = !groupKey.isEmpty && groupKey.count <= 200
            && groupKey.unicodeScalars.allSatisfy { $0.isASCII && CharacterSet.alphanumerics.contains($0) }
        if plain { return "c-\(groupKey).bin" }
        let encoded = Data(groupKey.utf8).base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
        return "x-\(encoded).bin"
    }

    private static func conversationKey(fileName: String) -> String? {
        guard fileName.hasSuffix(".bin") else { return nil }
        let stem = String(fileName.dropLast(4))
        if stem.hasPrefix("c-") { return String(stem.dropFirst(2)) }
        guard stem.hasPrefix("x-") else { return nil }
        var b64 = String(stem.dropFirst(2))
            .replacingOccurrences(of: "-", with: "+")
            .replacingOccurrences(of: "_", with: "/")
        while b64.count % 4 != 0 { b64.append("=") }
        return Data(base64Encoded: b64).flatMap { String(data: $0, encoding: .utf8) }
    }

    private func conversationKeysOnDisk(_ dir: URL) -> [String] {
        let names = (try? FileManager.default.contentsOfDirectory(atPath: dir.path)) ?? []
        return names.compactMap(Self.conversationKey(fileName:))
    }

    private static func conversationAAD(_ account: String, _ groupKey: String) -> Data {
        Data("lakko/message-log/conversation/v2\u{0}\(account)\u{0}\(groupKey)".utf8)
    }

    private static func indexAAD(_ account: String) -> Data {
        Data("lakko/message-log/index/v2\u{0}\(account)".utf8)
    }

    // MARK: - File IO

    private func readKey() -> SymmetricKey? {
        KeychainWrapKey.read(service: Self.wrapKeyService, account: Self.wrapKeyAccount)
            .map { SymmetricKey(data: $0) }
    }

    private func writeKey() -> SymmetricKey {
        SymmetricKey(data: KeychainWrapKey.loadOrCreate(service: Self.wrapKeyService, account: Self.wrapKeyAccount))
    }

    private func ensureDir(_ dir: URL) -> Bool {
        do {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        } catch {
            return false
        }
        SharedStorage.excludeFromBackup(dir.deletingLastPathComponent())
        SharedStorage.excludeFromBackup(dir)
        return true
    }

    private func writeSealed<T: Encodable>(_ value: T, aad: Data, to url: URL, key: SymmetricKey) -> Bool {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        guard let plaintext = try? encoder.encode(value),
              let combined = try? AES.GCM.seal(plaintext, using: key, authenticating: aad).combined
        else { return false }
        do {
            try combined.write(to: url, options: .atomic)
        } catch {
            return false
        }
        SharedStorage.excludeFromBackup(url)
        return true
    }

    private func openSealed<T: Decodable>(_ type: T.Type, at url: URL, aad: Data, key: SymmetricKey) -> T? {
        guard let combined = try? Data(contentsOf: url),
              let box = try? AES.GCM.SealedBox(combined: combined),
              let plaintext = try? AES.GCM.open(box, using: key, authenticating: aad) else { return nil }
        return try? JSONDecoder().decode(T.self, from: plaintext)
    }

    private func readAllConversations(dir: URL, account: String) -> [String: PersistedGroup] {
        guard let key = readKey() else { return [:] }
        var out: [String: PersistedGroup] = [:]
        for groupKey in conversationKeysOnDisk(dir) {
            let url = dir.appendingPathComponent(Self.conversationFileName(groupKey))
            if let group = openSealed(
                PersistedGroup.self, at: url, aad: Self.conversationAAD(account, groupKey), key: key) {
                out[groupKey] = group
            }
        }
        return out
    }

    private func readIndex(dir: URL, account: String) -> MessageLogIndex? {
        guard let key = readKey() else { return nil }
        return openSealed(
            MessageLogIndex.self, at: dir.appendingPathComponent(Self.indexFileName),
            aad: Self.indexAAD(account), key: key)
    }

    /// The old single file: the first that opens (ADR-0041 LOW-1).
    private func readLegacy(_ urls: [URL]) -> MessageLogPayload? {
        guard !urls.isEmpty, let key = readKey() else { return nil }
        return SharedStorage.firstReadable(urls) { url -> MessageLogPayload? in
            guard let combined = try? Data(contentsOf: url),
                  let box = try? AES.GCM.SealedBox(combined: combined),
                  let plaintext = try? AES.GCM.open(box, using: key) else { return nil }
            return try? JSONDecoder().decode(MessageLogPayload.self, from: plaintext)
        }
    }

    /// Write an old-layout single file (tests model a device that ran the
    /// earlier build).
    func writeLegacyForTest(accountIdB64: String, payload: MessageLogPayload, appPrivate: Bool = false) {
        let name = "\(Self.safeAccount(accountIdB64)).bin"
        guard let dir = appPrivate ? oldEnvelopeDir : baseDir() else { return }
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        guard let plaintext = try? encoder.encode(payload),
              let combined = try? AES.GCM.seal(plaintext, using: writeKey()).combined else { return }
        try? combined.write(to: dir.appendingPathComponent(name), options: .atomic)
    }

    private func writeIndexIfChanged(
        _ index: MessageLogIndex, entry: inout CacheEntry, dir: URL, account: String, key: SymmetricKey
    ) {
        let url = dir.appendingPathComponent(Self.indexFileName)
        if entry.index == index, FileManager.default.fileExists(atPath: url.path) { return }
        if writeSealed(index, aad: Self.indexAAD(account), to: url, key: key) {
            entry.index = index
        } else {
            entry.index = nil
        }
    }

    private static func oldEnvelopeDir() -> URL? {
        guard let appSupport = try? FileManager.default.url(
            for: .applicationSupportDirectory,
            in: .userDomainMask,
            appropriateFor: nil,
            create: true
        ) else {
            return nil
        }
        return appSupport.appendingPathComponent(subdir)
    }

    // MARK: - What this process last wrote or read

    /// Per account directory: the conversations as last written or read,
    /// the index as last written, and the conversation files known on disk.
    /// Process-wide, so every store instance of the app agrees; the
    /// extension is a process of its own and writes nothing.
    private struct CacheEntry {
        var groups: [String: PersistedGroup]
        var index: MessageLogIndex?
        var onDisk: Set<String>
    }

    private static var cache: [String: CacheEntry] = [:]
    private static let lock = NSRecursiveLock()

    private func cacheKey(_ dir: URL) -> String { dir.standardizedFileURL.path }
}

/// The index of an account's message log: one summary per conversation, so
/// a list of conversations needs no conversation file.
public struct MessageLogIndex: Codable, Equatable {
    public var version: Int
    public var conversations: [String: ConversationSummary]

    public init(version: Int = MessageLogStore.layoutVersion, conversations: [String: ConversationSummary]) {
        self.version = version
        self.conversations = conversations
    }
}

/// What the index keeps of one conversation.
public struct ConversationSummary: Codable, Equatable {
    public var cursor: Int64
    public var cursorEpoch: UInt64?
    public var lastViewedMessageId: Int64?
    public var syncedThroughMessageId: Int64?
    /// `docs/ux/storage.md` section 8 — the saved-history watermark.
    public var savedHistoryThroughMessageId: Int64?
    public var messageCount: Int
    public var newestMessageId: Int64?
    /// The newest stored row (the chat list preview).
    public var newest: PersistedMessage?

    public init(_ group: PersistedGroup) {
        cursor = group.cursor
        cursorEpoch = group.cursorEpoch
        lastViewedMessageId = group.lastViewedMessageId
        syncedThroughMessageId = group.syncedThroughMessageId
        savedHistoryThroughMessageId = group.savedHistoryThroughMessageId
        messageCount = group.messages.count
        let newestRow = group.messages.max { $0.messageId < $1.messageId }
        newestMessageId = newestRow?.messageId
        newest = newestRow
    }
}

public enum MessageLogStoreError: Error {
    case keychain(status: OSStatus, operation: String)
}

// MARK: - JSON payload

/// On-disk shape — versioned so a future migration knows what
/// it's reading. Mirror of the equivalent Android / web JSON
/// schema so a backup envelope migrated across platforms can
/// round-trip (this isn't a goal in 2a3f1 but the schema is
/// trivial enough to align).
public struct MessageLogPayload: Codable, Equatable {
    public let version: Int
    public let groups: [String: PersistedGroup]

    public init(version: Int = 1, groups: [String: PersistedGroup]) {
        self.version = version
        self.groups = groups
    }
}

/// ADR-0045 UX §6.2.4 — the pure half of a per-group history delete.
///
/// No client had one before: ``MessageLogStore/deleteLog(accountIdB64:)`` and
/// its snapshot sibling are whole-ACCOUNT operations. But the log is a
/// per-account blob keyed `{ groupIdHex -> PersistedGroup }` internally, so
/// dropping one group's entry is a read-modify-write on a store that already
/// exists rather than a new one.
///
/// Kept separate from the IO so it is testable: the store reads and writes an
/// AES-wrapped file under a Keychain key, and this is where the rule that could
/// actually be wrong lives.
///
/// Returns `nil` when the group was **absent**.
///
/// Never mutates its input.
public func withoutGroup(
    _ payload: MessageLogPayload,
    groupIdHex: String
) -> MessageLogPayload? {
    guard payload.groups[groupIdHex] != nil else { return nil }
    var groups = payload.groups
    groups.removeValue(forKey: groupIdHex)
    return MessageLogPayload(version: payload.version, groups: groups)
}

/// Per-group log slot. `cursor` is the DS journal cursor —
/// the next poll starts at this id + 1.
public struct PersistedGroup: Codable, Equatable {
    public let cursor: Int64
    public let messages: [PersistedMessage]
    /// ADR-0063 section 5 — the watermark this device last read the group up
    /// to (every message at or below it is seen). Absent on a row written
    /// before the feed existed, which reads as "no watermark".
    public let lastViewedMessageId: Int64?
    /// ADR-0063 section 5 — ids above ``lastViewedMessageId`` the feed kept
    /// on screen long enough to count as seen. Folded into the watermark as
    /// soon as they are contiguous with it. Absent when empty.
    public let feedSeen: [Int64]?
    /// `docs/ux/second-device.md` section 2, "History is not news": the highest
    /// message id of this group the pairing history bundle carried. A row at
    /// or below it is never unread on this device, whatever read position the
    /// account's other devices hold. Local: it sends no read receipt and no
    /// read cursor, and it is not ``lastViewedMessageId``, which says what the
    /// person saw. Absent when no bundle brought this group. Every writer of
    /// the log carries it through.
    public let syncedThroughMessageId: Int64?
    /// ADR-0091 phase 1b — the MLS epoch the durable snapshot was at when the
    /// poll last advanced ``cursor`` (the highest such, never backward); see
    /// `Chat/CursorEpoch.swift`. Absent when the poll never recorded one.
    public let cursorEpoch: UInt64?
    /// `docs/ux/storage.md` section 8 — the saved-history watermark: the
    /// highest message id the conversation vault is known to hold together
    /// with every id below it. Nothing writes it yet (the vault writer and
    /// letting rows go are later slices); absent reads as "nothing saved".
    public let savedHistoryThroughMessageId: Int64?

    public init(
        cursor: Int64,
        messages: [PersistedMessage],
        lastViewedMessageId: Int64? = nil,
        feedSeen: [Int64]? = nil,
        syncedThroughMessageId: Int64? = nil,
        cursorEpoch: UInt64? = nil,
        savedHistoryThroughMessageId: Int64? = nil
    ) {
        self.cursor = cursor
        self.messages = messages
        self.lastViewedMessageId = lastViewedMessageId
        self.feedSeen = feedSeen
        self.syncedThroughMessageId = syncedThroughMessageId
        self.cursorEpoch = cursorEpoch
        self.savedHistoryThroughMessageId = savedHistoryThroughMessageId
    }
}

/// JSON projection of [`ChatMessage`] + [`AttachmentRef`] — the
/// UniFFI types aren't `Codable` directly (they live in a
/// generated module we don't own), so we hand-roll a parallel
/// shape with the same fields.
public struct PersistedMessage: Codable, Equatable {
    public let messageId: Int64
    public let direction: String
    public let text: String
    public let attachments: [PersistedAttachment]
    public let createdAt: String
    /// ADR-0023 — the author's IDENTITY: their Ed25519 signature public key,
    /// base64, resolved from the MLS sender leaf at receipt. `nil` when the
    /// client could not resolve it, and **absent entirely on a row written
    /// before this field existed** — both read back as "unknown author", which
    /// fails the edit / delete gate closed. That is the same posture every
    /// reloaded message had before the field existed; it never misattributes,
    /// so there is no migration and none is owed.
    ///
    /// Persisting it is what makes edit / delete survive a reload at all. The
    /// leaf it replaces could not be persisted — a leaf stored now names a
    /// different member after the next commit, and iOS storing it is what made
    /// the impersonation permanent rather than transient. The field it replaces
    /// is GONE rather than kept alongside: a stored leaf that still round-trips
    /// is what a later reader reaches for. No secret is added to the blob —
    /// the key is public.
    public let authorKeyB64: String?
    /// ADR-0023 — edited / deleted markers. Default `false` for
    /// older blobs without the field.
    public let edited: Bool
    public let deleted: Bool
    /// ADR-0023 — folded reactions. Empty for older blobs.
    public let reactions: [PersistedReaction]
    /// ADR-0052 — the reply reference and its snapshot, when this message is
    /// a reply. Absent on an ordinary message and on a row written before the
    /// field existed; both read back as `nil`.
    public let reply: PersistedReply?
    /// ADR-0052 decision 2 — the forward attribution and origin, when this
    /// message was forwarded. Absent on an ordinary message and on a row
    /// written before the field existed; both read back as `nil`.
    public let forward: PersistedForward?
    /// ADR-0061 section 6 — the newer wire version of a message this build
    /// could not read (`text` is empty). Absent on every other row and on a
    /// row written before the field existed; both read back as `nil`.
    public let unsupportedVersion: UInt64?
    /// ADR-0082 section 5 — the DS id of the newest edit or delete op folded
    /// into the message; absent when never edited.
    public var lastOpId: Int64?
    /// ADR-0092 — a poll, checklist, location, contact card or article, with
    /// the ops folded into it. Absent on every other row.
    public var content: PersistedContent?

    public init(
        messageId: Int64,
        direction: String,
        text: String,
        attachments: [PersistedAttachment],
        createdAt: String,
        authorKeyB64: String? = nil,
        edited: Bool = false,
        deleted: Bool = false,
        reactions: [PersistedReaction] = [],
        reply: PersistedReply? = nil,
        forward: PersistedForward? = nil,
        unsupportedVersion: UInt64? = nil,
        lastOpId: Int64? = nil,
        content: PersistedContent? = nil
    ) {
        self.lastOpId = lastOpId
        self.content = content
        self.messageId = messageId
        self.direction = direction
        self.text = text
        self.attachments = attachments
        self.createdAt = createdAt
        self.authorKeyB64 = authorKeyB64
        self.edited = edited
        self.deleted = deleted
        self.reactions = reactions
        self.reply = reply
        self.forward = forward
        self.unsupportedVersion = unsupportedVersion
    }

    // ADR-0023 — custom decoder so a blob written before any of these fields
    // existed decodes without throwing. `decodeIfPresent` + defaults keep older
    // envelopes loadable.
    enum CodingKeys: String, CodingKey {
        case messageId, direction, text, attachments, createdAt
        case authorKeyB64, edited, deleted, reactions, reply, forward
        case unsupportedVersion, lastOpId, content
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.messageId = try c.decode(Int64.self, forKey: .messageId)
        self.direction = try c.decode(String.self, forKey: .direction)
        self.text = try c.decode(String.self, forKey: .text)
        self.attachments = try c.decode([PersistedAttachment].self, forKey: .attachments)
        self.createdAt = try c.decode(String.self, forKey: .createdAt)
        self.authorKeyB64 = try c.decodeIfPresent(String.self, forKey: .authorKeyB64)
        self.edited = try c.decodeIfPresent(Bool.self, forKey: .edited) ?? false
        self.deleted = try c.decodeIfPresent(Bool.self, forKey: .deleted) ?? false
        // `try?` rather than `decodeIfPresent`: a row written before the
        // reactor became an identity carries `reactorLeaf` instead, which does
        // not decode. Those reactions are unattributable to a PERSON — the leaf
        // they name may since have been handed to someone else — so they are
        // dropped rather than resurrected under a stranger's name, and dropping
        // them must not cost the message, the group or the whole transcript.
        self.reactions = (try? c.decode([PersistedReaction].self, forKey: .reactions)) ?? []
        self.reply = try c.decodeIfPresent(PersistedReply.self, forKey: .reply)
        self.forward = try c.decodeIfPresent(PersistedForward.self, forKey: .forward)
        self.unsupportedVersion = try c.decodeIfPresent(UInt64.self, forKey: .unsupportedVersion)
        self.lastOpId = try c.decodeIfPresent(Int64.self, forKey: .lastOpId)
        // A content row that no longer decodes keeps the message (empty).
        self.content = (try? c.decodeIfPresent(PersistedContent.self, forKey: .content)) ?? nil
    }
}

// MARK: - ADR-0092 content persistence (FFI-free)

/// ADR-0092 — a content message as stored: the envelope bytes it can be read
/// back from (the core's own decoder, so the store never re-implements the
/// format), the folded snapshot a history bundle brought, and the ops folded
/// into it since.
public struct PersistedContent: Codable, Equatable {
    /// Standard base64 of a chat envelope carrying the content (composed by
    /// the core, or received verbatim).
    public var envelopeB64: String
    /// ADR-0092 section 3.11 — the snapshot a history bundle or vault row
    /// carried for a poll or checklist.
    public var state: PersistedContentState?
    /// The ops folded into the item since.
    public var ops: PersistedContentOps

    public init(envelopeB64: String, state: PersistedContentState? = nil, ops: PersistedContentOps = .init()) {
        self.envelopeB64 = envelopeB64
        self.state = state
        self.ops = ops
    }
}

/// ADR-0092 section 3.11 — `ContentState` as stored.
public struct PersistedContentState: Codable, Equatable {
    /// `poll` or `checklist`.
    public var kind: String
    public var counts: [UInt32]?
    public var voters: UInt32?
    /// `open`, `time` or `op`.
    public var closed: String?
    public var closedBy: Int64?
    public var added: [PersistedAddedItem]?
    public var done: [PersistedDoneItem]?

    public init(
        kind: String, counts: [UInt32]? = nil, voters: UInt32? = nil, closed: String? = nil,
        closedBy: Int64? = nil, added: [PersistedAddedItem]? = nil, done: [PersistedDoneItem]? = nil
    ) {
        self.kind = kind
        self.counts = counts
        self.voters = voters
        self.closed = closed
        self.closedBy = closedBy
        self.added = added
        self.done = done
    }
}

public struct PersistedAddedItem: Codable, Equatable {
    public var messageId: Int64
    public var text: String
    public init(messageId: Int64, text: String) {
        self.messageId = messageId
        self.text = text
    }
}

public struct PersistedDoneItem: Codable, Equatable {
    public var item: PersistedItemRef
    public var byB64: String
    public init(item: PersistedItemRef, byB64: String) {
        self.item = item
        self.byB64 = byB64
    }
}

/// A checklist item: an author item by id, or an added item by the DS id of
/// its add row.
public struct PersistedItemRef: Codable, Equatable, Hashable {
    public var authorId: UInt32?
    public var addedMessageId: Int64?
    public init(authorId: UInt32? = nil, addedMessageId: Int64? = nil) {
        self.authorId = authorId
        self.addedMessageId = addedMessageId
    }
}

/// ADR-0092 — the ops on a content message, as the fold takes them.
public struct PersistedContentOps: Codable, Equatable {
    public struct Vote: Codable, Equatable {
        public var messageId: Int64
        public var createdAtMs: Int64
        public var voterB64: String
        public var choices: [UInt8]
    }
    public struct Close: Codable, Equatable {
        public var messageId: Int64
        public var closerB64: String
        public var closerIsAdmin: Bool
    }
    public struct Edit: Codable, Equatable {
        public var messageId: Int64
        public var editorB64: String
        /// The edit envelope as received (the core re-reads it).
        public var envelopeB64: String
    }
    public struct Add: Codable, Equatable {
        public var messageId: Int64
        public var adderB64: String
        public var privileged: Bool
        public var text: String
    }
    public struct Tick: Codable, Equatable {
        public var messageId: Int64
        public var tickerB64: String
        public var privileged: Bool
        public var item: PersistedItemRef
        public var done: Bool
    }
    /// An anonymous ballot row (sealed bytes), with where the DS put it.
    public struct Ballot: Codable, Equatable {
        public var messageId: Int64
        public var createdAtMs: Int64
        public var rowB64: String
        /// What the core's verify returned: the ballot's tag (one per account
        /// per poll), its choices and the ring version it was proven against.
        public var tagB64: String?
        public var choices: [UInt8]?
        public var version: UInt32?

        public init(
            messageId: Int64, createdAtMs: Int64, rowB64: String, tagB64: String? = nil,
            choices: [UInt8]? = nil, version: UInt32? = nil
        ) {
            self.messageId = messageId
            self.createdAtMs = createdAtMs
            self.rowB64 = rowB64
            self.tagB64 = tagB64
            self.choices = choices
            self.version = version
        }
    }

    public var votes: [Vote] = []
    public var closes: [Close] = []
    public var edits: [Edit] = []
    public var adds: [Add] = []
    public var ticks: [Tick] = []
    public var ballots: [Ballot] = []
    /// ADR-0092 section 3.4 — the encoded ring of an anonymous poll
    /// (`PollRing.encode()`), versions included.
    public var ringB64: String?
    /// A poll whose ring did not check at receipt: no totals, no voting.
    public var unverifiable: Bool = false

    public init() {}

    enum CodingKeys: String, CodingKey {
        case votes, closes, edits, adds, ticks, ballots, ringB64, unverifiable
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        votes = (try? c.decodeIfPresent([Vote].self, forKey: .votes)) ?? []
        closes = (try? c.decodeIfPresent([Close].self, forKey: .closes)) ?? []
        edits = (try? c.decodeIfPresent([Edit].self, forKey: .edits)) ?? []
        adds = (try? c.decodeIfPresent([Add].self, forKey: .adds)) ?? []
        ticks = (try? c.decodeIfPresent([Tick].self, forKey: .ticks)) ?? []
        ballots = (try? c.decodeIfPresent([Ballot].self, forKey: .ballots)) ?? []
        ringB64 = (try? c.decodeIfPresent(String.self, forKey: .ringB64)) ?? nil
        unverifiable = (try? c.decodeIfPresent(Bool.self, forKey: .unverifiable)) ?? false
    }
}

/// ADR-0052 decision 2 — JSON projection of a ``ForwardRef``: the original
/// author's name and the origin reference exactly as the envelope carried
/// them, so the "Forwarded from" line and its tap target survive a relaunch.
public struct PersistedForward: Codable, Equatable {
    public let author: String?
    public let originGroupIdHex: String?
    public let originMessageId: Int64?

    public init(author: String?, originGroupIdHex: String?, originMessageId: Int64?) {
        self.author = author
        self.originGroupIdHex = originGroupIdHex
        self.originMessageId = originMessageId
    }
}

/// ADR-0052 — JSON projection of a ``ReplyRef``: the target's DS `messageId`
/// and the snapshot exactly as the envelope carried it. Stored verbatim so the
/// quote survives a relaunch drawn the same way it was drawn on arrival.
public struct PersistedReply: Codable, Equatable {
    public let target: Int64
    public let author: String?
    public let excerpt: String?

    public init(target: Int64, author: String?, excerpt: String?) {
        self.target = target
        self.author = author
        self.excerpt = excerpt
    }
}

/// ADR-0023 — JSON projection of a folded ``Reaction``.
///
/// `reactorKeyB64` is the reactor's signature key, never their MLS leaf: a
/// stored leaf is what let a member added into a vacated leaf toggle the
/// departed member's reaction off — and, since the last reactor's removal
/// prunes the emoji entirely, make the chip disappear.
public struct PersistedReaction: Codable, Equatable {
    public let reactorKeyB64: String
    public let emoji: String
    /// Reactions-and-emoji spec section 17.3 — the op's action; `nil` reads
    /// as an add.
    public let remove: Bool?
    /// The op's DS message id (`nil` reads as 0).
    public let at: Int64?

    public init(reactorKeyB64: String, emoji: String, remove: Bool? = nil, at: Int64? = nil) {
        self.reactorKeyB64 = reactorKeyB64
        self.emoji = emoji
        self.remove = remove
        self.at = at
    }
}

public struct PersistedAttachment: Codable, Equatable {
    /// Base64-encoded 32-byte SHA-256 blob id.
    public let blobIdB64: String
    /// Base64-encoded 32-byte CEK.
    public let keyB64: String
    /// Base64-encoded 12-byte AEAD nonce.
    public let nonceB64: String
    public let mime: String?
    public let size: UInt64
    public let name: String?
    /// ADR-0047 — `voice` / `video_note` / `gif` / another (unknown) kind, or
    /// `nil` for a plain file. Absent on a row written before the field
    /// existed, which restores as a plain file chip.
    public let kind: String?
    public let durationMs: UInt32?
    /// Base64 of at most 128 amplitude bytes.
    public let waveformB64: String?
    public let width: UInt32?
    public let height: UInt32?
    /// The video-note poster blob.
    public let thumb: PersistedThumb?
    /// ADR-0092 section 2 — an audio file's title and artist tags.
    public var title: String?
    public var artist: String?
    /// ADR-0047 section 6 — base64 of the micro thumbnail (a JPEG of at most
    /// 4096 bytes) the first photo or video of a message carries inside the
    /// envelope; what the chat list row and the first mosaic tile draw
    /// without a fetch.
    public var inlineThumbB64: String?

    public init(
        blobIdB64: String,
        keyB64: String,
        nonceB64: String,
        mime: String?,
        size: UInt64,
        name: String?,
        kind: String? = nil,
        durationMs: UInt32? = nil,
        waveformB64: String? = nil,
        width: UInt32? = nil,
        height: UInt32? = nil,
        thumb: PersistedThumb? = nil,
        title: String? = nil,
        artist: String? = nil,
        inlineThumbB64: String? = nil
    ) {
        self.title = title
        self.artist = artist
        self.inlineThumbB64 = inlineThumbB64
        self.blobIdB64 = blobIdB64
        self.keyB64 = keyB64
        self.nonceB64 = nonceB64
        self.mime = mime
        self.size = size
        self.name = name
        self.kind = kind
        self.durationMs = durationMs
        self.waveformB64 = waveformB64
        self.width = width
        self.height = height
        self.thumb = thumb
    }

    enum CodingKeys: String, CodingKey {
        case blobIdB64, keyB64, nonceB64, mime, size, name
        case kind, durationMs, waveformB64, width, height, thumb
        case title, artist
        case inlineThumbB64
    }

    // ADR-0047 — every media field is optional and read with `try?`: a row
    // written before the fields existed, or one whose optional metadata no
    // longer decodes, keeps the attachment itself (the envelope rule: bad
    // metadata is dropped, the attachment survives).
    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.blobIdB64 = try c.decode(String.self, forKey: .blobIdB64)
        self.keyB64 = try c.decode(String.self, forKey: .keyB64)
        self.nonceB64 = try c.decode(String.self, forKey: .nonceB64)
        self.mime = try c.decodeIfPresent(String.self, forKey: .mime)
        self.size = try c.decode(UInt64.self, forKey: .size)
        self.name = try c.decodeIfPresent(String.self, forKey: .name)
        self.kind = (try? c.decodeIfPresent(String.self, forKey: .kind)) ?? nil
        self.durationMs = (try? c.decodeIfPresent(UInt32.self, forKey: .durationMs)) ?? nil
        self.waveformB64 = (try? c.decodeIfPresent(String.self, forKey: .waveformB64)) ?? nil
        self.width = (try? c.decodeIfPresent(UInt32.self, forKey: .width)) ?? nil
        self.height = (try? c.decodeIfPresent(UInt32.self, forKey: .height)) ?? nil
        self.thumb = (try? c.decodeIfPresent(PersistedThumb.self, forKey: .thumb)) ?? nil
        self.title = (try? c.decodeIfPresent(String.self, forKey: .title)) ?? nil
        self.artist = (try? c.decodeIfPresent(String.self, forKey: .artist)) ?? nil
        self.inlineThumbB64 = (try? c.decodeIfPresent(String.self, forKey: .inlineThumbB64)) ?? nil
    }
}

/// ADR-0047 — JSON projection of a ``ThumbRef`` (the video-note poster blob).
public struct PersistedThumb: Codable, Equatable {
    public let blobIdB64: String
    public let keyB64: String
    public let nonceB64: String
    public let mime: String?
    public let size: UInt64
    public let width: UInt32?
    public let height: UInt32?

    public init(
        blobIdB64: String,
        keyB64: String,
        nonceB64: String,
        mime: String?,
        size: UInt64,
        width: UInt32?,
        height: UInt32?
    ) {
        self.blobIdB64 = blobIdB64
        self.keyB64 = keyB64
        self.nonceB64 = nonceB64
        self.mime = mime
        self.size = size
        self.width = width
        self.height = height
    }
}

// The `ChatMessage` ↔ `PersistedMessage` / `AttachmentRef` ↔
// `PersistedAttachment` bridge helpers depend on the full `LakkoCore`
// UniFFI surface and live in `MessageLogStore+ChatMessage.swift` (compiled
// only into the main app target). Keeping them out of THIS file is what
// makes `MessageLogStore` FFI-clean so the NSE — which links the slim
// `LakkoCoreExtension`, not the full `LakkoCore` — can read the per-group
// cursor (ADR-0041 Phase 3).
