// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.calls

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The own tile's avatar never takes the initials of the label `You`: seen on
 * an iPad on 2026-12-02 ("YO" for a person whose rail avatar read "IP").
 */
class CallTileAvatarTest {
    @Test
    fun ownTileWithoutANameUsesTheOwnAvatarName() {
        assertEquals("ipadwalk12020914", callTileAvatarName("", isLocal = true, ownAvatarName = "ipadwalk12020914", label = "You"))
    }

    @Test
    fun ownTileWithANameKeepsIt() {
        assertEquals("Boris Walk", callTileAvatarName(" Boris Walk ", isLocal = true, ownAvatarName = "boris", label = "Boris Walk"))
    }

    @Test
    fun ownTileWithNothingKnownIsEmpty() {
        assertEquals("", callTileAvatarName("", isLocal = true, ownAvatarName = "  ", label = "You"))
    }

    @Test
    fun someoneElseKeepsTheirLabel() {
        assertEquals("Carl Walk", callTileAvatarName("Carl Walk", isLocal = false, ownAvatarName = "me", label = "Carl Walk"))
    }
}
