// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import LakkoCore
import SwiftUI

/// A call invitation in a conversation (`docs/ux/call-links.md` section 3).
///
/// `Invite contacts` sends the call's link as a message, and a message whose
/// whole text is exactly one call link of this deployment
/// (``CallInviteLink/callInviteOf(_:ownOrigin:)``) is drawn as this: a phone
/// glyph, `Call invitation`, and a `Join` button that opens the call through
/// the app's own `/c/` link handling. It does not ring anyone; it is a
/// message.
///
/// Section 3.1 (2026-12-01): once the chat holds a `call ended` message for
/// the link, the card says `Call ended at <time>` and has no `Join`; with no
/// such message, a card 12 hours old says `Call link expired`. The state is
/// the shared rule's (``CallLinkEnd/cardState(sentAtMs:endedAtMs:nowMs:)``),
/// redrawn by itself when a live card reaches the link's lifetime.
///
/// Drawn inside the bubble, so it takes the bubble's foreground.
struct CallInvitationCard: View {
    /// Which bubble this sits in.
    let outgoing: Bool
    /// The DS time of the card's message, `nil` when it does not parse.
    var sentAtMs: Int64? = nil
    /// The DS time of the chat's earliest `call ended` message for this link.
    var endedAtMs: Int64? = nil
    let onJoin: () -> Void

    @ObservedObject private var l10n = Localization.shared
    /// ADR-0099 step 3 — a suspended account joins no calls: no Join pill.
    @Environment(\.accountSuspended) private var accountSuspended

    var body: some View {
        if let expiry = CallLinkEnd.expiryMs(sentAtMs: sentAtMs, endedAtMs: endedAtMs),
           expiry > ChatRepository.nowMs() {
            // Live now; redraw when the link's lifetime passes.
            TimelineView(.explicit([Date(timeIntervalSince1970: Double(expiry) / 1000)])) { context in
                card(nowMs: Int64(context.date.timeIntervalSince1970 * 1000))
            }
        } else {
            card(nowMs: ChatRepository.nowMs())
        }
    }

    private func card(nowMs: Int64) -> some View {
        let state = CallLinkEnd.cardState(sentAtMs: sentAtMs, endedAtMs: endedAtMs, nowMs: nowMs)
        return HStack(spacing: 10) {
            LkIconView(.phoneFill, size: 20, relativeTo: nil)
                .frame(width: 36, height: 36)
                .background(
                    Circle().fill(
                        (outgoing ? Color.lakkoAccentForeground : Color.lakkoText).opacity(0.14)))
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 2) {
                Text(l10n.t("chat.call_invite.title"))
                    .font(.body.weight(.semibold))
                    .lineLimit(2)
                if let line = secondLine(state, nowMs: nowMs) {
                    Text(line)
                        .font(.footnote)
                        .opacity(0.75)
                        .lineLimit(2)
                        .accessibilityIdentifier(CallInvitationCard.stateLineAccessibilityID)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            if state == .live, !accountSuspended {
                Button(action: onJoin) {
                    Text(l10n.t("chat.call.join_short"))
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(outgoing ? Color.lakkoAccent : Color.lakkoAccentForeground)
                        .padding(.horizontal, 14)
                        .frame(minHeight: 34)
                        .background(
                            Capsule().fill(outgoing ? Color.lakkoAccentForeground : Color.lakkoAccent))
                        // The touch target stays at 44 pt around the 34 pt pill.
                        .padding(.vertical, 5)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityIdentifier(CallInvitationCard.joinAccessibilityID)
            }
        }
        .frame(minWidth: 220)
        .accessibilityElement(children: .contain)
    }

    /// The line under `Call invitation`: none while the call can be joined.
    private func secondLine(_ state: CallLinkCard, nowMs: Int64) -> String? {
        switch state {
        case .live:
            return nil
        case .ended:
            guard let endedAtMs else { return nil }
            let time = CallLinkEnd.endedTimeLabel(
                ms: endedAtMs, nowMs: nowMs, calendar: .current, locale: l10n.locale)
            return l10n.t("chat.call_invite.ended_at", texts: ["time": time])
        case .expired:
            return l10n.t("chat.call_invite.expired")
        }
    }

    static let joinAccessibilityID = "call-invitation-join"
    static let stateLineAccessibilityID = "call-invitation-state"
}
