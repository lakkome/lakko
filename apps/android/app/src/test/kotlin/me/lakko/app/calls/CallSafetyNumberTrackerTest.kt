// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.calls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * The call safety number follows a mid-call rekey (ADR-0029) in a group call
 * ([SfuCallUi] holds a [CallSafetyNumberTracker]). Before it the chip kept
 * the number derived at start: someone in the call since the start read an
 * old number while someone who joined after the rekey read the new one.
 *
 * The host JVM does not load the native core, so the derivation is a stand-in
 * that is a function of the seed bytes, as `callSafetyNumber` is; that the
 * production default calls the core is a one-line wiring this suite cannot run.
 */
class CallSafetyNumberTrackerTest {
    private val seedA = ByteArray(32) { 0xA1.toByte() }
    private val seedB = ByteArray(32) { 0xB2.toByte() }
    private val seedC = ByteArray(32) { 0xC3.toByte() }

    private var derived = 0
    private val derive: (ByteArray) -> String? = { seed ->
        derived += 1
        "number-" + seed.joinToString("") { "%02x".format(it) }.take(4)
    }

    @Test
    fun connectedShowsTheNumberOfTheStartingSeed() {
        val ui = CallUiState()
        val tracker = CallSafetyNumberTracker(seedA, derive)
        tracker.publish(ui)
        assertEquals(CallUiState.E2eeState(active = true, shortFingerprint = derive(seedA)), ui.e2ee.value)
    }

    @Test
    fun aRekeyWhileConnectedPublishesTheNewNumberAtOnce() {
        val ui = CallUiState()
        val tracker = CallSafetyNumberTracker(seedA, derive)
        tracker.publish(ui)

        tracker.rekey(seedB, connected = true, ui = ui)
        assertEquals(CallUiState.E2eeState(active = true, shortFingerprint = derive(seedB)), ui.e2ee.value)

        tracker.rekey(seedC, connected = true, ui = ui)
        assertEquals(derive(seedC), ui.e2ee.value.shortFingerprint)
    }

    @Test
    fun aRekeyBeforeConnectedIsWhatConnectShows() {
        val ui = CallUiState()
        val tracker = CallSafetyNumberTracker(seedA, derive)
        tracker.rekey(seedB, connected = false, ui = ui)
        // Not armed yet: nothing published before the call connects.
        assertFalse(ui.e2ee.value.active)
        tracker.publish(ui)
        assertEquals(derive(seedB), ui.e2ee.value.shortFingerprint)
    }

    @Test
    fun aRekeyToTheSameSeedKeepsTheNumber() {
        val ui = CallUiState()
        val tracker = CallSafetyNumberTracker(seedA, derive)
        tracker.publish(ui)
        derived = 0
        tracker.rekey(seedA.copyOf(), connected = true, ui = ui)
        assertEquals(0, derived)
        assertEquals("number-a1a1", ui.e2ee.value.shortFingerprint)
    }

    @Test
    fun aFailedDerivationDropsTheOldNumberRatherThanKeepingIt() {
        val ui = CallUiState()
        val tracker = CallSafetyNumberTracker(seedA) { seed ->
            if (seed.contentEquals(seedA)) "1111 2222 3333 4444" else throw IllegalStateException("bad seed")
        }
        tracker.publish(ui)
        tracker.rekey(seedB, connected = true, ui = ui)
        assertEquals(CallUiState.E2eeState(active = true, shortFingerprint = null), ui.e2ee.value)
    }
}
