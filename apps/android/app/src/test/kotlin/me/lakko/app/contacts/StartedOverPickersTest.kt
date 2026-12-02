// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.contacts

import me.lakko.app.chat.AddCandidateContact
import me.lakko.app.chat.addContactRows
import me.lakko.app.ui.channels.channelInviteCandidates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * UX identity-recovery 16.11 (extended 2026-11-28): the row of an account that
 * started over is offered in no people picker; the person's new account is.
 */
class StartedOverPickersTest {

    private val enc = java.util.Base64.getEncoder()
    private val oldKey = ByteArray(32) { 1 }
    private val newKey = ByteArray(32) { 2 }
    private val otherKey = ByteArray(32) { 3 }
    private val oldB64 = enc.encodeToString(oldKey)
    private val newB64 = enc.encodeToString(newKey)
    private val otherB64 = enc.encodeToString(otherKey)
    private val account = ByteArray(16) { 9 }
    private val startedOver = setOf(oldB64)

    private fun contact(key: ByteArray, id: Long): AcceptedContact = AcceptedContact(
        request = IncomingContactRequest(
            messageId = id,
            fromPubkey = key,
            fromAccountId = account,
            fromPseudonym = ByteArray(32),
            validAfterMs = 0u,
            intro = null,
            createdAt = "2026-11-28T10:00:00Z",
        ),
    )

    private val accepted = listOf(contact(oldKey, 1), contact(newKey, 2), contact(otherKey, 3))

    private fun keys(list: List<AcceptedContact>): List<String> = list.map { enc.encodeToString(it.request.fromPubkey) }

    @Test
    fun `the predicate offers everyone but an account that started over`() {
        assertFalse(offeredInPickers(oldB64, startedOver))
        assertTrue(offeredInPickers(newB64, startedOver))
        assertTrue(offeredInPickers(oldB64, emptySet()))
        assertEquals(listOf(newB64, otherB64), keys(pickableContacts(accepted, startedOver)))
        assertEquals(accepted, pickableContacts(accepted, emptySet()))
        // Its closed one-to-one is no forward or invite target.
        assertFalse(conversationOfferedAsTarget(peerStartedOver = true))
        assertTrue(conversationOfferedAsTarget(peerStartedOver = false))
    }

    @Test
    fun `the channel invite picker leaves out the old row and keeps the new account`() {
        assertEquals(listOf(newB64, otherB64), keys(channelInviteCandidates(accepted, emptySet(), startedOver)))
        // A person already in the channel is left out as before.
        val inChannel = setOf(me.lakko.app.reach.reachHex(otherKey).lowercase())
        assertEquals(listOf(newB64), keys(channelInviteCandidates(accepted, inChannel, startedOver)))
    }

    @Test
    fun `the add members picker leaves out the old row and keeps the new account`() {
        val candidates = listOf(oldB64, newB64, otherB64).map {
            AddCandidateContact(keyB64 = it, accountIdB64 = enc.encodeToString(account), name = "Anya Seal", username = "w28a0950")
        }
        val rows = addContactRows(
            candidates,
            memberKeysB64 = emptySet(),
            waitingKeysB64 = emptySet(),
            ownKeyB64 = null,
            query = "",
            normalize = { it.lowercase() },
            startedOverKeysB64 = startedOver,
        )
        assertEquals(listOf(newB64, otherB64), rows.map { it.contact.keyB64 })
        // The search does not bring it back either.
        val searched = addContactRows(
            candidates,
            emptySet(),
            emptySet(),
            null,
            "anya",
            { it.lowercase() },
            startedOverKeysB64 = startedOver,
        )
        assertFalse(searched.any { it.contact.keyB64 == oldB64 })
    }
}
