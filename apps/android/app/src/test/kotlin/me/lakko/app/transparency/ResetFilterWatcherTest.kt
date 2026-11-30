// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.transparency

import kotlinx.coroutines.test.runTest
import me.lakko.app.account.AccountStoreGate
import me.lakko.app.auth.MarkerStorage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * R1 (2026-11-30) — the reset filter client: the held head is fetched from,
 * verified, kept per account; a hit runs that person's identity check at once,
 * a miss nothing; a refusal keeps the head; an absence past the filters checks
 * everyone once. The core (verify, hash, catch-up) is a fake here: the host JVM
 * loads no native library, and the rules are tested in Rust.
 */
class ResetFilterWatcherTest {
    private class MapStorage : MarkerStorage {
        val rows = HashMap<String, String>()
        override fun get(key: String): String? = rows[key]
        override fun set(key: String, value: String) {
            rows[key] = value
        }
        override fun remove(key: String) {
            rows.remove(key)
        }
    }

    private class FakePort(
        val ids: List<ByteArray>,
        var fetchPlan: ResetFilterFetch = ResetFilterFetch.StartAtHead,
    ) : ResetFilterPort {
        val fetched = ArrayList<ULong?>()
        val verifiedWith = ArrayList<ResetFilterHead?>()
        val checked = ArrayList<Int>()
        /** One answer per verify: (head period, more, hit indexes), or a refusal code. */
        val answers = ArrayDeque<Any>()

        override fun catchUp(heldPeriod: ULong?, nowUnixSecs: ULong): ResetFilterFetch = fetchPlan
        override suspend fun fetch(sincePeriod: ULong?): ByteArray {
            fetched += sincePeriod
            return byteArrayOf(1)
        }
        override fun verify(
            batch: ByteArray,
            held: ResetFilterHead?,
            nowUnixSecs: ULong,
            usernameHashes: List<ByteArray>,
        ): VerifiedResetFilter {
            verifiedWith += held
            val a = answers.removeFirst()
            if (a is String) throw ResetFilterRefused(a)
            @Suppress("UNCHECKED_CAST")
            val t = a as Triple<ULong, Boolean, List<Int>>
            val (period, more, hits) = t
            return VerifiedResetFilter(ResetFilterHead(period, ByteArray(32) { period.toByte() }), more, hits)
        }
        override fun knownAccountIds(): List<ByteArray> = ids
        override fun usernameHash(accountId: ByteArray): ByteArray = accountId
        override suspend fun checkIdentity(accountId: ByteArray) {
            checked += ids.indexOfFirst { it.contentEquals(accountId) }
        }
    }

    private val ids = (1..3).map { i -> ByteArray(16) { i.toByte() } }
    private val logs = ArrayList<String>()

    @Before
    fun setUp() = AccountStoreGate.resetForTest()

    @After
    fun tearDown() = AccountStoreGate.resetForTest()

    @Test
    fun `a hit runs that person's check at once, a miss nothing, and the head is kept`() = runTest {
        val storage = MapStorage()
        val store = ResetFilterHeadStore(storage)
        val port = FakePort(ids).apply { answers += Triple(100uL, false, listOf(1)) }
        val outcome = ResetFilterWatcher(port, store, "acct", { 6_000_000L }, { logs += it }).pass()
        assertEquals(ResetFilterPassOutcome.CAUGHT_UP, outcome)
        assertEquals(listOf<ULong?>(null), port.fetched)
        assertEquals(listOf(1), port.checked)
        assertEquals(100uL, store.get("acct")?.period)
    }

    @Test
    fun `a held head is fetched from and passed to the verify, more periods read on`() = runTest {
        val store = ResetFilterHeadStore(MapStorage())
        store.put("acct", ResetFilterHead(90uL, ByteArray(32)))
        val port = FakePort(ids, ResetFilterFetch.Since(90uL)).apply {
            answers += Triple(95uL, true, listOf(0))
            answers += Triple(99uL, false, listOf(0, 2))
        }
        val outcome = ResetFilterWatcher(port, store, "acct", { 6_000_000L }, { logs += it }).pass()
        assertEquals(ResetFilterPassOutcome.CAUGHT_UP, outcome)
        assertEquals(listOf<ULong?>(90uL, 95uL), port.fetched)
        assertEquals(listOf(90uL, 95uL), port.verifiedWith.map { it?.period })
        // Each person once per pass.
        assertEquals(listOf(0, 2), port.checked)
        assertEquals(99uL, store.get("acct")?.period)
    }

    @Test
    fun `a refusal keeps the held head, checks nobody, and logs only the code`() = runTest {
        val store = ResetFilterHeadStore(MapStorage())
        store.put("acct", ResetFilterHead(90uL, ByteArray(32)))
        val port = FakePort(ids, ResetFilterFetch.Since(90uL)).apply { answers += "forkedChain" }
        val outcome = ResetFilterWatcher(port, store, "acct", { 6_000_000L }, { logs += it }).pass()
        assertEquals(ResetFilterPassOutcome.FAILED, outcome)
        assertEquals(90uL, store.get("acct")?.period)
        assertTrue(port.checked.isEmpty())
        assertEquals(1, logs.size)
        assertTrue(logs[0].contains("forkedChain"))
        assertTrue(!logs[0].contains("acct"))
    }

    @Test
    fun `away longer than the filters cover checks everyone once, then starts at the head`() = runTest {
        val store = ResetFilterHeadStore(MapStorage())
        store.put("acct", ResetFilterHead(1uL, ByteArray(32)))
        val port = FakePort(ids, ResetFilterFetch.CheckContactsOnce).apply { answers += Triple(500uL, false, listOf(1)) }
        val outcome = ResetFilterWatcher(port, store, "acct", { 6_000_000L }, { logs += it }).pass()
        assertEquals(ResetFilterPassOutcome.CHECKED_ALL, outcome)
        assertEquals(listOf(0, 1, 2), port.checked)
        // The head is taken fresh: no held head is passed to the verify.
        assertEquals(listOf<ResetFilterHead?>(null), port.verifiedWith)
        assertEquals(listOf<ULong?>(null), port.fetched)
        assertEquals(500uL, store.get("acct")?.period)
    }

    @Test
    fun `a pass reads at most the bounded number of batches`() = runTest {
        val store = ResetFilterHeadStore(MapStorage())
        val port = FakePort(ids).apply {
            repeat(ResetFilterWatcher.MAX_ROUNDS) { i -> answers += Triple((10 + i).toULong(), true, emptyList<Int>()) }
        }
        val outcome = ResetFilterWatcher(port, store, "acct", { 6_000_000L }, { logs += it }).pass()
        assertEquals(ResetFilterPassOutcome.PARTIAL, outcome)
        assertEquals(ResetFilterWatcher.MAX_ROUNDS, port.fetched.size)
    }

    @Test
    fun `the head store reads back what it wrote and refuses a damaged row`() {
        val storage = MapStorage()
        val store = ResetFilterHeadStore(storage)
        val head = ResetFilterHead(7uL, ByteArray(32) { 9 })
        store.put("a", head)
        assertEquals(head, store.get("a"))
        assertNull(store.get("b"))
        storage.rows[ResetFilterHeadStore.KEY_PREFIX + "c"] = "7|AAAA"
        assertNull(store.get("c"))
    }

    @Test
    fun `the people tested are the pinned and contact accounts once, never this account`() {
        val enc = java.util.Base64.getEncoder()
        val own = ByteArray(16) { 7 }
        val people = resetFilterPeople(
            ownAccountIdB64 = enc.encodeToString(own),
            pinnedB64 = listOf(enc.encodeToString(ids[0]), enc.encodeToString(own), "not base64!", enc.encodeToString(ByteArray(5))),
            contactIds = listOf(ids[0], ids[1]),
        )
        assertEquals(listOf(enc.encodeToString(ids[0]), enc.encodeToString(ids[1])), people.map { enc.encodeToString(it) })
    }
}
