// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.ui.shell

import android.content.pm.ActivityInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `docs/ux/navigation.md` section 9: one navigation state drawn two ways.
 * The stack never changes because of a width change; only the drawing does.
 */
class ShellLayoutTest {
    private val topLevel = setOf("chats", "feed", "contacts", "calls", "settings")
    private val fullWindow = setOf("invite/{slug}", "group_join/{slug}")
    private val listTabs = mapOf(
        "chats" to RootFiller.SELECT_CHAT,
        "contacts" to RootFiller.EMPTY,
        "settings" to RootFiller.PROFILE,
    )

    private fun entry(id: String, route: String?, concrete: String? = route) = ShellEntry(id, route, concrete)

    private fun state(vararg entries: ShellEntry) =
        shellState(listOf(entry("graph", null)) + entries, topLevel, fullWindow)

    @Test
    fun `wide is 600 by 480 and up, by the window`() {
        assertTrue(isWideWindow(600, 480))
        assertTrue(isWideWindow(1280, 800))
        assertFalse(isWideWindow(599, 900))
        // A phone held sideways: medium wide, compact tall.
        assertFalse(isWideWindow(915, 412))
        assertFalse(isWideWindow(412, 915))
    }

    @Test
    fun `a phone screen is under 600 on its shorter side`() {
        assertTrue(isPhoneScreen(411))
        assertTrue(isPhoneScreen(599))
        assertFalse(isPhoneScreen(600))
        assertFalse(isPhoneScreen(840))
    }

    @Test
    fun `a phone is portrait only outside a call screen, a tablet turns`() {
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, requestedOrientationFor(phoneScreen = true, callScreenShown = false))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, requestedOrientationFor(phoneScreen = true, callScreenShown = true))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, requestedOrientationFor(phoneScreen = false, callScreenShown = false))
    }

    @Test
    fun `a pushed conversation stays open across a width change`() {
        val s = state(
            entry("e1", "chats"),
            entry("e2", "chat/{groupIdHex}", "chat/abcd"),
        )
        assertEquals("chats", s.tab)
        assertFalse(s.topIsTabRoot)
        assertEquals("e2", s.openItemEntryId)
        assertEquals("abcd", selectedConversationId(s.openItemRoute))

        val narrow = shellDrawing(s, wide = false, listTabs = listTabs)
        assertFalse(narrow.rail)
        assertFalse(narrow.bottomBar) // pushed: the tab bar is hidden
        assertNull(narrow.listColumn)
        assertNull(narrow.contentColumnRootEntryId)

        val wide = shellDrawing(s, wide = true, listTabs = listTabs)
        assertTrue(wide.rail)
        assertFalse(wide.bottomBar)
        assertEquals("chats", wide.listColumn)
        assertNull(wide.filler) // the conversation is in the content column
        assertEquals("e2", wide.contentColumnRootEntryId) // no back icon on it
    }

    @Test
    fun `info pushed over a conversation keeps its back icon when wide`() {
        val s = state(
            entry("e1", "chats"),
            entry("e2", "chat/{groupIdHex}", "chat/abcd"),
            entry("e3", "contact/{key}", "contact/k"),
        )
        val wide = shellDrawing(s, wide = true, listTabs = listTabs)
        assertEquals("e2", wide.contentColumnRootEntryId)
        assertEquals("abcd", selectedConversationId(s.openItemRoute))
    }

    @Test
    fun `nothing open shows the list narrow and the list with a filler wide`() {
        val s = state(entry("e1", "chats"))
        val narrow = shellDrawing(s, wide = false, listTabs = listTabs)
        assertTrue(narrow.bottomBar)
        assertTrue(narrow.listInHost)
        assertNull(narrow.filler)

        val wide = shellDrawing(s, wide = true, listTabs = listTabs)
        assertFalse(wide.listInHost)
        assertEquals("chats", wide.listColumn)
        assertEquals(RootFiller.SELECT_CHAT, wide.filler)
        assertNull(wide.contentColumnRootEntryId)
    }

    @Test
    fun `wide Settings shows Profile only as the filler, narrow the section list`() {
        val s = state(entry("e1", "chats"), entry("e2", "settings"))
        assertEquals("settings", s.tab)
        assertEquals(RootFiller.PROFILE, shellDrawing(s, true, listTabs).filler)
        val narrow = shellDrawing(s, false, listTabs)
        assertNull(narrow.filler)
        assertTrue(narrow.listInHost)
    }

    @Test
    fun `a chosen Settings section stays pushed narrow`() {
        val s = state(entry("e1", "chats"), entry("e2", "settings"), entry("e3", "settings/passkeys"))
        val narrow = shellDrawing(s, false, listTabs)
        assertFalse(narrow.bottomBar)
        val wide = shellDrawing(s, true, listTabs)
        assertEquals("settings", wide.listColumn)
        assertEquals("e3", wide.contentColumnRootEntryId)
    }

    @Test
    fun `Feed and Calls are one pane in both layouts`() {
        for (tab in listOf("feed", "calls")) {
            val s = state(entry("e1", "chats"), entry("e2", tab))
            val wide = shellDrawing(s, true, listTabs)
            assertTrue(wide.rail)
            assertNull(wide.listColumn)
            assertNull(wide.filler)
            val narrow = shellDrawing(s, false, listTabs)
            assertTrue(narrow.bottomBar)
            assertFalse(narrow.listInHost)
        }
    }

    @Test
    fun `a landing page stays full window`() {
        val s = state(entry("e1", "chats"), entry("e2", "invite/{slug}", "invite/x"))
        val wide = shellDrawing(s, true, listTabs)
        assertFalse(wide.rail)
        assertNull(wide.listColumn)
        assertFalse(wide.bottomBar)
    }

    @Test
    fun `the same stack gives the same state at either width`() {
        val stack = listOf(
            entry("graph", null),
            entry("e1", "chats"),
            entry("e4", "contacts"),
            entry("e5", "contact/{key}", "contact/k"),
        )
        val s = shellState(stack, topLevel, fullWindow)
        assertEquals("contacts", s.tab)
        assertEquals("contact/k", s.openItemRoute)
        // The drawing changes; the state it is drawn from does not.
        assertEquals(s, shellState(stack, topLevel, fullWindow))
        assertEquals("contacts", shellDrawing(s, true, listTabs).listColumn)
        assertNull(shellDrawing(s, false, listTabs).listColumn)
        assertNull(selectedConversationId(s.openItemRoute))
    }

    @Test
    fun `concrete routes fill in their arguments`() {
        assertEquals("chat/abcd", concreteRoute("chat/{groupIdHex}") { if (it == "groupIdHex") "abcd" else null })
        assertEquals("c1", selectedConversationId("channel/c1"))
        assertEquals("c1", selectedConversationId("channel/c1/info"))
        assertNull(concreteRoute(null) { null })
    }
}
