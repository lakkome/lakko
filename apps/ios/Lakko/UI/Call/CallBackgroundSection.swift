// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import LakkoCore
import PhotosUI
import SwiftUI
import UIKit
import WebRTC

/// The `Background` section of the call's settings sheet (UX
/// `docs/ux/call-backgrounds.md` section 2.1): a 16:9 preview of the camera as
/// the others receive it (not mirrored), a grid of tiles six to a row
/// (collapsed to one row until `More`), a hint.
///
/// A tap applies at once. With the camera off, the section runs the camera
/// for the preview only (section 2.2): a capture that feeds no sender, so
/// nothing is sent and the camera button stays off; it stops when the sheet
/// closes.
struct CallBackgroundSection: View {
    @ObservedObject var state: CallUiState
    @ObservedObject var background = CameraBackground.shared
    @ObservedObject var l10n = Localization.shared
    /// Turn the call's camera on, as the camera button does.
    let onCameraOn: () -> Void

    @State private var pickedItem: PhotosPickerItem?
    /// The grid shows one row until `More` (UX section 2.1); the sheet always
    /// opens collapsed.
    @State private var expanded = false
    /// The choice stored when the sheet opened: it fixes the grid's order
    /// while the sheet is open (``BackgroundPictures/openSheetTiles``).
    @State private var openedWith: String?
    @State private var previewCapture: LocalCameraCapture?

    private var cameraOn: Bool {
        state.participants.first(where: { $0.isLocal })?.camOn ?? false
    }

    private var choice: BackgroundChoice { background.choice }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(l10n.t("call.settings.background"))
                .font(.footnote.weight(.semibold))
                .foregroundColor(Color.lakkoTextMuted)
                .accessibilityAddTraits(.isHeader)
            preview
            grid
            if background.photoUnusable {
                Text(l10n.t("call.background.photo_unusable"))
                    .font(.footnote)
                    .foregroundColor(Color.lakkoDanger)
            }
            Text(l10n.t("call.settings.background_hint"))
                .font(.footnote)
                .foregroundColor(Color.lakkoTextMuted)
        }
        .onAppear {
            expanded = false
            background.refresh()
            if openedWith == nil { openedWith = background.stored }
            CameraBackground.applyStoredChoice()
            // The preview shows the processed picture with the camera off
            // too; the stage runs while it is open.
            background.stage?.setPreviewOpen(true)
            startPreviewCaptureIfNeeded()
        }
        .onDisappear {
            background.stage?.setPreviewOpen(false)
            stopPreviewCapture()
        }
        .onChange(of: pickedItem) { _, item in
            guard let item else { return }
            pickedItem = nil
            Task { await loadPicked(item) }
        }
    }

    // MARK: - Preview

    private var preview: some View {
        ZStack {
            Color.black
            BackgroundPreviewView()
                .accessibilityHidden(true)
            if !cameraOn, previewLine == nil {
                VStack {
                    Spacer(minLength: 0)
                    Text(l10n.t("call.background.preview_camera_off"))
                        .font(.caption)
                        .foregroundColor(.white)
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 6)
                        .frame(maxWidth: .infinity)
                        .background(Color.black.opacity(0.5))
                }
            }
            if let line = previewLine {
                VStack(spacing: 10) {
                    Text(line)
                        .font(.footnote)
                        .foregroundColor(.white)
                        .multilineTextAlignment(.center)
                    if background.phase == .failed {
                        Button(action: turnOnWithoutBackground) {
                            Text(l10n.t("call.background.failed_action"))
                                .font(.footnote.weight(.semibold))
                                .foregroundColor(Color.lakkoAccentForeground)
                                .padding(.horizontal, 14)
                                .frame(minHeight: CallScreenPresentation.minimumTouchTarget)
                                .background(Color.lakkoAccent)
                                .clipShape(Capsule())
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(12)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .background(Color.black.opacity(background.phase == .failed ? 0.7 : 0.45))
            }
        }
        .aspectRatio(16.0 / 9.0, contentMode: .fit)
        .clipShape(RoundedRectangle(cornerRadius: LakkoRadius.card, style: .continuous))
        .accessibilityElement(children: .combine)
        .accessibilityLabel(l10n.t("call.background.preview_label"))
    }

    /// The line that covers the preview, if any: the failure, or the
    /// background starting (no picture exists then). "Your camera is off" is
    /// a band under a working preview instead.
    private var previewLine: String? {
        if background.phase == .failed { return l10n.t("call.background.failed") }
        if background.phase == .starting { return l10n.t("call.background.preparing") }
        return nil
    }

    // MARK: - Grid

    /// Gap between tiles, across and down (UX section 2.1).
    static let gap: CGFloat = 8
    /// The largest a tile gets on a wide sheet (UX section 2.1).
    static let maxTileSide: CGFloat = 96

    /// The tiles per row, and so how many the collapsed grid shows: the core
    /// decides (`backgroundPickerRowLen`).
    private var rowLen: Int { max(1, Int(backgroundPickerRowLen())) }

    /// Every tile in order, from the one core rule: the picture selected when
    /// the sheet opened comes fourth (`backgroundPickerTiles`); a pick inside
    /// the open sheet moves only the selection ring. In a narrow window only
    /// `None`, `Blur` and `Strong blur` (``BackgroundPictures``), so no `More`
    /// either; the grid is laid out again when the window changes width.
    private var tiles: [BackgroundTile] {
        BackgroundPictures.openSheetTiles(
            openedWith: openedWith ?? background.stored,
            ownPhotoIds: background.photos.map(\.id),
            allowed: background.picturesAllowed)
    }

    private var grid: some View {
        let all = tiles
        let shown = expanded ? all : Array(all.prefix(rowLen))
        let columns = Array(
            repeating: GridItem(
                .flexible(minimum: 0, maximum: Self.maxTileSide),
                spacing: Self.gap, alignment: .top),
            count: rowLen)
        let widest = Self.maxTileSide * CGFloat(rowLen) + Self.gap * CGFloat(rowLen - 1)
        return VStack(alignment: .leading, spacing: 0) {
            LazyVGrid(columns: columns, alignment: .leading, spacing: Self.gap) {
                ForEach(shown, id: \.self) { tile in
                    tileView(tile)
                }
            }
            .frame(maxWidth: widest, alignment: .leading)
            .frame(maxWidth: .infinity, alignment: .leading)
            if all.count > rowLen {
                // `More` / `Less` directly under the grid at its trailing edge
                // (left in a right-to-left language), its text no further
                // below the last row than one row sits below the other; the
                // touch target extends downward, so it never covers a tile.
                // The chevron is decorative (UX section 2.1).
                Button {
                    expanded.toggle()
                } label: {
                    HStack(spacing: 4) {
                        Text(l10n.t(expanded ? "call.background.less" : "call.background.more"))
                            .font(.footnote.weight(.semibold))
                        LkIconView(expanded ? .chevronUp : .chevronDown, size: 14, relativeTo: .footnote)
                    }
                    .foregroundColor(Color.lakkoAccent)
                    .padding(.top, 2)
                    .padding(.horizontal, 4)
                    .frame(minHeight: CallScreenPresentation.minimumTouchTarget, alignment: .top)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(l10n.t(expanded ? "call.background.less" : "call.background.more"))
                .accessibilityValue(l10n.t(expanded ? "common.expanded" : "common.collapsed"))
                .frame(maxWidth: widest, alignment: .trailing)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
    }

    @ViewBuilder
    private func tileView(_ tile: BackgroundTile) -> some View {
        switch tile.kind {
        case .none:
            square(
                label: l10n.t("call.background.none"), caption: true,
                selected: choice.kind == .none, select: { background.select("none") }
            ) { NoneSwatch() }
        case .blur:
            square(
                label: l10n.t("call.background.blur"), caption: true,
                selected: choice.kind == .blur, select: { background.select("blur") }
            ) { BlurSwatch(radius: 3) }
        case .strongBlur:
            square(
                label: l10n.t("call.background.strong_blur"), caption: true,
                selected: choice.kind == .strongBlur,
                select: { background.select("strong-blur") }
            ) { BlurSwatch(radius: 8) }
        case .preset:
            square(
                label: l10n.t(
                    "call.background.builtin_label",
                    texts: ["name": l10n.t("call.background.name.\(tile.id)")]),
                caption: false,
                selected: choice.kind == .preset && choice.id == tile.id,
                select: { background.select(BackgroundResolution.stored(presetId: tile.id)) }
            ) { PresetThumbnail(id: tile.id) }
        case .photo:
            square(
                label: l10n.t("call.background.your_photo"), caption: false,
                selected: choice.kind == .photo && choice.id == tile.id,
                select: { background.select(BackgroundResolution.stored(photoId: tile.id)) }
            ) { PhotoThumbnail(id: tile.id) }
            .lakkoLongPressMenu {
                [.action(l10n.t("call.background.remove"), icon: .trash,
                         destructive: true) { background.removePhoto(id: tile.id) }]
            }
            .accessibilityAction(named: l10n.t("call.background.remove")) {
                background.removePhoto(id: tile.id)
            }
        case .addPhoto:
            PhotosPicker(selection: $pickedItem, matching: .images,
                         preferredItemEncoding: .current) {
                squareBox {
                    ZStack {
                        Color.lakkoSurfaceSunken
                        LkIconView(.plus, size: 22, relativeTo: .title3)
                            .foregroundColor(Color.lakkoAccent)
                    }
                }
                .overlay(
                    RoundedRectangle(cornerRadius: LakkoRadius.control, style: .continuous)
                        .strokeBorder(Color.lakkoBorder, lineWidth: 1))
            }
            .buttonStyle(.plain)
            .accessibilityLabel(l10n.t("call.background.add_photo"))
        }
    }

    /// A square of the column's width, the content cropped to it.
    private func squareBox<Content: View>(@ViewBuilder content: () -> Content) -> some View {
        Color.clear
            .aspectRatio(1, contentMode: .fit)
            .overlay(content())
            .clipShape(RoundedRectangle(cornerRadius: LakkoRadius.control, style: .continuous))
    }

    private func square<Content: View>(
        label: String, caption: Bool, selected: Bool, select: @escaping () -> Void,
        @ViewBuilder content: () -> Content
    ) -> some View {
        Button(action: select) {
            VStack(spacing: 4) {
                squareBox(content: content)
                    .overlay(
                        RoundedRectangle(cornerRadius: LakkoRadius.control, style: .continuous)
                            .strokeBorder(selected ? Color.lakkoAccent : Color.lakkoBorder,
                                          lineWidth: selected ? 3 : 1))
                if caption {
                    Text(label)
                        .font(.caption2)
                        .foregroundColor(Color.lakkoText)
                        .lineLimit(1)
                        .minimumScaleFactor(0.7)
                        .frame(maxWidth: .infinity)
                }
            }
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(label)
        .accessibilityAddTraits(selected ? [.isButton, .isSelected] : [.isButton])
    }

    // MARK: - Actions

    private func turnOnWithoutBackground() {
        background.select("none")
        Task { @MainActor in
            await stopPreviewCaptureNow()
            onCameraOn()
        }
    }

    private func loadPicked(_ item: PhotosPickerItem) async {
        guard let data = try? await item.loadTransferable(type: Data.self) else {
            background.photoUnusable = true
            return
        }
        background.addPhoto(data: data)
    }

    // MARK: - Preview-only camera

    /// With the call's camera off and no capture running, run one for the
    /// preview: a capture whose only source is attached to no track, so no
    /// frame reaches a sender.
    private func startPreviewCaptureIfNeeded() {
        guard background.isAvailable, !cameraOn, LocalCameraCapture.active == nil,
              previewCapture == nil, LocalCameraCapture.hasUsableCamera()
        else { return }
        Task { @MainActor in
            guard await CameraPermission.ensureGranted() else { return }
            guard previewCapture == nil, LocalCameraCapture.active == nil else { return }
            guard let capture = LocalCameraCapture(source: WebRTCPeerConnection.newVideoSource())
            else { return }
            previewCapture = capture
            do {
                try await capture.start()
            } catch {
                NSLog("CallBackgroundSection: preview camera did not start")
                if previewCapture === capture { previewCapture = nil }
            }
        }
    }

    private func stopPreviewCapture() {
        guard let capture = previewCapture else { return }
        previewCapture = nil
        Task { await capture.stop() }
    }

    private func stopPreviewCaptureNow() async {
        guard let capture = previewCapture else { return }
        previewCapture = nil
        await capture.stop()
    }
}

// MARK: - The preview surface

/// The stage's output drawn as it is sent: not mirrored, fitted into the box.
private struct BackgroundPreviewView: UIViewRepresentable {
    func makeUIView(context: Context) -> RTCMTLVideoView {
        let view = RTCMTLVideoView(frame: .zero)
        view.isUserInteractionEnabled = false
        view.videoContentMode = .scaleAspectFit
        CameraBackgroundPreview.add(view)
        return view
    }

    func updateUIView(_ view: RTCMTLVideoView, context: Context) {}

    static func dismantleUIView(_ view: RTCMTLVideoView, coordinator: ()) {
        CameraBackgroundPreview.remove(view)
    }
}

// MARK: - Thumbnails

/// `None`: a crossed circle.
private struct NoneSwatch: View {
    var body: some View {
        ZStack {
            Color.lakkoSurfaceSunken
            LkIconView(.circleSlash, size: 28, relativeTo: nil)
                .foregroundColor(Color.lakkoTextMuted)
        }
    }
}

/// `Blur` and `Strong blur`: a few soft shapes, blurred by `radius`.
private struct BlurSwatch: View {
    let radius: CGFloat

    var body: some View {
        ZStack {
            Color.lakkoAccentSoft
            Circle().fill(Color.lakkoAccent).frame(width: 26).offset(x: -12, y: -10)
            Circle().fill(Color.lakkoSuccess.opacity(0.8)).frame(width: 22).offset(x: 14, y: 6)
            Rectangle().fill(Color.lakkoWarning.opacity(0.7)).frame(width: 34, height: 10)
                .offset(x: 0, y: 20)
        }
        .blur(radius: radius)
        .clipped()
    }
}

/// A picture preset: its bundled thumbnail, cropped from the centre to the
/// square (UX section 5).
private struct PresetThumbnail: View {
    let id: String
    @State private var image: CGImage?

    var body: some View {
        ZStack {
            Color.lakkoSurfaceSunken
            if let image {
                Image(decorative: image, scale: 1).resizable().scaledToFill()
            }
        }
        .task(id: id) {
            image = BackgroundPresets.thumbnail(id: id)
        }
    }
}

/// One of the person's own photos.
private struct PhotoThumbnail: View {
    let id: String
    @State private var image: CGImage?

    var body: some View {
        ZStack {
            Color.lakkoSurfaceSunken
            if let image {
                Image(decorative: image, scale: 1).resizable().scaledToFill()
            }
        }
        .task(id: id) {
            image = CameraBackground.shared.photoThumbnail(id: id)
        }
    }
}

// MARK: - The self view while the background starts

/// Over this device's own picture while a background starts (UX section 3):
/// the person's avatar with a small spinner, since no frame is sent yet.
struct BackgroundStartingCover: View {
    let name: String
    let identity: String
    let avatarSize: CGFloat
    @ObservedObject var background = CameraBackground.shared
    @ObservedObject var l10n = Localization.shared

    var body: some View {
        if background.phase == .starting {
            ZStack {
                Color.lakkoSurfaceSunken
                InitialsAvatar(
                    name: name, identity: identity, size: avatarSize,
                    placeholderIcon: .personFill, photo: .own)
                VStack {
                    Spacer(minLength: 0)
                    ProgressView()
                        .progressViewStyle(.circular)
                        .tint(Color.lakkoText)
                        .padding(.bottom, 8)
                }
            }
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(l10n.t("call.background.preparing"))
        }
    }
}
