// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import PhotosUI
import SwiftUI
import UIKit

/// Settings > Appearance (`docs/ux/settings.md` section 7.1, amended
/// 2026-12-02): a live chat preview drawn with the app's own message rows, in
/// the theme in force, the chosen text size and the chosen chat background.
/// Decorative: it takes no taps.
struct AppearanceChatPreview: View {
    let scale: CGFloat
    @ObservedObject private var l10n = Localization.shared
    /// The preview's own width: in the iPad Settings list column (about
    /// 280 pt) a fixed 260 pt bubble beside the author column was cut
    /// ("Good mornin..."); the bubbles take the share of the width a chat
    /// gives them (ChatScreen: 0.78), at most 260 pt.
    @State private var width: CGFloat = 320

    private var bubbleWidth: CGFloat { min(260, max(120, width * 0.78)) }

    private var time: String {
        Date().formatted(Date.FormatStyle(date: .omitted, time: .shortened).locale(l10n.locale))
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            MessageRow(
                message: ChatMessage(
                    messageId: 1, direction: .incoming,
                    text: l10n.t("settings.appearance.preview.incoming"),
                    createdAt: "2026-12-02T10:00:00Z", authorKeyB64: "preview-author"),
                ownIdentity: nil,
                authorName: l10n.t("settings.appearance.preview.author"),
                showsSenderColumn: true,
                timeLabel: time,
                maxBubbleWidth: bubbleWidth,
                actionsAvailable: false,
                readState: nil,
                onPreview: { _ in }, onEdit: {}, onDelete: {}, onReact: { _ in })
                // In a List row a wrapping text beside the author column was
                // given one line and cut ("Good mornin..."); take the height
                // the text needs at the width offered.
                .fixedSize(horizontal: false, vertical: true)
            MessageRow(
                message: ChatMessage(
                    messageId: 2, direction: .outgoing,
                    text: l10n.t("settings.appearance.preview.outgoing"),
                    createdAt: "2026-12-02T10:01:00Z", authorKeyB64: nil),
                ownIdentity: nil,
                timeLabel: time,
                maxBubbleWidth: bubbleWidth,
                actionsAvailable: false,
                readState: .read,
                onPreview: { _ in }, onEdit: {}, onDelete: {}, onReact: { _ in })
                .fixedSize(horizontal: false, vertical: true)
        }
        .padding(.vertical, 16)
        .padding(.horizontal, 12)
        .frame(maxWidth: .infinity)
        .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { width = $0 }
        .background { ChatBackgroundLayer() }
        .environment(\.chatTextScale, scale)
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }
}

/// Settings > Chat background (`docs/ux/settings.md` section 7.2): None, the
/// six built-ins and the person's photo, as square tiles; "Choose a photo"
/// opens the system photo picker, "Remove photo" goes back to None.
struct ChatBackgroundPicker: View {
    @ObservedObject private var center = ChatBackgroundCenter.shared
    @ObservedObject private var l10n = Localization.shared
    @State private var pickedItem: PhotosPickerItem?
    @State private var photoError = false
    @State private var loading = false

    private let columns = [GridItem(.adaptive(minimum: 64, maximum: 80), spacing: 10)]

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            LazyVGrid(columns: columns, alignment: .leading, spacing: 10) {
                ForEach(ChatBackground.builtIns) { background in
                    tile(background)
                }
                // Section 7.2 — the "Your photo" tile is always there: before
                // a photo is chosen it opens the photo picker, then it shows
                // the photo and selects it.
                if center.photo != nil {
                    tile(.photo)
                } else {
                    PhotosPicker(selection: $pickedItem, matching: .images, preferredItemEncoding: .current) {
                        RoundedRectangle(cornerRadius: LakkoRadius.control)
                            .fill(Color.lakkoSurfaceSunken)
                            .aspectRatio(1, contentMode: .fit)
                            .overlay {
                                LkIconView(.photo, size: 22)
                                    .foregroundStyle(Color.lakkoTextMuted)
                            }
                            .overlay(
                                RoundedRectangle(cornerRadius: LakkoRadius.control)
                                    .stroke(Color.lakkoBorder, lineWidth: 1))
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(l10n.t("settings.appearance.background.photo"))
                    .accessibilityIdentifier("background-photo-empty")
                }
            }
            HStack(spacing: 16) {
                PhotosPicker(selection: $pickedItem, matching: .images, preferredItemEncoding: .current) {
                    HStack(spacing: 6) {
                        if loading { ProgressView().controlSize(.small) }
                        Text(l10n.t("settings.appearance.background.choose_photo"))
                    }
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(Color.lakkoAccent)
                    .frame(minHeight: 44)
                }
                .accessibilityIdentifier("background-choose-photo")
                if center.photo != nil {
                    Button(l10n.t("settings.appearance.background.remove_photo")) {
                        photoError = false
                        center.removePhoto()
                    }
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(Color.lakkoDanger)
                    .frame(minHeight: 44)
                    .buttonStyle(.plain)
                }
            }
            if photoError {
                Text(l10n.t("settings.appearance.background.photo_error"))
                    .font(.footnote)
                    .foregroundStyle(Color.lakkoDanger)
            }
        }
        .padding(.vertical, 6)
        .onChange(of: pickedItem) { _, item in
            guard let item else { return }
            pickedItem = nil
            Task { await usePicked(item) }
        }
    }

    private func usePicked(_ item: PhotosPickerItem) async {
        photoError = false
        loading = true
        defer { loading = false }
        guard let data = try? await item.loadTransferable(type: Data.self),
              let image = UIImage(data: data)
        else {
            photoError = true
            return
        }
        do {
            try center.usePhoto(image)
        } catch {
            NSLog("[appearance] WARN chat background photo not kept")
            photoError = true
        }
    }

    private func tile(_ background: ChatBackground) -> some View {
        let selected = center.choice == background
        return Button { center.choose(background) } label: {
            ChatBackgroundFill(background: background, photo: background == .photo ? center.photo : nil)
                .aspectRatio(1, contentMode: .fit)
                .clipShape(RoundedRectangle(cornerRadius: LakkoRadius.control))
                .overlay(
                    RoundedRectangle(cornerRadius: LakkoRadius.control)
                        .stroke(selected ? Color.lakkoAccent : Color.lakkoBorder, lineWidth: selected ? 2 : 1))
                .overlay(alignment: .topTrailing) {
                    if selected {
                        LkIconView(.checkmarkCircleFill, size: 18, relativeTo: nil)
                            .foregroundStyle(Color.lakkoAccent)
                            .background(Circle().fill(Color.lakkoSurface))
                            .offset(x: 5, y: -5)
                    }
                }
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(l10n.t(background.labelKey))
        .accessibilityAddTraits(selected ? [.isSelected, .isButton] : [.isButton])
        .accessibilityIdentifier("background-\(background.rawValue)")
    }
}
