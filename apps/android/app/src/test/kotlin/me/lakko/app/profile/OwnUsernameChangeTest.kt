// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G5 (2026-11-29) — a username that reaches a device with no stored profile
 * (a reset device) creates the profile at stamp 0, so a name returned later
 * (a real, older stamp) is still adopted.
 */
class OwnUsernameChangeTest {
    @Test
    fun `no stored profile - created at stamp 0 and a returned name is adopted`() {
        val created = checkNotNull(ownUsernameChange(null, "w290827e", nowMs = 1_000_000L))
        assertEquals(0L, created.updatedAtMs)
        assertEquals(0L, created.nameUpdatedAtMs)
        assertNull(created.displayName)
        assertEquals("w290827e", created.username)
        // A name set before the reset (stamp 500_000) still comes back.
        assertTrue(adoptsReturnedProfile(500_000uL, created.updatedAtMs.toULong()))
    }

    @Test
    fun `a stored profile moves its stamp, and the same username is no change`() {
        val held = OwnProfile(displayName = "Eve", username = "eve", updatedAtMs = 10L, nameUpdatedAtMs = 10L)
        val renamed = checkNotNull(ownUsernameChange(held, "eve2", nowMs = 50L))
        assertEquals("Eve", renamed.displayName)
        assertEquals("eve2", renamed.username)
        assertEquals(50L, renamed.updatedAtMs)
        assertNull(ownUsernameChange(held, "eve", nowMs = 60L))
    }
}
