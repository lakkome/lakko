// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import LakkoCore
import SwiftUI
import UIKit

/// The two layout facts of `docs/ux/navigation.md` section 9, each decided in
/// one place on iOS.
///
/// * **Wide or narrow** (9.1) is a property of the WINDOW: both size classes
///   `regular`. An iPad full screen in either orientation and the iPhone
///   Duo's inner screen are wide; a phone (held either way), a folded Duo and
///   a narrow Split View pane are narrow. Read by the navigation shell and by
///   the call backgrounds (9.6, ``BackgroundPictures``); nothing else asks.
/// * **A phone screen or not** (9.5) is a property of the SCREEN the window
///   is on: its shorter side under 600 points. Read by the orientation lock
///   (``CallOrientation``). Never the device idiom, which calls the Duo an
///   iPhone on both of its screens, and never `UIScreen.main`.
enum WindowLayout {
    /// A screen whose shorter side is below this is a phone screen (9.5).
    /// Chosen, not measured.
    static let phoneScreenShortSideMax: CGFloat = 600

    /// Section 9.1: the window is wide when both size classes are `regular`.
    /// An unknown class reads as narrow (today's layout).
    static func isWide(
        horizontal: UserInterfaceSizeClass?, vertical: UserInterfaceSizeClass?
    ) -> Bool {
        horizontal == .regular && vertical == .regular
    }

    /// The same rule over UIKit's size classes (the app delegate and the
    /// scene have no SwiftUI environment).
    static func isWide(_ traits: UITraitCollection) -> Bool {
        traits.horizontalSizeClass == .regular && traits.verticalSizeClass == .regular
    }

    /// Section 9.5: a screen is a phone screen when its shorter side is
    /// under 600 points.
    static func isPhoneScreen(shorterSide: CGFloat) -> Bool {
        shorterSide < phoneScreenShortSideMax
    }

    /// The phone-screen rule for the screen `scene` is on. A window with no
    /// scene yet reads as a phone screen: the portrait lock is today's
    /// behaviour and the safe answer for a screen not known.
    static func isPhoneScreen(_ scene: UIWindowScene?) -> Bool {
        guard let bounds = scene?.screen.bounds, bounds.width > 0, bounds.height > 0 else {
            return true
        }
        return isPhoneScreen(shorterSide: min(bounds.width, bounds.height))
    }

    /// Section 9.2: the list column's width in a wide window `windowWidth`
    /// points wide, from the core's one rule (`split_list_width`), so iOS
    /// and Android cannot round differently. The window width is taken in
    /// whole points, rounded down.
    static func listWidth(windowWidth: CGFloat, max: UInt32) -> CGFloat {
        let whole = windowWidth.isFinite && windowWidth > 0
            ? UInt32(min(windowWidth.rounded(.down), CGFloat(UInt32.max)))
            : 0
        return CGFloat(splitListWidth(windowWidth: whole, max: max))
    }

    /// The rail's width (section 9.2, the core's number).
    static var railWidth: CGFloat { CGFloat(splitRailWidth()) }
}

// MARK: - The one value, in the environment

private struct LakkoWideWindowKey: EnvironmentKey {
    static let defaultValue = false
}

extension EnvironmentValues {
    /// Whether the window is wide (`docs/ux/navigation.md` section 9.1),
    /// computed once at the window's root by ``LakkoWindowLayoutReader`` and
    /// inherited by everything below it, sheets and covers included. A sheet
    /// on an iPad reports compact size classes of its own; it reads this
    /// value instead, which is the window's.
    var lakkoWideWindow: Bool {
        get { self[LakkoWideWindowKey.self] }
        set { self[LakkoWideWindowKey.self] = newValue }
    }
}

/// Reads the window's size classes at the root of the window and publishes
/// the one wide value: into the environment for the views, and into
/// ``BackgroundPictures`` for the camera stage, which is not a view.
struct LakkoWindowLayoutReader: ViewModifier {
    @Environment(\.horizontalSizeClass) private var horizontal
    @Environment(\.verticalSizeClass) private var vertical

    func body(content: Content) -> some View {
        let wide = WindowLayout.isWide(horizontal: horizontal, vertical: vertical)
        content
            .environment(\.lakkoWideWindow, wide)
            .onAppear { CameraBackground.shared.windowWidthChanged(wide: wide) }
            .onChange(of: wide) { _, now in
                CameraBackground.shared.windowWidthChanged(wide: now)
                // A fold or an unfold changes the screen too (section 9.5).
                CallOrientation.screenMayHaveChanged()
            }
    }
}

extension View {
    /// The window's one wide reader (section 9.1). Applied once, at the root
    /// of the window.
    func lakkoWindowLayout() -> some View {
        modifier(LakkoWindowLayoutReader())
    }
}

// MARK: - Which conversation the list draws selected

private struct LakkoSelectedConversationKey: EnvironmentKey {
    static let defaultValue: String? = nil
}

extension EnvironmentValues {
    /// Section 9.2: in a wide window the conversation open in the content
    /// column; its row in the list column is drawn selected and scrolled into
    /// view. `nil` in a narrow window, where the list is covered.
    var lakkoSelectedConversationId: String? {
        get { self[LakkoSelectedConversationKey.self] }
        set { self[LakkoSelectedConversationKey.self] = newValue }
    }
}

private struct LakkoContentRootKey: EnvironmentKey {
    static let defaultValue = false
}

extension EnvironmentValues {
    /// Section 9.2: this screen is the bottom of a content column, beside a
    /// visible list, so it carries no back icon (nothing is covered).
    var lakkoIsContentRoot: Bool {
        get { self[LakkoContentRootKey.self] }
        set { self[LakkoContentRootKey.self] = newValue }
    }
}

private struct LakkoSelectedSettingsRouteKey: EnvironmentKey {
    static let defaultValue: TabRoute? = nil
}

extension EnvironmentValues {
    /// Section 9.2: in a wide window the section the content column shows;
    /// its row in the Settings list is drawn selected. `nil` while Profile
    /// is only the filler, and in a narrow window.
    var lakkoSelectedSettingsRoute: TabRoute? {
        get { self[LakkoSelectedSettingsRouteKey.self] }
        set { self[LakkoSelectedSettingsRouteKey.self] = newValue }
    }
}
