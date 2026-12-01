// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import CoreGraphics
import LakkoCore

/// One navigation state, two drawings (`docs/ux/navigation.md` sections 9.3
/// and 9.4).
///
/// The state is the selected destination and one path per destination. A
/// narrow window draws a path pushed over the destination's list; a wide
/// window draws the list in its own column and the path in the content
/// column, its first item at the bottom with no back icon. A change of
/// width redraws the same state: nothing here writes a path because the
/// width changed, so nothing is opened, closed or reloaded by it.
///
/// Pure, so the rules are tested without a window.
enum ShellNavigation {

    /// What the bottom of a destination's stack shows.
    enum StackRoot: Equatable {
        /// The destination's own list or screen (narrow; Feed and Calls in
        /// both layouts).
        case destination
        /// Chats, wide, nothing open: the `chats.empty.select` hint.
        case chatsHint
        /// Contacts, wide, nothing open: the empty page surface.
        case blank
        /// Settings, wide, nothing chosen: Profile, with no section row drawn
        /// selected.
        case profile
    }

    /// Section 9.2: the destinations that draw a list column when wide, and
    /// that column's maximum width. Feed and Calls have none.
    static func listMaxWidth(_ tab: SessionTab) -> UInt32? {
        switch tab {
        case .chats, .contacts: return splitListMaxWidth()
        case .settings: return splitSettingsMaxWidth()
        case .feed, .calls: return nil
        }
    }

    static func hasListColumn(_ tab: SessionTab, wide: Bool) -> Bool {
        wide && listMaxWidth(tab) != nil
    }

    /// The list column's width in a wide window, or `nil` without one.
    static func listWidth(_ tab: SessionTab, windowWidth: CGFloat) -> CGFloat? {
        listMaxWidth(tab).map { WindowLayout.listWidth(windowWidth: windowWidth, max: $0) }
    }

    /// What the bottom of `tab`'s stack shows.
    static func stackRoot(_ tab: SessionTab, wide: Bool) -> StackRoot {
        guard wide else { return .destination }
        switch tab {
        case .chats: return .chatsHint
        case .contacts: return .blank
        case .settings: return .profile
        case .feed, .calls: return .destination
        }
    }

    /// Whether the screen for `route` at `index` of `tab`'s path is drawn
    /// with no back icon: in a wide window the first item of a destination
    /// with a list column sits beside the list and covers nothing.
    static func hidesBack(tab: SessionTab, index: Int, wide: Bool) -> Bool {
        index == 0 && hasListColumn(tab, wide: wide)
    }

    /// The conversation the list column draws selected: the one at the
    /// bottom of the Chats content column, in a wide window only.
    static func selectedConversationId(chatsPath: [TabRoute], wide: Bool) -> String? {
        guard wide, let first = chatsPath.first else { return nil }
        switch first {
        case .chat(let id), .channel(let id), .channelFound(let id, _),
             .channelSubscribe(let id, _, _):
            return id
        default:
            return nil
        }
    }

    /// Whether Settings shows Profile: chosen, or (wide) the filler shown
    /// while nothing is chosen. What the leave guard of the profile screen
    /// asks (UX `profile-screen.md` section 6).
    static func settingsShowsProfile(_ path: [TabRoute], wide: Bool) -> Bool {
        path.contains(.profile) || (wide && path.isEmpty)
    }

    /// Where a list asks to open `route`, and the path it lands on.
    struct Opening: Equatable {
        let tab: SessionTab
        let path: [TabRoute]
        /// A replacement of the content column, drawn without a push
        /// animation; `false` for an ordinary push.
        let replaces: Bool
    }

    /// A row of `tab`'s list asks to open `route`. Narrow: pushed over the
    /// list as today. Wide: the content column is replaced (the list beside
    /// it is the root); a conversation reached from Contacts opens in Chats
    /// (section 9.2, Contacts' `Message`).
    static func openFromList(
        _ route: TabRoute, from tab: SessionTab, wide: Bool,
        current: [TabRoute], chatsPath: [TabRoute]
    ) -> Opening {
        guard wide else {
            return Opening(tab: tab, path: current + [route], replaces: false)
        }
        let target = tab == .contacts && opensInChats(route) ? SessionTab.chats : tab
        return Opening(tab: target, path: [route], replaces: true)
    }

    /// An item opened from Feed, Calls or a contact screen in a wide window:
    /// Chats, with it at the bottom of the content column (section 9.2).
    static func opensInChats(_ route: TabRoute) -> Bool {
        switch route {
        case .chat, .channel, .channelFound, .channelSubscribe, .pendingChat:
            return true
        default:
            return false
        }
    }
}
