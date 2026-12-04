// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.push

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import uniffi.lakko_ffi_uniffi.FfiPushProvider

/**
 * ADR-0078 section 3 — the device-side state of the sealed subscriptions:
 * the FCM token kept on the device (a change is what re-sends every
 * subscription), and the subscription ids a wipe hands to the sign-out's
 * unsubscribe.
 */
@RunWith(RobolectricTestRunner::class)
class PushDeviceTokensTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
    }

    /** Plain preferences stand in for the Keystore-backed file, which the
     *  host JVM cannot open. */
    private fun tokens(): PushDeviceTokens {
        val prefs = context.getSharedPreferences("push-device-tokens-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        return PushDeviceTokens { prefs }
    }

    @Test
    fun `only a changed token is a change`() {
        val tokens = tokens()
        assertTrue(tokens.setFcm("fcm-1"))
        assertFalse("the same token again is not a change", tokens.setFcm("fcm-1"))
        assertTrue(tokens.setFcm("fcm-2"))
        assertEquals("fcm-2", tokens.fcm)
    }

    @Test
    fun `an empty or over-long token is never stored`() {
        val tokens = tokens()
        tokens.setFcm("")
        assertNull(tokens.fcm)
        tokens.setFcm("x".repeat(PushDeviceTokens.MAX_TOKEN_BYTES + 1))
        assertNull(tokens.fcm)
        assertTrue(tokens.entries().isEmpty(), "no token, nothing to subscribe")
    }

    @Test
    fun `the token rides a subscription under the FCM provider`() {
        val tokens = tokens()
        tokens.setFcm("fcm-1")
        val entries = tokens.entries()
        assertEquals(1, entries.size)
        assertEquals(FfiPushProvider.FCM, entries.single().provider)
        assertTrue(entries.single().token.contentEquals("fcm-1".toByteArray()))
        tokens.clear()
        assertNull(tokens.fcm)
    }

    private fun owed(): PendingPushUnsubscribes {
        context.getSharedPreferences("me.lakko.push-sub.pending-unsubscribe.v1", Context.MODE_PRIVATE)
            .edit().clear().commit()
        return PendingPushUnsubscribes(context)
    }

    private fun hexes(ids: List<ByteArray>): List<String> = ids.map(PushClient::pseudonymHex)

    @Test
    fun `stashed subscription ids are kept once each, oldest first`() {
        val owed = owed()
        val a = ByteArray(16) { 1 }
        val b = ByteArray(16) { 2 }
        owed.stash(listOf(b), nowMs = 2)
        owed.stash(listOf(a, b), nowMs = 1)
        owed.stashHex(listOf("not hex"), nowMs = 3)
        // b was owed first (t=2) and kept its time; a arrived at t=1.
        assertEquals(hexes(listOf(a, b)), hexes(owed.all()))
    }

    @Test
    fun `the owed list survives the account wipe`() {
        val owed = owed()
        val routes = PushRouteStore(context)
        val account = "QUFBQUFBQUFBQUFBQUFBQQ=="
        val sub = routes.ensureSubscriptionId(account, "1".repeat(64))
        me.lakko.app.account.AccountLocalWipe.wipeAccountLocalData(context, account)
        assertTrue(routes.subscriptionIds(account).isEmpty(), "the route rows went")
        assertEquals(hexes(listOf(sub)), hexes(owed.all()))
    }

    @Test
    fun `the owed list is bounded and drops the oldest`() {
        val owed = owed()
        for (n in 0 until PendingPushUnsubscribes.LIMIT + 2) {
            val id = ByteArray(16).also { it[14] = (n shr 8).toByte(); it[15] = n.toByte() }
            owed.stash(listOf(id), nowMs = 1_000L + n)
        }
        val all = owed.all()
        assertEquals(PendingPushUnsubscribes.LIMIT, all.size)
        assertEquals(2.toByte(), all.first()[15])
    }

    @Test
    fun `a retry keeps what failed and drops what push-gw answered`() = kotlinx.coroutines.runBlocking {
        val owed = owed()
        val a = ByteArray(16) { 1 }
        val b = ByteArray(16) { 2 }
        val c = ByteArray(16) { 3 }
        owed.stash(listOf(a, b, c), nowMs = 1)
        val sent = mutableListOf<String>()
        PendingPushUnsubscribes.retry(
            owed.all(), owed, heldBySignedIn = setOf(PushClient.pseudonymHex(c)),
        ) { id ->
            sent += PushClient.pseudonymHex(id)
            if (id.contentEquals(b)) throw java.io.IOException("offline")
        }
        assertEquals(hexes(listOf(a, b)), sent)
        assertEquals(hexes(listOf(b)), hexes(owed.all()))
        PendingPushUnsubscribes.retry(owed.all(), owed, heldBySignedIn = emptySet()) { }
        assertTrue(owed.all().isEmpty(), "the next run sends the rest")
    }

    @Test
    fun `a wake for a subscription the signed-in account does not hold is foreign`() {
        val mine = "a".repeat(32)
        val theirs = "b".repeat(32)
        val binding = PushWakeBinding("QUFBQUFBQUFBQUFBQUFBQQ==")
        val held = { _: String -> listOf(mine) }
        assertNull(foreignSubscriptionHex(mine, binding, held))
        assertEquals(theirs, foreignSubscriptionHex(theirs.uppercase(), binding, held))
        assertEquals("no account signed in", mine, foreignSubscriptionHex(mine, null, held))
        assertNull("a malformed s names nothing", foreignSubscriptionHex("zz", null, held))
        assertNull(foreignSubscriptionHex(null, binding, held))
    }

    @Test
    fun `a pinned wake key is used and a malformed pin is ignored`() {
        val key = ByteArray(32) { 7 }
        val pin = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(key)
        assertTrue(key.contentEquals(PushWakeKey.pinned(pin)))
        assertNull(PushWakeKey.pinned(""))
        assertNull(PushWakeKey.pinned("not base64 !"))
        assertNull(PushWakeKey.pinned(java.util.Base64.getUrlEncoder().encodeToString(ByteArray(16))))
    }

    private fun assertTrue(condition: Boolean, message: String) = assertTrue(message, condition)
}
