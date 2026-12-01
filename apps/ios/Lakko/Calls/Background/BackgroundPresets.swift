// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import CoreGraphics
import Foundation
import ImageIO
import LakkoCore
import UIKit

/// The twelve picture presets (UX `docs/ux/call-backgrounds.md` section 5,
/// ADR-0089 amendment of 2026-12-01).
///
/// The pictures ship in the app's bundle under `call-backgrounds/`: the
/// repository's `assets/call-backgrounds/` folder, added to the target as a
/// folder reference by `apps/ios/project.yml`, so the files are not copied
/// into git a second time. `<id>.jpg` is the picture drawn behind the
/// person (through the same cover rect and blend as an own photo);
/// `<id>-thumb.jpg` is the grid tile.
///
/// The ids and their order come from the core (`backgroundPresetIds()`);
/// nothing here writes them down.
///
/// Any thread: a camera capture resolves the stored choice off the main
/// actor.
enum BackgroundPresets {
    static let subdirectory = "call-backgrounds"

    private static let lock = NSLock()
    /// The last full picture decoded: one at a time is in use.
    private nonisolated(unsafe) static var lastFull: (id: String, image: CGImage)?
    private nonisolated(unsafe) static var thumbnails: [String: CGImage] = [:]

    /// The bundled file `<name>.jpg`, or `nil` when the bundle lacks it.
    static func url(_ name: String, bundle: Bundle = .main) -> URL? {
        bundle.url(forResource: name, withExtension: "jpg", subdirectory: subdirectory)
    }

    /// The full picture of preset `id`, or `nil` when it is not bundled or
    /// cannot be read (the choice then resolves to `blur`).
    static func image(id: String, bundle: Bundle = .main) -> CGImage? {
        lock.lock()
        if let last = lastFull, last.id == id {
            lock.unlock()
            return last.image
        }
        lock.unlock()
        guard let made = decode(url(id, bundle: bundle)) else { return nil }
        lock.lock()
        lastFull = (id, made)
        lock.unlock()
        return made
    }

    /// The grid tile of preset `id` (`<id>-thumb.jpg`), or `nil`.
    static func thumbnail(id: String, bundle: Bundle = .main) -> CGImage? {
        lock.lock()
        if let cached = thumbnails[id] {
            lock.unlock()
            return cached
        }
        lock.unlock()
        guard let made = decode(url("\(id)-thumb", bundle: bundle)) else { return nil }
        lock.lock()
        thumbnails[id] = made
        lock.unlock()
        return made
    }

    private static func decode(_ url: URL?) -> CGImage? {
        guard let url,
              let source = CGImageSourceCreateWithURL(url as CFURL, nil)
        else { return nil }
        return CGImageSourceCreateImageAtIndex(
            source, 0, [kCGImageSourceShouldCacheImmediately: true] as CFDictionary)
    }
}

/// Whether this device offers a picture behind the person at all: the one
/// phone / tablet switch (maintainer, 2026-12-01).
///
/// On a phone the `Background` section is the one row `None`, `Blur`,
/// `Strong blur`: no presets, no own photos, no `Add photo`, no `More`, and
/// a stored picture choice (a preset or an own photo) reads as `Blur`, so
/// it still hides the room. Elsewhere (iPad) the full grid of UX section
/// 2.1. Everything that depends on it reads ``allowed``.
enum BackgroundPictures {
    // TODO: Modernization - This product rule reads the device idiom once per process from
    // `UIDevice.current`. It has no local trait collection to read instead: SwiftUI exposes no
    // idiom in the environment, and the readers that are not views (`CameraBackground.addPhoto`,
    // `BackgroundResolution.effect`) reach no view. Moving it to a local trait means passing
    // `picturesAllowed` down from the call screen's view into the store and the camera stage.
    // On an iPhone Duo the idiom is `.phone` on both screens (simulator profile: iPhone product
    // family), so the inner screen offers no pictures. If the inner screen should get them,
    // the rule becomes a space rule (`@Environment(\.horizontalSizeClass) == .regular` in the
    // Settings sheet, passed down), which is a product decision for the maintainer.
    /// This device's answer; the idiom never changes during a run.
    static let allowed: Bool = allowed(idiom: UIDevice.current.userInterfaceIdiom)

    /// The rule: everything but a phone.
    static func allowed(idiom: UIUserInterfaceIdiom) -> Bool {
        idiom != .phone
    }

    /// The tiles a device shows, from the core's order
    /// (`backgroundPickerTiles`): without pictures, the three fixed tiles.
    static func tiles(
        selected: String, ownPhotoIds: [String], allowed: Bool = BackgroundPictures.allowed
    ) -> [BackgroundTile] {
        let all = backgroundPickerTiles(selected: selected, ownPhotoIds: ownPhotoIds)
        guard !allowed else { return all }
        return all.filter { [.none, .blur, .strongBlur].contains($0.kind) }
    }

    /// The grid's tiles for one open Settings sheet (maintainer,
    /// 2026-12-01): ordered by `openedWith`, the choice stored when the sheet
    /// opened, never by a selection made inside it, so a pick only moves the
    /// selection ring and the picked picture comes fourth the next time the
    /// sheet opens. The own photos still follow the store while it is open: a
    /// removed photo leaves its place and the rest close up, a newly added
    /// one appears where the core puts the newest photo, right after the
    /// presets (behind a picture selected when the sheet opened, which stays
    /// fourth).
    static func openSheetTiles(
        openedWith: String, ownPhotoIds: [String], allowed: Bool = BackgroundPictures.allowed
    ) -> [BackgroundTile] {
        tiles(selected: openedWith, ownPhotoIds: ownPhotoIds, allowed: allowed)
    }

    /// The choice as this device applies it: without pictures, a preset or
    /// an own photo reads as `Blur`.
    static func effective(
        _ choice: BackgroundChoice, allowed: Bool = BackgroundPictures.allowed
    ) -> BackgroundChoice {
        guard !allowed, choice.kind == .preset || choice.kind == .photo else { return choice }
        return BackgroundChoice(kind: .blur, id: "")
    }
}
