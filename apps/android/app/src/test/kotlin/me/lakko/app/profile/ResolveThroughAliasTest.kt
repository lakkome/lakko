// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G3 (2026-11-29) — a never-set profile under a person's current key does
 * not hide the name held under their previous key; a name removed on purpose
 * (a real stamp) still wins.
 */
class ResolveThroughAliasTest {
    private fun name(primary: String, placeholder: Boolean = false) =
        ResolvedName(primary, null, placeholder, null, false, "f")

    private val aliases = mapOf("K3" to "K2")

    @Test
    fun `a nameless profile at stamp 0 lets the older key's name show`() {
        val profiles = mapOf(
            "K3" to PeerProfile(displayName = null, username = "w290827e", updatedAtMs = 0uL),
            "K2" to PeerProfile(displayName = "Eve", username = "w290827e", updatedAtMs = 5uL),
        )
        val resolved = resolveThroughAlias("K3", aliases, { isUnsetProfile(profiles[it], null) }) { key ->
            val p = profiles[key]
            name(p?.displayName ?: p?.username?.let { "@$it" } ?: "Member", p == null)
        }
        assertEquals("Eve", resolved.primary)
    }

    @Test
    fun `a real-stamped name removal still wins`() {
        val profiles = mapOf(
            "K3" to PeerProfile(displayName = null, username = "w290827e", updatedAtMs = 9uL),
            "K2" to PeerProfile(displayName = "Eve", username = "w290827e", updatedAtMs = 5uL),
        )
        val resolved = resolveThroughAlias("K3", aliases, { isUnsetProfile(profiles[it], null) }) { key ->
            val p = profiles[key]
            name(p?.displayName ?: p?.username?.let { "@$it" } ?: "Member", p == null)
        }
        assertEquals("@w290827e", resolved.primary)
    }

    @Test
    fun `a set name, a local rename or no alias keeps the current key's`() {
        assertFalse(isUnsetProfile(PeerProfile("Eve", null, 0uL), null))
        assertFalse(isUnsetProfile(PeerProfile(null, "eve", 0uL), "My Eve"))
        assertFalse(isUnsetProfile(null, null))
        assertTrue(isUnsetProfile(PeerProfile(" ", "eve", 0uL), null))
        // No alias: the current key's own label, whatever it is.
        val own = resolveThroughAlias("K9", aliases, { true }) { name("@eve") }
        assertEquals("@eve", own.primary)
        // An alias that knows nothing: the current key's own label.
        val nothing = resolveThroughAlias("K3", aliases, { true }) { key ->
            if (key == "K3") name("@eve") else name("Member", true)
        }
        assertEquals("@eve", nothing.primary)
    }
}
