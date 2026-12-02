// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.discover

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import me.lakko.app.l10n.UiText

/**
 * ADR-0059 S4 Android — the Discover model behind its seam (the daily
 * refresh keeps picked buckets only, an all-failed refresh reads as
 * unavailable, the handle check before subscribing).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DiscoverRuntimeTest {

    private fun id(n: Int) = n.toString().padStart(32, '0')

    // --- Discover model ---------------------------------------------------

    private class FakeBackend : DiscoverBackend {
        val asked = mutableListOf<Int>()
        var failAll = false
        var resolved: me.lakko.app.channels.PublicChannelFound? = null
        var prefs = DiscoverPrefs()
        override suspend fun fetchBucket(topic: Int, language: String): List<DirectoryItemWire> {
            asked += topic
            if (failAll) throw IllegalStateException("offline")
            return listOf(DirectoryItemWire(topic.toString().padStart(32, '0'), "L$topic", "10+"))
        }
        override suspend fun fetchListing(channelIdHex: String): DirectoryItemWire? = null
        override suspend fun search(query: String): List<DirectoryItemWire> = emptyList()
        override suspend fun resolveHandle(handle: String): me.lakko.app.channels.PublicChannelFound? = resolved
        override fun decodeListing(listingB64: String): DecodedListing? {
            val t = listingB64.removePrefix("L").toInt()
            return DecodedListing(t.toString().padStart(32, '0'), "h$t", "N$t", "", t, "en")
        }
        override fun topics(): List<Int> = (0 until 24).toList()
        override fun loadPrefs(accountIdB64: String): DiscoverPrefs = prefs
        override fun savePrefs(accountIdB64: String, prefs: DiscoverPrefs) {
            this.prefs = prefs
        }
        override fun searchErrorText(error: Throwable): UiText = UiText("err")
        override fun lookupErrorText(error: Throwable): UiText = UiText("lookup")
    }

    @Test
    fun `a refresh asks eight buckets and keeps only the picked ones`() = runTest(StandardTestDispatcher()) {
        val b = FakeBackend()
        b.prefs = DiscoverPrefs(topics = listOf(2, 4), language = "en")
        val m = DiscoverModel(b, { "acct" }, this, "en", nowMs = { 1_790_000_000_000L })
        m.load()
        m.refresh()
        assertEquals(8, b.asked.size)
        assertEquals(setOf("2:en", "4:en"), b.prefs.buckets.keys)
        assertEquals(listOf(id(2), id(4)).toSet(), m.bucketCards().map { it.channelIdHex }.toSet())
        b.asked.clear()
        m.refresh()
        assertTrue("not due again the same day", b.asked.isEmpty())
    }

    @Test
    fun `a refresh where every bucket failed reads as unavailable and keeps the cache`() = runTest(StandardTestDispatcher()) {
        val b = FakeBackend()
        val cached = mapOf("2:en" to CachedBucket(1, listOf(DirectoryItemWire(id(2), "L2", "10+"))))
        b.prefs = DiscoverPrefs(topics = listOf(2), language = "en", buckets = cached)
        b.failAll = true
        val m = DiscoverModel(b, { "acct" }, this, "en")
        m.load()
        m.refresh(force = true)
        assertTrue(m.unavailable.value)
        assertEquals(cached, b.prefs.buckets)
    }

    @Test
    fun `subscribing checks the handle first and a mismatch removes the card`() = runTest(StandardTestDispatcher()) {
        val b = FakeBackend()
        val m = DiscoverModel(b, { "acct" }, this, "en")
        val card = DirectoryCard(id(1), "books", "Books", "", 1, "en", "10+", CardSource.BUCKET, 0, null)
        var opened: Pair<String, String>? = null
        b.resolved = found(id(2))
        m.subscribe(card) { f -> opened = f.idHex to f.handle }
        assertEquals(null, opened)
        assertTrue(id(1) in m.gone.value)
        assertEquals(DiscoverCopy.GONE, m.notice.value)
        b.resolved = null
        m.subscribe(card) { f -> opened = f.idHex to f.handle }
        assertEquals(null, opened)
        b.resolved = found(id(1))
        m.subscribe(card) { f -> opened = f.idHex to f.handle }
        assertEquals(id(1) to "books", opened)
    }

    private fun found(idHex: String, name: String = "Walk news") =
        me.lakko.app.channels.PublicChannelFound(idHex, "books", name, ByteArray(32) { 7 })

    @Test
    fun `a public channel subscribed from a Discover card reads at once under the record's name`() =
        runTest(StandardTestDispatcher()) {
            // Seen 2026-11-24: the card's Subscribe kept no read key and no
            // name, so the channel opened titled by its handle and waited for
            // its owner as if it were private. It now takes the one
            // public-channel Subscribe a search result takes.
            val b = FakeBackend()
            val m = DiscoverModel(b, { "acct" }, this, "en")
            val card = DirectoryCard(id(1), "books", "Books listing", "", 1, "en", "<10", CardSource.BUCKET, 0, null)
            b.resolved = found(id(1))
            val kept = mutableListOf<Triple<String, String, List<Byte>>>()
            var opened: Triple<String, String, String>? = null
            m.subscribe(card) { f ->
                me.lakko.app.channels.subscribePublicChannel(
                    f,
                    "acct",
                    keepReadKey = { a, hex, key -> kept += Triple(a, hex, key.toList()) },
                    open = { hex, handle, name -> opened = Triple(hex, handle, name) },
                )
            }
            assertEquals(listOf(Triple("acct", id(1), ByteArray(32) { 7 }.toList())), kept)
            assertEquals(Triple(id(1), "books", "Walk news"), opened)
            // Holding the read key is what reads the channel as public: no
            // waiting line, its public seeds open.
            assertEquals(true, me.lakko.app.channels.channelIsPublic(null, null, holdsReadKey = true))
            // A record with no name keeps the card's.
            b.resolved = found(id(1), name = "")
            m.subscribe(card) { f ->
                me.lakko.app.channels.subscribePublicChannel(f, "acct", { _, _, _ -> }, { h, _, n -> opened = Triple(h, "", n) })
            }
            assertEquals("Books listing", opened?.third)
        }

    @Test
    fun `no picked topics, no download`() = runTest(StandardTestDispatcher()) {
        val b = FakeBackend()
        val m = DiscoverModel(b, { "acct" }, this, "en")
        m.load()
        m.refresh(force = true)
        assertTrue(b.asked.isEmpty())
    }
}
