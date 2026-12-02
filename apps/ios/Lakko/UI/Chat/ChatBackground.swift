// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import CryptoKit
import SwiftUI
import UIKit

/// `docs/ux/settings.md` section 7.2 — the chat background, chosen per
/// device (like the theme) and drawn behind the messages of every
/// conversation.
enum ChatBackground: String, CaseIterable, Identifiable {
    case none
    case dots
    case waves
    case grid
    case dawn
    case dusk
    case sea
    case photo

    var id: String { rawValue }

    /// The built-ins, in the tile order.
    static let builtIns: [ChatBackground] = [.none, .dots, .waves, .grid, .dawn, .dusk, .sea]

    var labelKey: String {
        switch self {
        case .photo: return "settings.appearance.background.photo"
        default: return "settings.appearance.background.\(rawValue)"
        }
    }
}

/// The six built-in backgrounds, in ONE place. Aligned with the web client's
/// definitions (`apps/web/src/chat/chat-background.ts`, written to
/// `scratchpad/backgrounds-web.md` on 2026-12-02); every value is chosen, not
/// measured. Sizes in points (= CSS px).
enum ChatBackgroundSpec {
    struct RGBA {
        let r: Double, g: Double, b: Double, a: Double
        var color: Color { Color(.sRGB, red: r / 255, green: g / 255, blue: b / 255, opacity: a) }

        init(_ r: Double, _ g: Double, _ b: Double, _ a: Double = 1) {
            self.r = r
            self.g = g
            self.b = b
            self.a = a
        }

        init(hex: UInt32) {
            self.init(Double((hex >> 16) & 0xFF), Double((hex >> 8) & 0xFF), Double(hex & 0xFF))
        }
    }

    /// The plain chat colour under the patterns: light #f6f7fb, dark #0f1220.
    static func base(dark: Bool) -> RGBA { dark ? RGBA(hex: 0x0F1220) : RGBA(hex: 0xF6F7FB) }

    /// Dots: tile 18x18, one dot of radius 1.6 at (9, 9).
    static let dotsTile: CGFloat = 18
    static let dotRadius: CGFloat = 1.6
    static func dot(dark: Bool) -> RGBA { dark ? RGBA(165, 180, 252, 0.10) : RGBA(55, 48, 163, 0.10) }

    /// Waves: tile 48 wide x 24 high, path M0 12 Q12 4 24 12 T48 12, stroke
    /// 1.5, no fill.
    static let wavesTile = CGSize(width: 48, height: 24)
    static let waveStroke: CGFloat = 1.5
    static func wave(dark: Bool) -> RGBA { dark ? RGBA(165, 180, 252, 0.09) : RGBA(55, 48, 163, 0.08) }

    /// Grid: tile 24x24, one vertical line at x = 24 and one horizontal at
    /// y = 24, width 1.
    static let gridTile: CGFloat = 24
    static func gridLine(dark: Bool) -> RGBA { dark ? RGBA(165, 180, 252, 0.08) : RGBA(55, 48, 163, 0.07) }

    /// Gradients at the CSS angle 160 degrees (clockwise from up): the first
    /// stop at the top, a little to the left, the last at the bottom, a
    /// little to the right.
    static func stops(_ background: ChatBackground, dark: Bool) -> [(RGBA, Double)] {
        switch (background, dark) {
        case (.dawn, false): return [(RGBA(hex: 0xFDE8DC), 0), (RGBA(hex: 0xF4E9FB), 0.55), (RGBA(hex: 0xE3E9FF), 1)]
        case (.dawn, true): return [(RGBA(hex: 0x2E1D27), 0), (RGBA(hex: 0x251D38), 0.55), (RGBA(hex: 0x161B33), 1)]
        case (.dusk, false): return [(RGBA(hex: 0xECE6FF), 0), (RGBA(hex: 0xFFE0EC), 1)]
        case (.dusk, true): return [(RGBA(hex: 0x1F1836), 0), (RGBA(hex: 0x331A2C), 1)]
        case (.sea, false): return [(RGBA(hex: 0xE0F5F7), 0), (RGBA(hex: 0xE3ECFF), 1)]
        case (.sea, true): return [(RGBA(hex: 0x0D2830), 0), (RGBA(hex: 0x111D3A), 1)]
        default: return []
        }
    }

    /// The direction of the CSS 160 degree gradient as unit points.
    static var gradientPoints: (start: UnitPoint, end: UnitPoint) {
        let radians = 160.0 * .pi / 180
        let dx = sin(radians) / 2
        let dy = -cos(radians) / 2
        return (UnitPoint(x: 0.5 - dx, y: 0.5 - dy), UnitPoint(x: 0.5 + dx, y: 0.5 + dy))
    }

    /// The scrim over a photo, so text contrast stays: black 0.45 in dark
    /// mode, white 0.35 in light mode (the web client's values).
    static let photoDarkScrim: Double = 0.45
    static let photoLightScrim: Double = 0.35

    /// A chosen photo is scaled so its long side is at most this.
    static let photoLongSide: CGFloat = 2048
    static let photoJpegQuality: CGFloat = 0.85
}

/// The chosen background and the photo, per account on this device. The
/// photo is sealed under a Keychain-held key (like the message log) and kept
/// behind the account store gate; it never leaves the device. Wiped by
/// Forget device and Delete account (``AccountLocalDataWipe``).
@MainActor
final class ChatBackgroundCenter: ObservableObject {
    static let shared = ChatBackgroundCenter()

    @Published private(set) var choice: ChatBackground = .none
    @Published private(set) var photo: UIImage?

    private var accountIdB64: String?
    private let defaults: UserDefaults

    static let choicePrefix = "lakko.chatBackground."
    static let wrapKeyService = "me.lakko.chat-background-wrap.v1"
    private static let wrapKeyAccount = "wrap-key"
    static let directoryName = "lakko-chat-background"

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
    }

    /// The signed-in account (its choice and photo are loaded).
    func bind(accountIdB64: String?) {
        guard accountIdB64 != self.accountIdB64 else { return }
        self.accountIdB64 = accountIdB64
        guard let accountIdB64 else {
            choice = .none
            photo = nil
            return
        }
        let raw = defaults.string(forKey: Self.choicePrefix + accountIdB64) ?? ""
        photo = Self.readPhoto(accountIdB64: accountIdB64)
        let stored = ChatBackground(rawValue: raw) ?? .none
        choice = stored == .photo && photo == nil ? .none : stored
    }

    func choose(_ background: ChatBackground) {
        guard let accountIdB64 else { return }
        if background == .photo, photo == nil { return }
        choice = background
        defaults.set(background.rawValue, forKey: Self.choicePrefix + accountIdB64)
    }

    /// Store a picked photo (already decoded) and select it. Throws when the
    /// photo cannot be prepared or kept.
    func usePhoto(_ image: UIImage) throws {
        guard let accountIdB64 else { throw CocoaError(.fileWriteUnknown) }
        guard let scaled = Self.downscale(image),
              let jpeg = scaled.jpegData(compressionQuality: ChatBackgroundSpec.photoJpegQuality)
        else { throw CocoaError(.fileWriteUnknown) }
        try Self.writePhoto(jpeg, accountIdB64: accountIdB64)
        photo = scaled
        choose(.photo)
    }

    /// "Remove photo": back to None.
    func removePhoto() {
        guard let accountIdB64 else { return }
        Self.deletePhoto(accountIdB64: accountIdB64)
        photo = nil
        choose(.none)
    }

    /// Forget device / Delete account.
    static func wipe(accountIdB64: String, defaults: UserDefaults = .standard) {
        defaults.removeObject(forKey: choicePrefix + accountIdB64)
        deletePhoto(accountIdB64: accountIdB64)
        if shared.accountIdB64 == accountIdB64 {
            shared.choice = .none
            shared.photo = nil
        }
    }

    // MARK: - The photo file

    static func downscale(_ image: UIImage) -> UIImage? {
        let size = image.size
        let long = max(size.width, size.height)
        guard long > 0 else { return nil }
        let factor = min(1, ChatBackgroundSpec.photoLongSide / long)
        let target = CGSize(width: (size.width * factor).rounded(), height: (size.height * factor).rounded())
        let format = UIGraphicsImageRendererFormat.default()
        format.scale = 1
        return UIGraphicsImageRenderer(size: target, format: format).image { _ in
            image.draw(in: CGRect(origin: .zero, size: target))
        }
    }

    private static func fileURL(accountIdB64: String) -> URL? {
        guard let base = try? FileManager.default.url(
            for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
        else { return nil }
        let safe = accountIdB64.replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "+", with: "-")
        return base.appendingPathComponent(directoryName, isDirectory: true)
            .appendingPathComponent("\(safe).bin")
    }

    private static func writePhoto(_ jpeg: Data, accountIdB64: String) throws {
        let gate = try AccountStoreGate.enterOrEnd(accountIdB64)
        defer { gate.leave() }
        guard let url = fileURL(accountIdB64: accountIdB64) else { throw CocoaError(.fileWriteUnknown) }
        let key = SymmetricKey(data: KeychainWrapKey.loadOrCreate(service: wrapKeyService, account: wrapKeyAccount))
        guard let sealed = try AES.GCM.seal(jpeg, using: key).combined else { throw CocoaError(.fileWriteUnknown) }
        let dir = url.deletingLastPathComponent()
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        SharedStorage.excludeFromBackup(dir)
        try sealed.write(to: url, options: [.atomic, .completeFileProtection])
        SharedStorage.excludeFromBackup(url)
    }

    private static func readPhoto(accountIdB64: String) -> UIImage? {
        guard let url = fileURL(accountIdB64: accountIdB64),
              let sealed = try? Data(contentsOf: url),
              let keyBytes = KeychainWrapKey.read(service: wrapKeyService, account: wrapKeyAccount),
              let box = try? AES.GCM.SealedBox(combined: sealed),
              let jpeg = try? AES.GCM.open(box, using: SymmetricKey(data: keyBytes))
        else { return nil }
        return UIImage(data: jpeg)
    }

    private static func deletePhoto(accountIdB64: String) {
        if let url = fileURL(accountIdB64: accountIdB64) {
            try? FileManager.default.removeItem(at: url)
        }
    }
}

/// The background itself, for `background`, in the environment's colour
/// scheme. `photo` is the person's photo when that is the choice.
struct ChatBackgroundFill: View {
    let background: ChatBackground
    var photo: UIImage? = nil
    @Environment(\.colorScheme) private var scheme

    var body: some View {
        let dark = scheme == .dark
        switch background {
        case .none:
            Color.lakkoBackground
        case .dots, .waves, .grid:
            Canvas { context, size in
                context.fill(Path(CGRect(origin: .zero, size: size)), with: .color(ChatBackgroundSpec.base(dark: dark).color))
                Self.drawPattern(background, dark: dark, in: &context, size: size)
            }
        case .dawn, .dusk, .sea:
            let points = ChatBackgroundSpec.gradientPoints
            LinearGradient(
                stops: ChatBackgroundSpec.stops(background, dark: dark).map { Gradient.Stop(color: $0.0.color, location: $0.1) },
                startPoint: points.start, endPoint: points.end)
        case .photo:
            if let photo {
                Color.clear
                    .overlay {
                        Image(uiImage: photo)
                            .resizable()
                            .scaledToFill()
                    }
                    .clipped()
                    .overlay(dark
                        ? Color.black.opacity(ChatBackgroundSpec.photoDarkScrim)
                        : Color.white.opacity(ChatBackgroundSpec.photoLightScrim))
            } else {
                Color.lakkoBackground
            }
        }
    }

    private static func drawPattern(_ background: ChatBackground, dark: Bool, in context: inout GraphicsContext, size: CGSize) {
        switch background {
        case .dots:
            let tile = ChatBackgroundSpec.dotsTile
            let r = ChatBackgroundSpec.dotRadius
            var path = Path()
            var y: CGFloat = 0
            while y < size.height {
                var x: CGFloat = 0
                while x < size.width {
                    path.addEllipse(in: CGRect(x: x + tile / 2 - r, y: y + tile / 2 - r, width: 2 * r, height: 2 * r))
                    x += tile
                }
                y += tile
            }
            context.fill(path, with: .color(ChatBackgroundSpec.dot(dark: dark).color))
        case .waves:
            let tile = ChatBackgroundSpec.wavesTile
            var path = Path()
            var y: CGFloat = 0
            while y < size.height {
                var x: CGFloat = 0
                while x < size.width {
                    let mid = y + tile.height / 2
                    path.move(to: CGPoint(x: x, y: mid))
                    path.addQuadCurve(to: CGPoint(x: x + tile.width / 2, y: mid), control: CGPoint(x: x + 12, y: y + 4))
                    path.addQuadCurve(to: CGPoint(x: x + tile.width, y: mid), control: CGPoint(x: x + 36, y: y + 20))
                    x += tile.width
                }
                y += tile.height
            }
            context.stroke(path, with: .color(ChatBackgroundSpec.wave(dark: dark).color), lineWidth: ChatBackgroundSpec.waveStroke)
        case .grid:
            let tile = ChatBackgroundSpec.gridTile
            var path = Path()
            var x = tile
            while x <= size.width {
                path.move(to: CGPoint(x: x - 0.5, y: 0))
                path.addLine(to: CGPoint(x: x - 0.5, y: size.height))
                x += tile
            }
            var y = tile
            while y <= size.height {
                path.move(to: CGPoint(x: 0, y: y - 0.5))
                path.addLine(to: CGPoint(x: size.width, y: y - 0.5))
                y += tile
            }
            context.stroke(path, with: .color(ChatBackgroundSpec.gridLine(dark: dark).color), lineWidth: 1)
        default:
            break
        }
    }
}

/// The background behind the message area of a conversation: the device's
/// current choice.
struct ChatBackgroundLayer: View {
    @ObservedObject private var center = ChatBackgroundCenter.shared

    var body: some View {
        ChatBackgroundFill(background: center.choice, photo: center.photo)
    }
}
