// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** `docs/ux/settings.md` section 7.2 — the chat background's choices and the gradient line. */
class ChatBackgroundTest {

    @Test
    fun `the tiles are None and the six built-ins in order, ids as on web`() {
        assertEquals(
            listOf("none", "dots", "waves", "grid", "dawn", "dusk", "sea"),
            ChatBackgroundChoice.BUILT_IN.map { it.id },
        )
        assertEquals("settings.appearance.background.sea", ChatBackgroundChoice.SEA.labelKey)
    }

    @Test
    fun `an unknown or missing stored id reads as None`() {
        assertEquals(ChatBackgroundChoice.NONE, ChatBackgroundChoice.of(null))
        assertEquals(ChatBackgroundChoice.NONE, ChatBackgroundChoice.of("plaid"))
        assertEquals(ChatBackgroundChoice.PHOTO, ChatBackgroundChoice.of("photo"))
    }

    @Test
    fun `the gradient line follows the CSS angle convention`() {
        // 180deg: from the top centre to the bottom centre.
        val (s180, e180) = cssGradientLine(180f, 100f, 200f)
        assertEquals(50f, s180.x, 0.01f)
        assertEquals(0f, s180.y, 0.01f)
        assertEquals(50f, e180.x, 0.01f)
        assertEquals(200f, e180.y, 0.01f)
        // 160deg: starts at the top a little left, ends at the bottom a little right.
        val (s, e) = cssGradientLine(160f, 100f, 100f)
        assertTrue(s.y < e.y && s.x < e.x)
        assertTrue(e.y - s.y > e.x - s.x)
    }
}
