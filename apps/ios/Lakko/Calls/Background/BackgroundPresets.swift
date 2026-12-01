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

/// Whether a picture behind the person is offered at all (maintainer,
/// 2026-12-01; `docs/ux/call-backgrounds.md` section 2.4).
///
/// The rule is the window's, not the device's: the wide rule of
/// `docs/ux/navigation.md` section 9.1 (``WindowLayout``), read in the one
/// place that computes it (``LakkoWindowLayoutReader``) and handed here by
/// ``CameraBackground/windowWidthChanged(wide:)``. An iPad and the iPhone
/// Duo's inner screen offer pictures; a phone, a folded Duo and a narrow
/// Split View pane offer the one row `None`, `Blur`, `Strong blur`: no
/// presets, no own photos, no `Add photo`, no `More`, and a stored picture
/// choice (a preset or an own photo) reads as `Blur`, so it still hides the
/// room. The stored value itself is never rewritten.
///
/// Held behind a lock: the camera stage reads it off the main actor when a
/// capture starts (``CameraBackground/applyStoredChoice()``).
enum BackgroundPictures {
    private static let lock = NSLock()
    /// Narrow until the window reader has run: the blur-only answer is the
    /// one that never shows a picture the window would not offer.
    private static var windowWide = false

    /// The window's answer now.
    static var allowed: Bool {
        lock.lock()
        defer { lock.unlock() }
        return allowed(wide: windowWide)
    }

    /// Record the window's wide value; `true` when it changed.
    @discardableResult
    static func setWindowWide(_ wide: Bool) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard windowWide != wide else { return false }
        windowWide = wide
        return true
    }

    /// The rule: pictures in a wide window only.
    static func allowed(wide: Bool) -> Bool {
        wide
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
