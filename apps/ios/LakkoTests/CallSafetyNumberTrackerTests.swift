// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import LakkoCore
import XCTest
@testable import Lakko

/// The call safety number follows a mid-call rekey (ADR-0029) in a group call
/// (`SfuCallUi` holds a ``CallSafetyNumberTracker``). Before it the chip kept
/// the number derived at start: someone in the call since the start read an
/// old number while someone who joined after the rekey read the new one, and
/// a rekey that landed before the call connected was overwritten by the start
/// number on connect. The numbers here come from the real core.
@MainActor
final class CallSafetyNumberTrackerTests: XCTestCase {
    private let seedA = Data(repeating: 0xA1, count: 32)
    private let seedB = Data(repeating: 0xB2, count: 32)
    private let seedC = Data(repeating: 0xC3, count: 32)

    private func number(_ seed: Data) throws -> String {
        try callSafetyNumber(seed: seed)
    }

    func testConnectedShowsTheNumberOfTheStartingSeed() throws {
        let ui = CallUiState()
        let tracker = CallSafetyNumberTracker(seed: seedA)
        tracker.publish(to: ui)
        XCTAssertEqual(ui.e2ee, CallUiState.E2eeState(active: true, shortFingerprint: try number(seedA)))
    }

    func testRekeyWhileConnectedPublishesTheNewNumberAtOnce() throws {
        let ui = CallUiState()
        let tracker = CallSafetyNumberTracker(seed: seedA)
        tracker.publish(to: ui)
        XCTAssertNotEqual(try number(seedA), try number(seedB))

        tracker.rekey(seedB, connected: true, ui: ui)
        XCTAssertEqual(ui.e2ee, CallUiState.E2eeState(active: true, shortFingerprint: try number(seedB)))

        tracker.rekey(seedC, connected: true, ui: ui)
        XCTAssertEqual(ui.e2ee.shortFingerprint, try number(seedC))
    }

    func testRekeyBeforeConnectedIsWhatConnectShows() throws {
        let ui = CallUiState()
        let tracker = CallSafetyNumberTracker(seed: seedA)
        tracker.rekey(seedB, connected: false, ui: ui)
        // Not armed yet: nothing published before the call connects.
        XCTAssertFalse(ui.e2ee.active)
        tracker.publish(to: ui)
        XCTAssertEqual(ui.e2ee.shortFingerprint, try number(seedB))
    }

    func testRekeyToTheSameSeedKeepsTheNumber() throws {
        let ui = CallUiState()
        var derived = 0
        let tracker = CallSafetyNumberTracker(seed: seedA, derive: { derived += 1; return try? callSafetyNumber(seed: $0) })
        tracker.publish(to: ui)
        tracker.rekey(Data(seedA), connected: true, ui: ui)
        XCTAssertEqual(derived, 1)
        XCTAssertEqual(ui.e2ee.shortFingerprint, try number(seedA))
    }

    func testAFailedDerivationDropsTheOldNumberRatherThanKeepingIt() throws {
        let ui = CallUiState()
        let tracker = CallSafetyNumberTracker(
            seed: seedA, derive: { $0 == self.seedA ? "1111 2222 3333 4444" : nil })
        tracker.publish(to: ui)
        tracker.rekey(seedB, connected: true, ui: ui)
        XCTAssertEqual(ui.e2ee, CallUiState.E2eeState(active: true, shortFingerprint: nil))
    }
}
