// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import me.lakko.app.auth.RESET_CONTINUITY_WINDOW_MS
import me.lakko.app.auth.RESET_FAST_POLL_MS
import me.lakko.app.auth.RESET_FAST_WINDOW_MS
import me.lakko.app.auth.ResetContinuity
import me.lakko.app.auth.resetFastWindowOpen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R2 - R4 (2026-11-30) of the "return within 3 minutes" brief. */
class ResetReturnLatencyTest {

    // -- R2: the before-send identity check waits 3 s at most -------------

    @Test
    fun `a slow check holds the send 3 s at most and still finishes after`() = runTest {
        val worker = TestScope(testScheduler)
        val finished = CompletableDeferred<Unit>()
        val inTime = boundedWait(worker, SEND_IDENTITY_CHECK_WAIT_MS) {
            delay(10_000)
            finished.complete(Unit)
        }
        assertFalse(inTime)
        assertEquals(SEND_IDENTITY_CHECK_WAIT_MS, currentTime)
        // The check was not cancelled: its answer still takes effect.
        finished.await()
        assertEquals(10_000L, currentTime)
    }

    @Test
    fun `a quick check lets the send go at once, a failing one too`() = runTest {
        val worker = TestScope(testScheduler)
        assertTrue(boundedWait(worker, SEND_IDENTITY_CHECK_WAIT_MS) { delay(200) })
        assertEquals(200L, currentTime)
        assertTrue(boundedWait(worker, SEND_IDENTITY_CHECK_WAIT_MS) { throw IllegalStateException("offline") })
    }

    @Test
    fun `every one-to-one send path shares the bounded check, a group is let through`() = runTest {
        val worker = TestScope(testScheduler)
        val asked = ArrayList<String>()
        val gate = OneToOneSendCheck(worker, isOneToOne = { it == "one" }) { hex ->
            asked += hex
            delay(10_000)
        }
        // A group: no check, no wait.
        assertTrue(gate.beforeSend("group"))
        assertEquals(0L, currentTime)
        assertTrue(asked.isEmpty())
        // A one-to-one (the composer, the outbox delivery, a Retry, a poll
        // op all call this): checked, waited 3 s at most.
        assertFalse(gate.beforeSend("one"))
        assertEquals(listOf("one"), asked)
        assertEquals(SEND_IDENTITY_CHECK_WAIT_MS, currentTime)
    }

    @Test
    fun `the re-admission arm checks an account only before its first pin`() {
        assertTrue(armRunsIdentityCheck(pinHeld = false))
        assertFalse(armRunsIdentityCheck(pinHeld = true))
    }

    // -- R3: the channel returns go at once --------------------------------

    @Test
    fun `an accepted reset wakes the channel-return pass`() {
        val before = me.lakko.app.channels.ChannelReturnRuntime.wakes.value
        me.lakko.app.channels.ChannelReturnRuntime.notifyResetAccepted()
        assertEquals(before + 1, me.lakko.app.channels.ChannelReturnRuntime.wakes.value)
    }

    // -- R4: the first minutes after a sealed reset ------------------------

    private fun record(resetAtMs: Long, sealed: Boolean = true) = ResetContinuity(
        expiresAtMs = resetAtMs + RESET_CONTINUITY_WINDOW_MS,
        keyGeneration = "2",
        sealed = sealed,
    )

    @Test
    fun `the fast window is the first 10 minutes after a sealed reset`() {
        val t = 1_700_000_000_000L
        assertTrue(resetFastWindowOpen(record(t), t))
        assertTrue(resetFastWindowOpen(record(t), t + RESET_FAST_WINDOW_MS - 1))
        assertFalse(resetFastWindowOpen(record(t), t + RESET_FAST_WINDOW_MS))
        assertFalse(resetFastWindowOpen(record(t), t - 1))
        assertFalse(resetFastWindowOpen(record(t, sealed = false), t))
        assertFalse(resetFastWindowOpen(null, t))
    }

    @Test
    fun `inside the window a history-answer look is due every 5 s, else every minute`() {
        val look = GapLookRecord(
            groupIdHex = "aa",
            keys = emptyList(),
            gapFromMs = 0L,
            gapToMs = 1_000_000L,
            lastLookMs = 1_000_000L,
            route = ReentryRouteKind.MAILBOX,
        )
        val later = 1_000_000L + RESET_FAST_POLL_MS
        assertEquals(GapLookStep.LOOK, gapLookStep(look, later, RESET_FAST_POLL_MS))
        assertEquals(GapLookStep.WAIT, gapLookStep(look, later))
        assertEquals(GapLookStep.WAIT, gapLookStep(look, later - 1, RESET_FAST_POLL_MS))
        assertEquals(GapLookStep.LOOK, gapLookStep(look, 1_000_000L + GAP_HISTORY_LOOK_INTERVAL_MS))
    }
}
