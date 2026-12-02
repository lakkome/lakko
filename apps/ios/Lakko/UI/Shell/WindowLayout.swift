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

// MARK: - The window's corners

/// Keeps a view's content clear of the corners of the window it is in. On an
/// iPad window that does not fill its screen (iPadOS 26 and later) the
/// window controls sit at the top leading corner and the corners are
/// rounded, with the resize grabber along the bottom trailing one; neither
/// is part of the safe area, so a view that only respects the safe area
/// draws under them (seen on the iPad simulator: the rail's logo under the
/// window controls, the composer's microphone button under the corner and
/// the grabber).
///
/// The measure is UIKit's corner-adapted safe area of the view's own frame
/// (`UIView.directionalEdgeInsets(for: .safeArea(cornerAdaptation:))`, iOS
/// 26), less the plain safe area SwiftUI already applies, added as padding
/// along `edges` only, so a view that overlaps no corner is left as it was.
/// It covers the window controls and the rounded corners alike. SwiftUI's
/// own `containerCornerInsets` was measured first and reports the window
/// controls only (the bottom corners read zero), so it is not used.
///
/// A window that fills its screen (an iPhone, the iPhone Duo, an iPad app
/// full screen or a window filled to the screen) gets no padding: its
/// layout stays as it was. The system still reports a window-control
/// region there (measured: 21 pt above the rail in Full-Screen Apps mode,
/// with nothing drawn in it), which is deliberately not followed.
///
/// Before iOS 26 nothing changes.
private struct LakkoWindowCornerClearance: ViewModifier {
    let edges: Edge.Set
    /// The corner-adapted part of the safe area, along `edges` only.
    @State private var cornerPadding = EdgeInsets()

    func body(content: Content) -> some View {
        if #available(iOS 26.0, *) {
            content
                .padding(cornerPadding)
                .background(
                    WindowCornerRegionReader(edges: edges) { cornerPadding = $0 }
                        .accessibilityHidden(true))
        } else {
            content
        }
    }
}

/// Reports UIKit's corner-adapted safe area of the frame it is laid out in,
/// less the plain safe area, along `edges` (``LakkoWindowCornerClearance``).
@available(iOS 26.0, *)
private struct WindowCornerRegionReader: UIViewRepresentable {
    let edges: Edge.Set
    let onChange: (EdgeInsets) -> Void

    func makeUIView(context: Context) -> WindowCornerRegionView {
        let view = WindowCornerRegionView()
        view.isUserInteractionEnabled = false
        return view
    }

    func updateUIView(_ view: WindowCornerRegionView, context: Context) {
        view.edges = edges
        view.onChange = onChange
        view.setNeedsLayout()
    }
}

@available(iOS 26.0, *)
final class WindowCornerRegionView: UIView {
    var edges: Edge.Set = []
    var onChange: ((EdgeInsets) -> Void)?
    private var reported: EdgeInsets?
    /// The window's size changes without this view's own size changing (a
    /// window widened to fill the screen leaves the rail's height as it
    /// was), so the scene's geometry is watched too.
    private var geometryObservation: NSKeyValueObservation?

    override func layoutSubviews() {
        super.layoutSubviews()
        report()
    }

    override func safeAreaInsetsDidChange() {
        super.safeAreaInsetsDidChange()
        setNeedsLayout()
    }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        geometryObservation = window?.windowScene?.observe(\.effectiveGeometry, options: [.new]) {
            [weak self] _, _ in
            Task { @MainActor in self?.setNeedsLayout() }
        }
        setNeedsLayout()
    }

    /// Read in layout, where the frame is the current one; handed to SwiftUI
    /// on the next turn of the main queue (state may not change mid-update),
    /// and only when it changed.
    private func report() {
        guard let window else { return }
        let padding: EdgeInsets
        if Self.fillsScreen(window: window.bounds.size, screen: window.windowScene?.screen.bounds.size) {
            padding = EdgeInsets()
        } else {
            padding = Self.cornerPadding(
                plain: directionalEdgeInsets(for: .safeArea()),
                horizontal: directionalEdgeInsets(for: .safeArea(cornerAdaptation: .horizontal)),
                vertical: directionalEdgeInsets(for: .safeArea(cornerAdaptation: .vertical)),
                edges: edges)
        }
        guard padding != reported else { return }
        reported = padding
        let onChange = onChange
        DispatchQueue.main.async { onChange?(padding) }
    }

    /// Whether a window of `window` size fills a screen of `screen` size
    /// (within half a point). An unknown screen reads as filled: no padding,
    /// the layout as it was.
    static func fillsScreen(window: CGSize, screen: CGSize?) -> Bool {
        guard let screen else { return true }
        return abs(window.width - screen.width) < 0.5 && abs(window.height - screen.height) < 0.5
    }

    /// The corner-adapted insets less the plain ones, on `edges` only: the
    /// horizontal adaptation answers for leading and trailing, the vertical
    /// one for top and bottom. Never negative.
    static func cornerPadding(
        plain: NSDirectionalEdgeInsets,
        horizontal: NSDirectionalEdgeInsets,
        vertical: NSDirectionalEdgeInsets,
        edges: Edge.Set
    ) -> EdgeInsets {
        EdgeInsets(
            top: edges.contains(.top) ? max(0, vertical.top - plain.top) : 0,
            leading: edges.contains(.leading) ? max(0, horizontal.leading - plain.leading) : 0,
            bottom: edges.contains(.bottom) ? max(0, vertical.bottom - plain.bottom) : 0,
            trailing: edges.contains(.trailing) ? max(0, horizontal.trailing - plain.trailing) : 0)
    }
}

extension View {
    /// Keeps this view's content off the window's corners along `edges`
    /// (``LakkoWindowCornerClearance``): `.top` for chrome at the top of the
    /// window (moved down below the window controls), `.horizontal` for a bar
    /// along the bottom (its controls moved in from the rounded corners).
    /// Apply it to the content, not to the bar's background, so the
    /// background still reaches the window's edges.
    func lakkoClearOfWindowCorners(_ edges: Edge.Set) -> some View {
        modifier(LakkoWindowCornerClearance(edges: edges))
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
