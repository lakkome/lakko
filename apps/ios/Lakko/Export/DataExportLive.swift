// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import Foundation
import LakkoCore

/// `docs/ux/settings.md` section 9.3 — the export's source wired to what this
/// device holds: the message log, the stored channel posts, the contacts, the
/// synced settings, the own profile. Read when the export reads it, never
/// copied ahead.
extension DataExportSource {
    @MainActor
    static func live(
        account: SessionAccount,
        authRepository: AuthRepository,
        chatRepository: ChatRepository,
        chatList: ChatListViewModel,
        contacts: ContactsRepository,
        channels: ChannelsUiState,
        sync: DeviceGroupSyncRepository
    ) -> DataExportSource {
        let accountIdB64 = account.accountIdB64
        let profiles = ProfileDirectory.shared
        func ownName() -> String {
            let name = profiles.ownProfile?.displayName?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            return name.isEmpty ? account.username : name
        }
        func hex(_ data: Data) -> String { data.map { String(format: "%02x", $0) }.joined() }
        return DataExportSource(
            accountJson: {
                let client = WebauthnClient()
                client.setSessionToken(authRepository.identitySecrets?.sessionToken)
                return try ExportModel.encode(try await client.exportAccount())
            },
            ownName: ownName,
            username: { account.username },
            photo: {
                guard let avatar = profiles.ownProfile?.avatar else { return nil }
                return AvatarDiskCache().read(blobIdHex: avatar.still.blobIdHex, kind: .still)
            },
            contacts: {
                contacts.state.accepted.map { c in
                    let resolved = profiles.resolve(signatureKey: c.request.fromPubkey)
                    let renamed = c.displayName?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                    return ExportModel.Contact(
                        name: renamed.isEmpty ? resolved.name : renamed,
                        username: resolved.verifiedUsername,
                        accountKey: base64Encode(c.request.fromPubkey))
                }
            },
            settings: {
                let flags = sync.flags
                let blocked = BlockList.shared.entries.map {
                    ExportModel.Blocked(
                        accountKey: base64Encode($0.accountKey),
                        blockedAt: ExportModel.isoUtc(ms: Int64($0.blockedAtMs)))
                }
                let setting = ReachCenter.shared.setting
                let mode: String
                switch setting.mode {
                case .nobody: mode = "nobody"
                case .some: mode = "some"
                case .everyone: mode = "everyone"
                }
                return ExportModel.Settings(
                    folders: sync.folders.map { f in
                        ExportModel.Folder(
                            name: f.meta.name,
                            conversations: f.included.map { hex($0.id) },
                            pinned: f.pinned.map { hex($0.id) })
                    },
                    pinned: flags.filter { $0.value.pinned }.keys.sorted(),
                    muted: flags.filter { $0.value.muted }.keys.sorted(),
                    archived: flags.filter { $0.value.archived }.keys.sorted(),
                    blocked: blocked,
                    whoCanFindMe: ExportModel.WhoCanFindMe(
                        mode: mode, contactsOfContacts: setting.contactsOfContacts))
            },
            conversations: {
                var out: [DataExportSource.Conversation] = []
                let groups = chatRepository.messageLogStore.getLog(accountIdB64: accountIdB64)?.groups ?? [:]
                // One entry per conversation, as the chat list draws one row
                // (ADR-0073 R.5): a conversation kept in several segments is
                // merged, under its current group's id.
                var covered: Set<String> = []
                for plan in chatRepository.conversationPlans() {
                    let segments = plan.heldSegments
                    covered.formUnion(segments)
                    guard let headIndex = segments.firstIndex(of: plan.headHex) else { continue }
                    var parts: [ExportModel.Segment<[AttachmentRef]>] = []
                    for (i, hex) in segments.enumerated() {
                        guard let group = groups[hex] else { continue }
                        // A segment past the head (rare) is numbered beyond
                        // every older one, so no two ids clash.
                        let distance = i <= headIndex ? headIndex - i : segments.count + (i - headIndex)
                        var refs: [Int64: [AttachmentRef]] = [:]
                        for m in group.messages where !m.attachments.isEmpty {
                            refs[m.messageId] = m.toChatMessage()?.attachments ?? []
                        }
                        parts.append(ExportModel.Segment(
                            distanceFromHead: distance, rows: group.messages.map(ExportModel.source), refs: refs))
                    }
                    guard !parts.isEmpty else { continue }
                    let merged = ExportModel.mergeSegments(parts)
                    let kind: ExportModel.ChatKind =
                        chatRepository.conversationKind(groupIdHex: plan.headHex) == .chat ? .oneToOne : .group
                    out.append(DataExportSource.Conversation(
                        id: plan.headHex, kind: kind, title: chatList.title(groupIdHex: plan.headHex),
                        rows: merged.rows, refs: merged.refs))
                }
                // A log no held group stands for any more is still this
                // device's history: its own entry.
                for (groupIdHex, group) in groups where !covered.contains(groupIdHex) {
                    var refs: [Int64: [AttachmentRef]] = [:]
                    for m in group.messages where !m.attachments.isEmpty {
                        refs[m.messageId] = m.toChatMessage()?.attachments ?? []
                    }
                    let kind: ExportModel.ChatKind =
                        chatRepository.conversationKind(groupIdHex: groupIdHex) == .chat ? .oneToOne : .group
                    out.append(DataExportSource.Conversation(
                        id: groupIdHex, kind: kind, title: chatList.title(groupIdHex: groupIdHex),
                        rows: group.messages.map(ExportModel.source), refs: refs))
                }
                // Channel posts this device stored (ADR-0063 channel post log).
                let posts = ChannelPostLogStore().get(accountIdB64: accountIdB64)?.channels ?? [:]
                let own = Set(channels.keysByChannel.keys)
                for (channelId, slot) in posts {
                    let title = channels.channels.first { $0.id == channelId }?.title ?? "@channel"
                    var refs: [Int64: [AttachmentRef]] = [:]
                    let rows = slot.posts.map { p -> ExportModel.SourceMessage in
                        let id = Int64(bitPattern: p.cursor)
                        let attachments = p.attachments ?? []
                        if !attachments.isEmpty { refs[id] = p.attachmentRefs }
                        return ExportModel.SourceMessage(
                            id: id,
                            createdAt: ExportModel.isoUtc(ms: p.serverTsMs),
                            direction: own.contains(channelId) ? "outgoing" : "incoming",
                            authorKeyB64: nil,
                            authorName: title,
                            text: p.text.isEmpty ? (p.caption ?? "") : p.text,
                            attachments: attachments.map {
                                ExportModel.SourceAttachment(mime: $0.mime, size: $0.size, name: $0.name)
                            })
                    }
                    out.append(DataExportSource.Conversation(
                        id: channelId, kind: .channel, title: title, rows: rows, refs: refs))
                }
                // A stable order: by title, then id.
                return out.sorted {
                    $0.title.localizedStandardCompare($1.title) == .orderedSame
                        ? $0.id < $1.id
                        : $0.title.localizedStandardCompare($1.title) == .orderedAscending
                }
            },
            authorName: { key in
                guard let key else { return ResolvedDisplayName.placeholderMember }
                return profiles.resolve(signatureKeyB64: key)?.name ?? ResolvedDisplayName.placeholderMember
            },
            fetchAttachment: { ref in
                do {
                    return try await AttachmentBridge.downloadAndDecrypt(ref: ref)
                } catch AttachmentBridgeError.missing {
                    return nil
                }
            },
            appVersion: {
                let info = Bundle.main.infoDictionary ?? [:]
                let short = info["CFBundleShortVersionString"] as? String ?? ""
                let build = info["CFBundleVersion"] as? String ?? ""
                return build.isEmpty || build == short ? short : "\(short) (\(build))"
            })
    }
}
