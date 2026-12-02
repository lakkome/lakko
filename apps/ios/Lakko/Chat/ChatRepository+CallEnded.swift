// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import Foundation
import LakkoCore

/// `docs/ux/call-links.md` section 3.1 — telling the chats that a link call
/// ended.
extension ChatRepository {

    /// Send one `call ended` message into every chat on this device that
    /// shows a call invitation card of one of `linkIds` and has not been told
    /// yet. Nothing goes into a chat without such a card, a chat this device
    /// is no longer in, or a one-to-one whose session can no longer carry a
    /// message. Best-effort: a failed send is logged and left (the card then
    /// falls back to the 12-hour rule).
    public func postCallEnded(linkIds: [String]) async {
        let ids = Set(linkIds.filter(CallLinkEnd.isValidLinkId))
        guard !ids.isEmpty else { return }
        let origin = CallInviteUrl.defaultOrigin
        let targets = groups
            .map { hex, record in
                (hex, CallLinkEnd.linkIdsToReport(record.messages, linkIds: ids, ownOrigin: origin))
            }
            .filter { !$0.1.isEmpty }
            .sorted { $0.0 < $1.0 }
        for (groupIdHex, linkIdsHere) in targets {
            for linkId in linkIdsHere {
                await postCallEnded(groupIdHex: groupIdHex, linkId: linkId)
            }
        }
    }

    private func postCallEnded(groupIdHex: String, linkId: String) async {
        // A chat this device is no longer in takes nothing.
        guard isActive(groupIdHex: groupIdHex) != false else { return }
        // A dead one-to-one (ADR-0073 R.7) carries no new message.
        let route = HeldSend.opRoute(
            kind: isOneToOne(groupIdHex: groupIdHex) ? .chat : .group,
            unrepairableKeyB64: unrepairableKeyB64(groupIdHex: groupIdHex))
        guard route != .localOnly else { return }
        let envelope: Data
        do {
            envelope = try composeCallEndedEnvelope(linkId: linkId)
        } catch {
            NSLog("[chat] call ended: compose refused")
            return
        }
        do {
            _ = try await withCommitLock(groupIdHex: groupIdHex) { [self] in
                // Checked again under the lock: another post may have landed
                // while this one waited.
                guard let record = groups[groupIdHex],
                      !CallLinkEnd.linkIdsToReport(
                        record.messages, linkIds: [linkId], ownOrigin: CallInviteUrl.defaultOrigin
                      ).isEmpty
                else { return }
                // No wake: a `call ended` message is never a notification.
                let sent = try await sealAndPublishLocked(
                    groupIdHex: groupIdHex,
                    plaintextBytes: envelope,
                    attest: true)
                // Re-read: a predecessor may have replaced the record.
                if let current = groups[groupIdHex] {
                    current.putCallEndedRow(
                        linkId: linkId, messageId: sent.messageId, createdAt: sent.createdAt)
                }
            }
        } catch {
            NSLog("[chat] call ended: send failed (%@)", ErrorLogTag.of(error))
            return
        }
        persistMessageLogBestEffort()
        persistSnapshotBestEffort()
        state = state.with(threads: buildThreadList())
    }
}
