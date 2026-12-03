// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A call starting pauses the voice message or video note that plays, on every
 * screen, and keeps it resumable.
 */
class PlaybackInterruptTest {

    @Test
    fun firesOnlyWhenTheCallStartsHoldingTheAudio() {
        assertTrue(callStartsPlaybackInterrupt(true, null))
        assertTrue(callStartsPlaybackInterrupt(true, false))
        assertFalse(callStartsPlaybackInterrupt(true, true))
        assertFalse(callStartsPlaybackInterrupt(false, true))
        assertFalse(callStartsPlaybackInterrupt(false, null))
    }

    @Test
    fun pausesEveryRegisteredPlayerPastOneThatFailsAndNoneUnregistered() {
        val warned = mutableListOf<String>()
        PlaybackInterrupt.warn = { message, _ -> warned += message }
        val paused = mutableListOf<String>()
        val a = PlaybackInterrupt.register { paused += "a" }
        val bad = PlaybackInterrupt.register { error("gone") }
        val b = PlaybackInterrupt.register { paused += "b" }
        PlaybackInterrupt.interrupt()
        assertEquals(listOf("a", "b"), paused)
        assertEquals(1, warned.size)
        a()
        bad()
        b()
        PlaybackInterrupt.interrupt()
        assertEquals(listOf("a", "b"), paused)
    }

    @Test
    fun pausingTheHolderKeepsTheClaim() {
        val exclusive = ExclusivePlayback()
        var pauses = 0
        exclusive.claim("voice-1") { pauses += 1 }
        exclusive.pauseHolder()
        assertEquals(1, pauses)
        assertEquals("voice-1", exclusive.current())
        // A second voice message still pauses the first, as before.
        exclusive.claim("voice-2") { }
        assertEquals(2, pauses)
    }
}
