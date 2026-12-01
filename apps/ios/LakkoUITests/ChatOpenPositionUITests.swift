// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import XCTest

/// A short conversation is laid out once: from the first frame of the push
/// the timeline is where it stays, just under the header.
///
/// Against `ChatOpenFixture` (the production conversation screen with a voice
/// message and a video note, pushed from a list). On iOS 27 the timeline used
/// to be drawn about 120 pt low while the screen was pushed and then jump up
/// (once it stayed low). iOS 26.4 never showed it, so on that runtime this
/// test passes either way.
///
/// The accessibility tree is read only when the app is idle, after the push,
/// so a frame read from it would miss the move. The fixture instead records
/// every height the production date separator was laid out at
/// (`DateSeparator.debugPositionProbe`) and shows the list in a label.
final class ChatOpenPositionUITests: XCTestCase {

    private var app: XCUIApplication!

    override func setUp() {
        super.setUp()
        continueAfterFailure = false
        app = XCUIApplication()
        app.launchArguments = ["-LakkoUITestFixture", "chatOpen"] + UiTestLanguage.english
        app.launch()
    }

    override func tearDown() {
        app = nil
        super.tearDown()
    }

    func testTheTimelineDoesNotMoveAfterThePush() {
        let open = app.buttons["open-chat"]
        XCTAssertTrue(open.waitForExistence(timeout: 15))
        open.tap()

        let positions = app.descendants(matching: .any)["separator-positions"]
        XCTAssertTrue(positions.waitForExistence(timeout: 10))
        // Well after the push has ended.
        Thread.sleep(forTimeInterval: 3)
        let all = positions.label.split(separator: ",").compactMap { Int($0) }
        // Only what can be seen: the screen is also laid out once off the top
        // of the screen before it is shown (seen on iOS 27.2, about -428).
        let height = Int(app.frame.height)
        let tops = all.filter { $0 >= 0 && $0 < height }
        guard let final = tops.last else {
            return XCTFail("the date separator was never laid out on screen: \(all)")
        }
        XCTAssertEqual(tops.count, 1, "the timeline moved after first layout: \(all)")

        // Just under the header: the separator's own padding and the list's
        // top padding, nothing like a bar's height. 40 pt chosen.
        let header = Int(app.navigationBars.firstMatch.frame.maxY)
        XCTAssertLessThan(final - header, 40, "drawn \(final - header) pt below the header: \(tops)")
    }
}
