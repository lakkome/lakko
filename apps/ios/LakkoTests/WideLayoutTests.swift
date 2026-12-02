// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import LakkoCore
import SwiftUI
import XCTest

@testable import Lakko

/// `docs/ux/navigation.md` section 9: wide or narrow, the column widths, the
/// phone-screen rule, and one navigation state drawn two ways.
final class WideLayoutTests: XCTestCase {

    // MARK: - 9.1 Wide or narrow

    func testWideNeedsBothSizeClassesRegular() {
        XCTAssertTrue(WindowLayout.isWide(horizontal: .regular, vertical: .regular))
        // A large phone held sideways: regular wide, compact tall.
        XCTAssertFalse(WindowLayout.isWide(horizontal: .regular, vertical: .compact))
        // A phone upright, a folded Duo, a narrow Split View pane.
        XCTAssertFalse(WindowLayout.isWide(horizontal: .compact, vertical: .regular))
        XCTAssertFalse(WindowLayout.isWide(horizontal: .compact, vertical: .compact))
        XCTAssertFalse(WindowLayout.isWide(horizontal: nil, vertical: .regular))
    }

    // MARK: - 9.5 Phone screen

    func testAPhoneScreenIsOneWhoseShorterSideIsUnder600() {
        XCTAssertTrue(WindowLayout.isPhoneScreen(shorterSide: 393))
        XCTAssertTrue(WindowLayout.isPhoneScreen(shorterSide: 599.5))
        XCTAssertFalse(WindowLayout.isPhoneScreen(shorterSide: 600))
        XCTAssertFalse(WindowLayout.isPhoneScreen(shorterSide: 744))
        // An unknown screen keeps today's portrait lock.
        XCTAssertTrue(WindowLayout.isPhoneScreen(nil))
    }

    @MainActor
    func testOnlyAPhoneScreenIsLocked() {
        XCTAssertEqual(CallOrientation.mask(phoneScreen: false), .all)
        // Outside a share on the large place a phone screen is portrait.
        if !CallOrientation.allowsLandscape {
            XCTAssertEqual(CallOrientation.mask(phoneScreen: true), .portrait)
        }
    }

    // MARK: - The window's corners

    /// The padding is the corner-adapted inset less the plain safe area, on
    /// the asked edges only: the vertical adaptation for top and bottom, the
    /// horizontal one for leading and trailing. Values as measured on the
    /// iPad simulator in a window about 680 pt wide (the rail: 43 below the
    /// window controls; the composer: 6.5 off the rounded corner).
    @MainActor
    func testCornerPaddingIsTheCornerPartOnTheAskedEdgesOnly() throws {
        guard #available(iOS 26.0, *) else { throw XCTSkip("iOS 26 API") }
        let plain = NSDirectionalEdgeInsets(top: 0, leading: 0, bottom: 0, trailing: 0)
        let horizontal = NSDirectionalEdgeInsets(top: 0, leading: 66, bottom: 0, trailing: 6.5)
        let vertical = NSDirectionalEdgeInsets(top: 43, leading: 0, bottom: 6.5, trailing: 0)

        let rail = WindowCornerRegionView.cornerPadding(
            plain: plain, horizontal: horizontal, vertical: vertical, edges: .top)
        XCTAssertEqual(rail, EdgeInsets(top: 43, leading: 0, bottom: 0, trailing: 0))

        let bar = WindowCornerRegionView.cornerPadding(
            plain: plain, horizontal: horizontal, vertical: vertical, edges: .horizontal)
        XCTAssertEqual(bar, EdgeInsets(top: 0, leading: 66, bottom: 0, trailing: 6.5))

        // What SwiftUI already applies (the plain safe area) is not added
        // again, and a smaller corner region never pads negatively.
        let inSafeArea = WindowCornerRegionView.cornerPadding(
            plain: NSDirectionalEdgeInsets(top: 50, leading: 0, bottom: 20, trailing: 10),
            horizontal: NSDirectionalEdgeInsets(top: 50, leading: 0, bottom: 20, trailing: 16.5),
            vertical: NSDirectionalEdgeInsets(top: 43, leading: 0, bottom: 20, trailing: 10),
            edges: .all)
        XCTAssertEqual(inSafeArea, EdgeInsets(top: 0, leading: 0, bottom: 0, trailing: 6.5))

        XCTAssertEqual(
            WindowCornerRegionView.cornerPadding(
                plain: plain, horizontal: horizontal, vertical: vertical, edges: []),
            EdgeInsets())
    }

    /// A window that fills its screen (a phone, the Duo, an iPad app full
    /// screen or filled) is left as it was; a smaller window is not.
    @MainActor
    func testOnlyAWindowSmallerThanItsScreenIsPaddedOffTheCorners() throws {
        guard #available(iOS 26.0, *) else { throw XCTSkip("iOS 26 API") }
        let screen = CGSize(width: 834, height: 1210)
        XCTAssertTrue(WindowCornerRegionView.fillsScreen(window: screen, screen: screen))
        XCTAssertTrue(WindowCornerRegionView.fillsScreen(
            window: CGSize(width: 834.2, height: 1209.8), screen: screen))
        XCTAssertFalse(WindowCornerRegionView.fillsScreen(
            window: CGSize(width: 684, height: 1053), screen: screen))
        // As wide as the screen but not as tall is still a window.
        XCTAssertFalse(WindowCornerRegionView.fillsScreen(
            window: CGSize(width: 834, height: 1053), screen: screen))
        // No screen known: the layout as it was.
        XCTAssertTrue(WindowCornerRegionView.fillsScreen(window: screen, screen: nil))
    }

    // MARK: - 9.2 Column widths (the core's rule)

    func testListColumnWidths() {
        XCTAssertEqual(WindowLayout.railWidth, 72)
        // Roomy: the maximum.
        XCTAssertEqual(ShellNavigation.listWidth(.chats, windowWidth: 1194), 340)
        XCTAssertEqual(ShellNavigation.listWidth(.contacts, windowWidth: 1194), 340)
        XCTAssertEqual(ShellNavigation.listWidth(.settings, windowWidth: 1194), 280)
        // The list gives way first: 744 - 72 - 380 = 292.
        XCTAssertEqual(ShellNavigation.listWidth(.chats, windowWidth: 744), 292)
        XCTAssertEqual(ShellNavigation.listWidth(.settings, windowWidth: 744), 280)
        // A fractional width is taken in whole points, rounded down.
        XCTAssertEqual(ShellNavigation.listWidth(.chats, windowWidth: 744.9), 292)
        // Never below 240.
        XCTAssertEqual(ShellNavigation.listWidth(.chats, windowWidth: 600), 240)
        XCTAssertEqual(ShellNavigation.listWidth(.chats, windowWidth: 0), 240)
        // Feed and Calls have no list column.
        XCTAssertNil(ShellNavigation.listWidth(.feed, windowWidth: 1194))
        XCTAssertNil(ShellNavigation.listWidth(.calls, windowWidth: 1194))
        XCTAssertFalse(ShellNavigation.hasListColumn(.chats, wide: false))
        XCTAssertTrue(ShellNavigation.hasListColumn(.chats, wide: true))
        XCTAssertFalse(ShellNavigation.hasListColumn(.feed, wide: true))
    }

    // MARK: - 9.3 / 9.4 One state, two drawings

    /// A conversation with its info over it, drawn narrow then wide then
    /// narrow again: the state is never written by the change, the
    /// conversation keeps its place in the same stack (index 0), the info
    /// keeps its back icon, and only the conversation loses its back icon
    /// beside the list.
    func testAConversationAndItsInfoAcrossAWidthChange() {
        let path: [TabRoute] = [.chat(groupIdHex: "aa"), .groupInfo(groupIdHex: "aa")]
        for wide in [false, true, false] {
            XCTAssertEqual(ShellNavigation.stackRoot(.chats, wide: wide), wide ? .chatsHint : .destination)
            XCTAssertEqual(ShellNavigation.hidesBack(tab: .chats, index: 0, wide: wide), wide)
            XCTAssertFalse(ShellNavigation.hidesBack(tab: .chats, index: 1, wide: wide))
            XCTAssertEqual(
                ShellNavigation.selectedConversationId(chatsPath: path, wide: wide), wide ? "aa" : nil)
        }
        XCTAssertEqual(path, [.chat(groupIdHex: "aa"), .groupInfo(groupIdHex: "aa")])
    }

    func testNothingOpenDrawsTheListOrTheEmptyState() {
        XCTAssertEqual(ShellNavigation.stackRoot(.chats, wide: false), .destination)
        XCTAssertEqual(ShellNavigation.stackRoot(.chats, wide: true), .chatsHint)
        XCTAssertEqual(ShellNavigation.stackRoot(.contacts, wide: true), .blank)
        XCTAssertEqual(ShellNavigation.stackRoot(.feed, wide: true), .destination)
        XCTAssertEqual(ShellNavigation.stackRoot(.calls, wide: true), .destination)
        XCTAssertNil(ShellNavigation.selectedConversationId(chatsPath: [], wide: true))
    }

    /// Settings: Profile is the wide filler only. Turning narrow shows the
    /// section list; a section the person chose stays.
    func testSettingsProfileIsOnlyTheWideFiller() {
        XCTAssertEqual(ShellNavigation.stackRoot(.settings, wide: true), .profile)
        XCTAssertEqual(ShellNavigation.stackRoot(.settings, wide: false), .destination)
        XCTAssertTrue(ShellNavigation.settingsShowsProfile([], wide: true))
        XCTAssertFalse(ShellNavigation.settingsShowsProfile([], wide: false))
        XCTAssertTrue(ShellNavigation.settingsShowsProfile([.profile], wide: false))
        XCTAssertFalse(ShellNavigation.settingsShowsProfile([.passkeys], wide: true))
        XCTAssertTrue(ShellNavigation.hidesBack(tab: .settings, index: 0, wide: true))
        XCTAssertFalse(ShellNavigation.hidesBack(tab: .settings, index: 1, wide: true))
    }

    /// A row of a list pushes over the list when narrow and fills the
    /// content column when wide; a conversation reached from Contacts opens
    /// in Chats.
    func testOpeningFromAList() {
        let open = ShellNavigation.openFromList(
            .chat(groupIdHex: "bb"), from: .chats, wide: false,
            current: [.chat(groupIdHex: "aa")], chatsPath: [.chat(groupIdHex: "aa")])
        XCTAssertEqual(open, .init(
            tab: .chats, path: [.chat(groupIdHex: "aa"), .chat(groupIdHex: "bb")], replaces: false))

        let wide = ShellNavigation.openFromList(
            .chat(groupIdHex: "bb"), from: .chats, wide: true,
            current: [.chat(groupIdHex: "aa"), .groupInfo(groupIdHex: "aa")],
            chatsPath: [.chat(groupIdHex: "aa")])
        XCTAssertEqual(wide, .init(tab: .chats, path: [.chat(groupIdHex: "bb")], replaces: true))

        let contact = ShellNavigation.openFromList(
            .contactDetail(messageId: 7), from: .contacts, wide: true, current: [], chatsPath: [])
        XCTAssertEqual(contact, .init(tab: .contacts, path: [.contactDetail(messageId: 7)], replaces: true))

        let pending = ShellNavigation.openFromList(
            .pendingChat(accountIdHex: "cc"), from: .contacts, wide: true, current: [], chatsPath: [])
        XCTAssertEqual(pending.tab, .chats)

        let section = ShellNavigation.openFromList(
            .passkeys, from: .settings, wide: true, current: [.profile], chatsPath: [])
        XCTAssertEqual(section, .init(tab: .settings, path: [.passkeys], replaces: true))
    }

    // MARK: - 9.2 Settings: the section list and its pages

    /// `docs/ux/settings.md` sections 1 and 7: every section names itself, a
    /// page names the section its back control returns to.
    func testSettingsRoutesNameTheirSection() {
        for section in SettingsSectionId.allCases {
            XCTAssertEqual(SettingsSectionId.of(section.route), section)
            XCTAssertNil(SettingsSectionId.parent(of: section.route))
        }
        let pages: [(TabRoute, SettingsSectionId)] = [
            (.whoCanFindMe, .privacy), (.blockedPeople, .privacy), (.yourReports, .privacy),
            (.exportData, .privacy), (.password, .security), (.passkeys, .security),
            (.antiCensorship, .security), (.recoveryEmail(remove: false), .security),
            (.savePhrase, .security), (.addDevice, .devices), (.textSize, .appearance),
            (.donations, .about), (.supporters, .about),
        ]
        for (route, section) in pages {
            XCTAssertEqual(SettingsSectionId.parent(of: route), section, "\(route)")
        }
        XCTAssertNil(SettingsSectionId.of(.chat(groupIdHex: "ab")))
        XCTAssertNil(SettingsSectionId.of(nil))
    }

    /// `docs/ux/settings.md` section 7.3: About's rows in the shared order.
    func testAboutRowsKeepTheSharedOrder() {
        XCTAssertEqual(SettingsAboutRow.order, [
            .betaNotice, .version, .translationsUpdated, .support, .licence, .protection,
            .supporters, .faq, .terms, .privacyPolicy, .cityData,
        ])
    }
}
