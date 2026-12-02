// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import SwiftUI

/// The navigation rail of a wide window (`docs/ux/navigation.md` section
/// 9.2; design system "Nav rail"): Lakko's own, not `TabView`'s iPad bar or
/// sidebar, so it looks like the desktop rail (`apps/web/src/ui/AppShell.tsx`,
/// `.lk-rail`) and Android's.
///
/// 72 wide, the logo at the top, the five destinations in their order as an
/// icon with an 11-point label, the same badges the tab bar carries, the
/// selected one an accent icon on an accent-soft pill, the own avatar at the
/// bottom opening Settings > Profile. Full height inside the safe area,
/// and clear of the window's corners (``lakkoClearOfWindowCorners(_:)``).
struct NavRail: View {
    @Binding var selection: SessionTab
    /// The Contacts badge: incoming requests waiting (the tab bar's badge).
    let contactRequestsWaiting: Int
    let account: SessionAccount
    /// The avatar: Settings > Profile.
    let onOpenProfile: () -> Void

    @ObservedObject private var l10n = Localization.shared

    /// The height the rail's content needs (logo, five destinations,
    /// avatar). Chosen from the layout, not measured.
    private static let contentMinHeight: CGFloat = 470

    var body: some View {
        // Laid out from the top of the space it is given and never shorter
        // than its content: when the keyboard leaves less height, the logo
        // and the destinations stay where they are and the avatar is what
        // goes under the keyboard (nothing is squeezed or pushed off the top).
        GeometryReader { space in
            content
                .frame(minHeight: max(space.size.height, Self.contentMinHeight), alignment: .top)
        }
        // In an iPad window with window controls the rail is under them at
        // the window's top leading corner: the logo starts below them.
        .lakkoClearOfWindowCorners(.top)
        .frame(width: WindowLayout.railWidth)
        .background(Color.lakkoSurface.ignoresSafeArea())
        .overlay(alignment: .trailing) {
            Rectangle().fill(Color.lakkoBorder).frame(width: 1).ignoresSafeArea()
        }
        .accessibilityElement(children: .contain)
        .accessibilityLabel(l10n.t("nav.rail_a11y"))
    }

    private var content: some View {
        VStack(spacing: 6) {
            LakkoBrandMark(size: 40)
                .clipShape(RoundedRectangle(cornerRadius: 11, style: .continuous))
                .padding(.bottom, 12)
                .accessibilityHidden(true)
            item(.chats, key: "nav.chats", icon: .chat, selectedIcon: .chatFill)
            item(.feed, key: "nav.feed", icon: .feed, selectedIcon: .feedFill)
            item(.contacts, key: "nav.contacts", icon: .personSquare, selectedIcon: .personSquareFill,
                 badge: ContactsViewModel.requestsBadge(waiting: contactRequestsWaiting))
            item(.calls, key: "nav.calls", icon: .phone, selectedIcon: .phoneFill)
            RailSettingsItem(selected: selection == .settings) { selection = .settings }
            Spacer(minLength: 0)
            RailOwnAvatar(account: account, action: onOpenProfile)
        }
        .padding(.vertical, 16)
        .frame(width: WindowLayout.railWidth)
    }

    private func item(
        _ tab: SessionTab, key: String, icon: LkIcon, selectedIcon: LkIcon, badge: String? = nil
    ) -> some View {
        RailItem(
            title: l10n.t(key), icon: selection == tab ? selectedIcon : icon,
            selected: selection == tab, badge: badge, accessibilityTitle: nil
        ) { selection = tab }
    }
}

/// One destination of the rail.
private struct RailItem: View {
    let title: String
    let icon: LkIcon
    let selected: Bool
    let badge: String?
    /// The spoken name when it differs from the title (Settings with a
    /// pending device).
    let accessibilityTitle: String?
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            VStack(spacing: 3) {
                LkIconView(icon, size: 24, relativeTo: nil)
                Text(title)
                    .font(.system(size: 11, weight: selected ? .semibold : .medium))
                    .lineLimit(1)
                    .minimumScaleFactor(0.8)
            }
            .foregroundStyle(selected ? Color.lakkoAccent : Color.lakkoTextMuted)
            .frame(width: 60)
            .padding(.vertical, 8)
            .background(
                RoundedRectangle(cornerRadius: 12, style: .continuous)
                    .fill(selected ? Color.lakkoAccentSoft : Color.clear))
            .overlay(alignment: .topTrailing) {
                if let badge {
                    Text(badge)
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(Color.lakkoAccentForeground)
                        .padding(.horizontal, 5)
                        .frame(minWidth: 18, minHeight: 18)
                        .background(Capsule().fill(Color.lakkoAccent))
                        .offset(x: -4, y: 2)
                        .accessibilityHidden(true)
                }
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(accessibilityTitle ?? title)
        .accessibilityValue(badge ?? "")
        .accessibilityAddTraits(selected ? .isSelected : [])
    }
}

/// Settings, with the exclamation-mark badge while a device added to the
/// account is pending here (UX 17.5), observed in its own view as the tab
/// bar's ``SettingsTabAttention`` does.
private struct RailSettingsItem: View {
    let selected: Bool
    let action: () -> Void
    @ObservedObject private var notice = NewDeviceNoticeCenter.shared
    @ObservedObject private var l10n = Localization.shared

    var body: some View {
        let attention = notice.badgeVisible
        RailItem(
            title: l10n.t("nav.settings"), icon: selected ? .gearFill : .gear,
            selected: selected, badge: attention ? "!" : nil,
            accessibilityTitle: attention ? l10n.t("nav.settings.attention_a11y") : nil,
            action: action)
    }
}

/// The own avatar at the bottom of the rail: Settings > Profile.
private struct RailOwnAvatar: View {
    let account: SessionAccount
    let action: () -> Void
    @ObservedObject private var profiles = ProfileDirectory.shared
    @ObservedObject private var l10n = Localization.shared

    var body: some View {
        let name = Self.displayName(profiles.ownProfile?.displayName, username: account.username)
        Button(action: action) {
            InitialsAvatar(name: name, identity: account.accountIdB64, size: 40, photo: .own)
                .frame(width: 60, height: 48)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(l10n.t("settings.section.profile"))
    }

    private static func displayName(_ profileName: String?, username: String) -> String {
        let trimmed = profileName?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return trimmed.isEmpty ? username : trimmed
    }
}
