// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.chat

import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import me.lakko.app.devices.HistoryBundleCodec
import me.lakko.app.push.previewKindOf
import me.lakko.app.ui.chat.TimelineItem
import me.lakko.app.ui.chat.buildTimeline
import me.lakko.app.ui.chat.isHiddenSystemRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.lakko_ffi_uniffi.MessageBodyKind

/**
 * `docs/ux/call-links.md` section 3.1 (ADR-0032 amendment of 2026-12-01) —
 * the `call ended` rows as this client files, persists and draws them, and
 * where a device that left a call last says so. The card's own state is the
 * core's rule (`callLinkCard`), which the host JVM cannot load; what is pinned
 * here is everything around it.
 */
class CallEndedRowsTest {

    private val origin = "https://lakko.me"
    private val link = "AbCd_-12"
    private val other = "ZyXw9876"

    private fun card(id: Long, slug: String = link, at: String = "2026-12-01T10:00:00Z", deleted: Boolean = false) =
        ChatMessage(
            messageId = id,
            direction = Direction.Incoming,
            text = "$origin/c/$slug#secretPart",
            createdAt = at,
            authorKey = "anna",
            deleted = deleted,
        )

    private fun ended(id: Long, slug: String = link, at: String) = callEndedRow(id, slug, at)

    private fun ms(iso: String): Long = Instant.parse(iso).toEpochMilli()

    @Test
    fun `only an 8-character base64url id is a link id`() {
        assertTrue(isCallEndedLinkId("AbCd_-12"))
        assertFalse(isCallEndedLinkId("short"))
        assertFalse(isCallEndedLinkId("AbCd_-123"))
        assertFalse(isCallEndedLinkId("AbCd+/12"))
    }

    @Test
    fun `the earliest end of each link wins`() {
        val rows = listOf(
            card(1),
            ended(2, at = "2026-12-01T11:00:00Z"),
            ended(3, at = "2026-12-01T10:30:00Z"),
            ended(4, slug = other, at = "2026-12-01T12:00:00Z"),
        )
        assertEquals(
            mapOf(link to ms("2026-12-01T10:30:00Z"), other to ms("2026-12-01T12:00:00Z")),
            callLinkEnds(rows),
        )
    }

    @Test
    fun `a call ended row with a card of its link is not drawn on its own`() {
        val rows = listOf(card(1), ended(2, at = "2026-12-01T11:00:00Z"))
        assertTrue(standaloneCallEndedRows(rows, origin).isEmpty())
        val timeline = buildTimeline(rows, ms("2026-12-01T12:00:00Z"), ZoneId.of("UTC"), true, Locale.ENGLISH, callLinkOrigin = origin)
        val drawn = timeline.filterIsInstance<TimelineItem.Row>().map { it.message.messageId }
        assertEquals(listOf(1L), drawn)
    }

    @Test
    fun `without a card only the earliest call ended row is drawn`() {
        val rows = listOf(
            ended(5, at = "2026-12-01T11:00:00Z"),
            ended(6, at = "2026-12-01T10:30:00Z"),
            ended(7, at = "2026-12-01T10:30:00Z"),
        )
        assertEquals(setOf(6L), standaloneCallEndedRows(rows, origin))
        val timeline = buildTimeline(rows, ms("2026-12-01T12:00:00Z"), ZoneId.of("UTC"), true, Locale.ENGLISH, callLinkOrigin = origin)
        assertEquals(listOf(6L), timeline.filterIsInstance<TimelineItem.Row>().map { it.message.messageId })
    }

    @Test
    fun `a deleted card leaves the call ended row on its own`() {
        val rows = listOf(card(1, deleted = true), ended(2, at = "2026-12-01T11:00:00Z"))
        assertEquals(setOf(2L), standaloneCallEndedRows(rows, origin))
    }

    @Test
    fun `a card on another host does not count as a card of the link`() {
        val foreign = card(1).copy(text = "https://elsewhere.example/c/$link#secretPart")
        assertEquals(setOf(2L), standaloneCallEndedRows(listOf(foreign, ended(2, at = "2026-12-01T11:00:00Z")), origin))
    }

    @Test
    fun `a call ended row is hidden unless it is drawn on its own, and its text never shows`() {
        val row = ended(2, at = "2026-12-01T11:00:00Z")
        assertTrue(isHiddenSystemRow(row))
        assertFalse(isHiddenSystemRow(row, standaloneCallEnded = setOf(2L)))
        // A stored row whose id could not be read back is a bare system row.
        assertTrue(isHiddenSystemRow(row.copy(callEndedLinkId = null), isGroup = true))
    }

    @Test
    fun `a call ended row is never a preview and never unread`() {
        val rows = listOf(card(1), ended(2, at = "2026-12-01T11:00:00Z"))
        assertEquals(1L, DeletedRows.previewSource(rows)?.messageId)
        assertEquals(Direction.System, rows[1].direction)
    }

    @Test
    fun `a call ended message never makes a notification`() {
        assertNull(previewKindOf(MessageBodyKind.CALL_ENDED))
    }

    @Test
    fun `the link id survives the message log`() {
        val row = ended(9, at = "2026-12-01T11:00:00Z")
        val back = PersistedMessage.from(row).toChatMessage()
        assertEquals(link, back?.callEndedLinkId)
        assertEquals(Direction.System, back?.direction)
        val bad = PersistedMessage.from(row).copy(callEndedLinkId = "nope").toChatMessage()
        assertNull(bad?.callEndedLinkId)
        assertTrue(bad != null && isHiddenSystemRow(bad))
    }

    @Test
    fun `a history bundle carries no call ended row`() {
        val rows = listOf(PersistedMessage.from(card(1)), PersistedMessage.from(ended(2, at = "2026-12-01T11:00:00Z")))
        assertEquals(listOf(1L), HistoryBundleCodec.bundledMessages(rows).map { it.messageId })
    }

    @Test
    fun `the conversations told are those holding a card of the link`() {
        val threads = mapOf(
            "aa" to listOf(card(1)),
            "bb" to listOf(card(1, slug = other)),
            "cc" to listOf(card(1, deleted = true)),
            "dd" to listOf(ChatMessage(messageId = 1, direction = Direction.Incoming, text = "hello", createdAt = "")),
        )
        assertEquals(mapOf("aa" to setOf(link)), conversationsWithCallLink(threads, setOf(link), origin))
        assertTrue(conversationsWithCallLink(threads, emptySet(), origin).isEmpty())
    }

    @Test
    fun `the ids a device reports come from the slug it joined and the link it minted`() {
        assertEquals(setOf(link), reportableCallLinkIds(link, null, origin))
        assertEquals(setOf(other), reportableCallLinkIds(null, "$origin/c/$other#secretPart", origin))
        assertEquals(setOf(other), reportableCallLinkIds(null, "$origin/c/$other", origin))
        assertEquals(setOf(link, other), reportableCallLinkIds(link, "$origin/c/$other#s", origin))
        assertTrue(reportableCallLinkIds(null, null, origin).isEmpty())
        assertTrue(reportableCallLinkIds("legacy-long-slug", "$origin/c/0123456789abcdef#s", origin).isEmpty())
    }

    @Test
    fun `the end time is the clock today and a date with it otherwise`() {
        val zone = ZoneId.of("UTC")
        val now = ms("2026-12-01T15:00:00Z")
        assertEquals("14:32", callEndedTimeText(ms("2026-12-01T14:32:00Z"), now, zone, true, Locale.ENGLISH, Locale.UK))
        assertEquals("28 Nov, 14:32", callEndedTimeText(ms("2026-11-28T14:32:00Z"), now, zone, true, Locale.ENGLISH, Locale.UK))
        assertEquals("28 Nov 2025, 14:32", callEndedTimeText(ms("2025-11-28T14:32:00Z"), now, zone, true, Locale.ENGLISH, Locale.UK))
    }
}
