// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import SwiftUI

/// Settings > Appearance > Theme (`docs/ux/settings.md` section 7.1): three
/// cards side by side, each a miniature chat drawn in that theme's own
/// colours (System: light on the start half, dark on the end half), the icon
/// and the label under it. The selected card carries a 2 pt accent border and
/// a check badge. Each card is one radio button; the preview is decorative.
struct ThemePreviewCards: View {
    @Binding var selection: AppearanceSetting
    @ObservedObject private var l10n = Localization.shared

    var body: some View {
        HStack(spacing: 10) {
            ForEach(AppearanceSetting.allCases) { option in
                card(option)
            }
        }
    }

    private func icon(_ option: AppearanceSetting) -> LkIcon {
        switch option {
        case .system: return .display
        case .light: return .sun
        case .dark: return .moon
        }
    }

    private func card(_ option: AppearanceSetting) -> some View {
        let selected = option == selection
        return Button { selection = option } label: {
            VStack(spacing: 8) {
                preview(option)
                    .frame(height: 96)
                    .frame(maxWidth: .infinity)
                    .clipShape(RoundedRectangle(cornerRadius: LakkoRadius.control))
                    .accessibilityHidden(true)
                HStack(spacing: 4) {
                    LkIconView(icon(option), size: 16, relativeTo: .footnote)
                    Text(l10n.t(option.labelKey))
                        .font(.footnote)
                        .lineLimit(1)
                        .minimumScaleFactor(0.8)
                }
                .foregroundStyle(Color.lakkoText)
            }
            .padding(6)
            .background(Color.lakkoSurface)
            .clipShape(RoundedRectangle(cornerRadius: LakkoRadius.card))
            .overlay(
                RoundedRectangle(cornerRadius: LakkoRadius.card)
                    .stroke(selected ? Color.lakkoAccent : Color.lakkoBorder, lineWidth: selected ? 2 : 1))
            .overlay(alignment: .topTrailing) {
                if selected {
                    LkIconView(.checkmarkCircleFill, size: 18, relativeTo: nil)
                        .foregroundStyle(Color.lakkoAccent)
                        .background(Circle().fill(Color.lakkoSurface))
                        .offset(x: 6, y: -6)
                }
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(l10n.t(option.labelKey))
        .accessibilityAddTraits(selected ? [.isSelected, .isButton] : [.isButton])
        .accessibilityIdentifier("theme-\(option.rawValue)")
    }

    @ViewBuilder
    private func preview(_ option: AppearanceSetting) -> some View {
        switch option {
        case .light:
            MiniChat().environment(\.colorScheme, .light)
        case .dark:
            MiniChat().environment(\.colorScheme, .dark)
        case .system:
            GeometryReader { geo in
                ZStack {
                    MiniChat().environment(\.colorScheme, .dark)
                    MiniChat()
                        .environment(\.colorScheme, .light)
                        .mask(alignment: .leading) {
                            Rectangle().frame(width: geo.size.width / 2)
                        }
                    Rectangle()
                        .fill(Color.lakkoBorder)
                        .frame(width: 1)
                        .environment(\.colorScheme, .dark)
                }
            }
        }
    }
}

/// A chat in miniature: header with an avatar and a name bar, an incoming
/// bubble of two bars, an outgoing bubble in the accent colour, a composer
/// strip. Text is drawn as bars, never as letters. Colours come from the
/// environment's colour scheme, so the same view draws either theme.
private struct MiniChat: View {
    var body: some View {
        VStack(alignment: .leading, spacing: 5) {
            HStack(spacing: 4) {
                Circle().fill(Color.lakkoAccentSoft).frame(width: 10, height: 10)
                bar(Color.lakkoText.opacity(0.7), width: 26, height: 4)
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 6)
            .frame(height: 16)
            .background(Color.lakkoSurface)
            VStack(alignment: .leading, spacing: 2) {
                bar(Color.lakkoText.opacity(0.6), width: 30, height: 3)
                bar(Color.lakkoText.opacity(0.6), width: 20, height: 3)
            }
            .padding(5)
            .background(RoundedRectangle(cornerRadius: 6).fill(Color.lakkoSurfaceSunken))
            .padding(.leading, 6)
            HStack {
                Spacer(minLength: 0)
                bar(Color.lakkoAccentForeground.opacity(0.9), width: 24, height: 3)
                    .padding(5)
                    .background(RoundedRectangle(cornerRadius: 6).fill(Color.lakkoAccent))
            }
            .padding(.trailing, 6)
            Spacer(minLength: 0)
            RoundedRectangle(cornerRadius: 4)
                .fill(Color.lakkoSurfaceSunken)
                .frame(height: 10)
                .padding(.horizontal, 6)
                .padding(.bottom, 5)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        .background(Color.lakkoBackground)
    }

    private func bar(_ color: Color, width: CGFloat, height: CGFloat) -> some View {
        Capsule().fill(color).frame(width: width, height: height)
    }
}
