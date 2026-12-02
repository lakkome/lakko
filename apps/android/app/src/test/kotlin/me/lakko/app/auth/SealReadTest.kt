// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.auth

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Brief 5 (2026-11-28, UX identity-recovery 15.1c, ADR-0101 section 10): a
 * network failure must never turn a sealed reset into an unsealed one. Not
 * read: nothing predicted and the reset refused; read and absent: the
 * unsealed notice; read and present: the sealed line.
 */
class SealReadTest {

    private val password = SealEntryView(SealKindName.PASSWORD, SEAL_TAG_NONE_HEX, "pw")
    private val announcement = SealAnnouncementView(keyGeneration = 1, seq = 3, entries = listOf(password))
    private val candidates = listOf(SealCandidate(password))

    private fun confirmed(prediction: SealPrediction) =
        ResetFactorConfirmed(factor = FactorKind.Email, expiresAtMs = 10_000, prediction = prediction)

    @Test
    fun `not read predicts nothing, keeps the reset disabled and refuses it`() {
        val prediction = predictSealFromRead(SealRead.NotRead, candidates)
        assertEquals(SealPrediction.Unreadable, prediction)
        assertEquals("restore_identity.reset.seal_unreadable", sealPredictionKey(prediction))
        val c = confirmed(prediction)
        assertFalse(resetSealKnown(c))
        assertFalse(resetButtonEnabled(wordMatches = true, confirmed = c, nowMs = 1_000, busy = false))
        // No seal option is chosen for it either: nothing could be signed.
        assertEquals(null, chosenSealOption(prediction, emptyList()))
    }

    @Test
    fun `read and absent is the unsealed notice`() {
        val prediction = predictSealFromRead(SealRead.Read(null), candidates)
        assertTrue(prediction is SealPrediction.Unsealed)
        assertEquals("restore_identity.reset.unsealed", sealPredictionKey(prediction))
        assertTrue(resetButtonEnabled(wordMatches = true, confirmed = confirmed(prediction), nowMs = 1_000, busy = false))
    }

    @Test
    fun `read and present is the sealed line`() {
        val prediction = predictSealFromRead(SealRead.Read(announcement), candidates)
        assertEquals(SealPrediction.Sealed(password, 3), prediction)
        assertEquals("restore_identity.reset.sealed", sealPredictionKey(prediction))
        assertTrue(resetButtonEnabled(wordMatches = true, confirmed = confirmed(prediction), nowMs = 1_000, busy = false))
    }

    @Test
    fun `try again after a failure reads again`() = runTest {
        var calls = 0
        val reader: suspend () -> SealRead = {
            calls += 1
            if (calls == 1) SealRead.NotRead else SealRead.Read(announcement)
        }
        val (_, first) = readSealPrediction(reader, candidates)
        assertEquals(SealPrediction.Unreadable, first)
        val (read, second) = readSealPrediction(reader, candidates)
        assertEquals(2, calls)
        assertTrue(read is SealRead.Read)
        assertEquals(SealPrediction.Sealed(password, 3), second)
    }
}
