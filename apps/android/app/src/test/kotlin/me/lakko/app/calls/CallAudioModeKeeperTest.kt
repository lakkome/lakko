// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.calls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The audio mode goes back to what it was before any call screen took the
 * call mode, and only when the last one lets go: two call screens up at once
 * must not leave the communication mode set after every call has ended.
 */
class CallAudioModeKeeperTest {
    private val normal = 0
    private val inCommunication = 3

    @Test
    fun oneScreenPutsTheModeItFoundBack() {
        val keeper = CallAudioModeKeeper()
        keeper.take(normal)
        assertEquals(normal, keeper.give())
    }

    @Test
    fun overlappingScreensRestoreTheModeFoundBeforeTheFirst() {
        val keeper = CallAudioModeKeeper()
        keeper.take(normal)
        // The second screen finds the call mode the first one set.
        keeper.take(inCommunication)
        // The first screen goes while the second still runs a call.
        assertNull(keeper.give())
        // The last one puts back the mode from before any call, not the call mode.
        assertEquals(normal, keeper.give())
    }

    @Test
    fun anExtraGiveChangesNothing() {
        val keeper = CallAudioModeKeeper()
        assertNull(keeper.give())
        keeper.take(normal)
        assertEquals(normal, keeper.give())
        assertNull(keeper.give())
        // A later call starts from what it finds then.
        keeper.take(inCommunication)
        assertEquals(inCommunication, keeper.give())
    }
}
