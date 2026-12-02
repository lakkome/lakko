// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import Foundation
import LakkoCore

/// `docs/ux/settings.md` section 9 — what this device holds, as the export
/// reads it. Built by the composition root from the stores the app already
/// keeps; nothing here touches a server except ``accountJson`` and
/// ``fetchAttachment``.
struct DataExportSource {

    /// One conversation, in the order the archive numbers them.
    struct Conversation {
        let id: String
        let kind: ExportModel.ChatKind
        let title: String
        let rows: [ExportModel.SourceMessage]
        /// The attachment refs of each row, by message id, in the row's order.
        let refs: [Int64: [AttachmentRef]]
    }

    /// `GET /account/export`, as the bytes of `account.json`.
    var accountJson: () async throws -> Data
    var ownName: () -> String
    var username: () -> String
    /// The profile photo as this device holds it, `nil` when it holds none.
    var photo: () -> Data?
    var contacts: () -> [ExportModel.Contact]
    var settings: () -> ExportModel.Settings
    var conversations: () -> [Conversation]
    /// The display name of an author key.
    var authorName: (String?) -> String
    /// A file's plaintext; `nil` when the server answers that it is gone.
    var fetchAttachment: (AttachmentRef) async throws -> Data?
    var appVersion: () -> String
}

/// The sizes the export page shows, worked out on the device (spec 9.1).
struct DataExportSizes: Equatable {
    var bytes: [ExportModel.Part: UInt64] = [:]

    static func estimate(_ source: DataExportSource) -> DataExportSizes {
        var out = DataExportSizes()
        let profile = ExportModel.Profile(name: source.ownName(), username: nil, photo: nil)
        out.bytes[.profile] = UInt64((try? ExportModel.encode(profile))?.count ?? 0)
            + UInt64(source.photo()?.count ?? 0)
        out.bytes[.contacts] = UInt64((try? ExportModel.encode(ExportModel.Contacts(contacts: source.contacts())))?.count ?? 0)
        out.bytes[.settings] = UInt64((try? ExportModel.encode(source.settings()))?.count ?? 0)
        var chats: UInt64 = 0
        var media: UInt64 = 0
        for c in source.conversations() {
            let messages = ExportModel.messages(c.rows, ownName: "", author: { _ in "" })
            let json = UInt64((try? ExportModel.encode(ExportModel.Chat(title: c.title, kind: c.kind, messages: messages)))?.count ?? 0)
            // The readable page is about as large again as the JSON.
            chats += json * 2
            for row in c.rows where ExportModel.isExported(row) {
                media += row.attachments.reduce(0) { $0 + $1.size }
            }
        }
        out.bytes[.chats] = chats
        out.bytes[.media] = media
        return out
    }

    func total(_ parts: Set<ExportModel.Part>) -> UInt64 {
        parts.reduce(0) { $0 + (bytes[$1] ?? 0) }
    }
}

/// Where the export stands, for the page.
enum DataExportPhase: Equatable {
    case choosing
    case running(step: String, fraction: Double)
    /// The file is made; the save dialog asks where it goes.
    case saving(url: URL, size: UInt64)
    case done(name: String, size: UInt64)
    case failed
}

/// Writes the archive to a file, streamed: every byte the core's
/// ``ExportArchive`` returns and every chunk of an entry go to the file in
/// order, so the whole archive is never in memory.
final class ExportZipWriter {
    private let handle: FileHandle
    private let archive = ExportArchive()
    /// Chosen, not measured: small enough to keep memory flat.
    static let chunk = 256 * 1024

    init(url: URL) throws {
        guard FileManager.default.createFile(atPath: url.path, contents: nil) else {
            throw CocoaError(.fileWriteUnknown)
        }
        handle = try FileHandle(forWritingTo: url)
    }

    func entry(_ path: String, _ data: Data, modifiedMs: Int64) throws {
        try handle.write(contentsOf: archive.beginEntry(path: path, modifiedUnixMs: modifiedMs))
        var offset = 0
        while offset < data.count {
            let end = min(offset + Self.chunk, data.count)
            let piece = data.subdata(in: offset..<end)
            try archive.update(chunk: piece)
            try handle.write(contentsOf: piece)
            offset = end
        }
        try handle.write(contentsOf: archive.endEntry())
    }

    func finish() throws -> UInt64 {
        try handle.write(contentsOf: archive.finish())
        try handle.synchronize()
        try handle.close()
        return archive.bytesWritten()
    }

    func abandon() {
        try? handle.close()
    }
}

/// One export run (spec 9.2): the steps, their progress, cancellation.
@MainActor
final class DataExportRunner: ObservableObject {
    @Published private(set) var phase: DataExportPhase = .choosing
    @Published private(set) var sizes: DataExportSizes?
    @Published var chosen: Set<ExportModel.Part> = Set(ExportModel.Part.allCases.filter(\.defaultOn))

    private let source: DataExportSource
    private var task: Task<Void, Never>?
    private var target: URL?

    init(source: DataExportSource) {
        self.source = source
    }

    var isRunning: Bool {
        if case .running = phase { return true }
        return false
    }

    /// Work out the sizes once, off the first frame.
    func estimate() async {
        guard sizes == nil else { return }
        await Task.yield()
        sizes = DataExportSizes.estimate(source)
    }

    var suggestedName: String {
        ExportModel.archiveName(username: source.username(), date: Date())
    }

    /// Start making the file. iOS has no save dialog that hands an app a
    /// file to stream into, so the file is made in this app's temporary
    /// folder first and the save dialog then MOVES it where the person
    /// chooses (nothing is copied twice).
    func start() {
        guard !isRunning, !chosen.isEmpty else { return }
        phase = .running(step: Localization.text("export.progress.preparing"), fraction: 0)
        let parts = chosen
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("export", isDirectory: true)
        try? FileManager.default.removeItem(at: folder)
        try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        task = Task { [weak self] in
            await self?.run(folder: folder, parts: parts)
        }
    }

    /// The save dialog closed: `saved` when the file went where the person
    /// chose. Cancelled, the file is deleted and the page is back to its
    /// choices.
    func finishSaving(saved: Bool, as savedName: String? = nil) {
        guard case .saving(let url, let size) = phase else { return }
        if saved {
            phase = .done(name: savedName ?? url.lastPathComponent, size: size)
        } else {
            try? FileManager.default.removeItem(at: url)
            phase = .choosing
        }
        target = nil
    }

    /// Cancel at once and delete the partial file.
    func cancel() {
        task?.cancel()
        task = nil
        if let target { try? FileManager.default.removeItem(at: target) }
        target = nil
        phase = .choosing
    }

    func reset() {
        phase = .choosing
    }

    private func step(_ text: String, _ fraction: Double) {
        guard !Task.isCancelled else { return }
        phase = .running(step: text, fraction: max(0, min(1, fraction)))
    }

    private func run(folder: URL, parts: Set<ExportModel.Part>) async {
        let url = folder.appendingPathComponent(suggestedName)
        target = url
        let writer: ExportZipWriter
        do {
            writer = try ExportZipWriter(url: url)
        } catch {
            NSLog("[export] ERR could not create the file")
            fail(url)
            return
        }
        do {
            let size = try await write(writer, parts: parts)
            guard !Task.isCancelled else { return }
            phase = .saving(url: url, size: size)
        } catch {
            writer.abandon()
            if Task.isCancelled { return }
            NSLog("[export] ERR export failed")
            fail(url)
        }
    }

    private func fail(_ url: URL) {
        try? FileManager.default.removeItem(at: url)
        target = nil
        phase = .failed
    }

    private func write(_ zip: ExportZipWriter, parts: Set<ExportModel.Part>) async throws -> UInt64 {
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let source = self.source
        let readme = exportReadme(
            exportDateIso: ExportModel.isoUtc(ms: now),
            appVersion: source.appVersion(),
            parts: ExportParts(
                profile: parts.contains(.profile), contacts: parts.contains(.contacts),
                chats: parts.contains(.chats), media: parts.contains(.media),
                settings: parts.contains(.settings)))
        try zip.entry("README.txt", Data(readme.utf8), modifiedMs: now)
        try Task.checkCancellation()
        // Always in the file (spec 9.1).
        let account = try await source.accountJson()
        try Task.checkCancellation()
        try zip.entry("account.json", account, modifiedMs: now)

        if parts.contains(.profile) {
            step(Localization.text("export.part.profile"), 0.02)
            let photo = source.photo()
            let profile = ExportModel.Profile(
                name: source.ownName(),
                username: source.username().isEmpty ? nil : source.username(),
                photo: photo == nil ? nil : "profile/photo.jpg")
            try zip.entry("profile.json", ExportModel.encode(profile), modifiedMs: now)
            if let photo { try zip.entry("profile/photo.jpg", photo, modifiedMs: now) }
        }
        if parts.contains(.contacts) {
            step(Localization.text("export.part.contacts"), 0.04)
            try zip.entry(
                "contacts.json", ExportModel.encode(ExportModel.Contacts(contacts: source.contacts())),
                modifiedMs: now)
        }
        if parts.contains(.settings) {
            step(Localization.text("export.part.settings"), 0.06)
            try zip.entry("settings.json", ExportModel.encode(source.settings()), modifiedMs: now)
        }
        try Task.checkCancellation()

        if parts.contains(.chats) || parts.contains(.media) {
            try await writeChats(zip, parts: parts, now: now)
        }
        try Task.checkCancellation()
        return try zip.finish()
    }

    private func writeChats(_ zip: ExportZipWriter, parts: Set<ExportModel.Part>, now: Int64) async throws {
        let source = self.source
        let conversations = source.conversations()
        let withMedia = parts.contains(.media)
        let withChats = parts.contains(.chats)
        let totalFiles = withMedia
            ? conversations.reduce(0) { total, c in
                total + c.rows.filter(ExportModel.isExported).reduce(0) { $0 + $1.attachments.count }
            }
            : 0
        var filesDone = 0
        var index: [ExportModel.IndexEntry] = []
        let ownName = source.ownName()
        for (i, c) in conversations.enumerated() {
            try Task.checkCancellation()
            let n = i + 1
            var written: [String: String] = [:]
            var gone: Set<String> = []
            if withMedia {
                for row in c.rows where ExportModel.isExported(row) {
                    for (j, ref) in (c.refs[row.id] ?? []).enumerated() {
                        try Task.checkCancellation()
                        filesDone += 1
                        step(
                            Localization.text(
                                "export.progress.files",
                                texts: ["done": "\(filesDone)", "total": "\(totalFiles)"]),
                            0.1 + 0.8 * Double(filesDone) / Double(max(totalFiles, 1)))
                        let key = "\(row.id):\(j)"
                        let bytes: Data?
                        do {
                            bytes = try await source.fetchAttachment(ref)
                        } catch is CancellationError {
                            throw CancellationError()
                        }
                        try Task.checkCancellation()
                        guard let bytes else {
                            gone.insert(key)
                            continue
                        }
                        let name = ExportModel.mediaFileName(
                            messageId: row.id, index: j, name: ref.name,
                            safe: { exportSafeFileName(title: $0, maxChars: 80) })
                        try zip.entry("media/\(n)/\(name)", bytes, modifiedMs: now)
                        written[key] = name
                    }
                }
            }
            guard withChats else { continue }
            step(
                Localization.text("export.progress.chats", texts: ["done": "\(n)", "total": "\(conversations.count)"]),
                (withMedia ? 0.9 : 0.1) + (withMedia ? 0.08 : 0.88) * Double(n) / Double(max(conversations.count, 1)))
            let messages = ExportModel.messages(
                c.rows, ownName: ownName, author: source.authorName,
                attachmentFile: { written["\($0):\($1)"] },
                attachmentGone: { gone.contains("\($0):\($1)") })
            let chat = ExportModel.Chat(title: c.title, kind: c.kind, messages: messages)
            let json = try ExportModel.encode(chat)
            let stem = exportChatEntryStem(index1based: UInt32(n), title: c.title)
            try zip.entry("chats/\(stem).json", json, modifiedMs: now)
            let html = try exportRenderChatHtml(
                chatJson: String(decoding: json, as: UTF8.self), index1based: UInt32(n), mediaPresent: withMedia)
            try zip.entry("chats/\(stem).html", Data(html.utf8), modifiedMs: now)
            index.append(ExportModel.IndexEntry(
                n: n, id: c.id, kind: c.kind, title: c.title,
                json: "chats/\(stem).json", html: "chats/\(stem).html"))
            await Task.yield()
        }
        if withChats {
            try zip.entry("chats/index.json", ExportModel.encode(ExportModel.Index(chats: index)), modifiedMs: now)
        }
    }
}
