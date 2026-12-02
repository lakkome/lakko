// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.channels

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import me.lakko.app.anon.FakeAnonTokenSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Fix 2026-11-29 (F5) — a private-channel subscribe whose first answer is a
 * token refusal is sent again with another token AND a fresh invite proof:
 * the service spent the first proof's nonce before it read the token, so a
 * re-sent proof was refused as a replay (`401 invite-proof-required`).
 */
class ChannelInviteProofRetryTest {
    @Test
    fun `the token retry carries a different invite proof`() = runTest {
        val proofs = ArrayList<String?>()
        val tokens = ArrayList<String?>()
        var index = 0
        val replies = listOf(
            HttpStatusCode.Unauthorized to """{"error":"anon-token-spent"}""",
            HttpStatusCode.Created to """{"subscriber_id":"abc"}""",
        )
        val engine = MockEngine { request ->
            proofs += request.headers[PROOF_HEADER]
            tokens += request.headers["x-lakko-anon-token"]
            val (status, body) = replies[index++]
            respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        var signed = 0
        val id = ChannelsClient(
            baseUrl = "https://test.invalid/native/channels",
            engine = engine,
            anonTokens = FakeAnonTokenSource(),
        ).use { client ->
            client.subscribeWithInvite("00".repeat(16), "ab".repeat(32), byteArrayOf(1, 2), PROOF_HEADER) {
                signed += 1
                "proof-$signed-nonce-$signed"
            }
        }
        assertEquals("abc", id)
        assertEquals(2, signed)
        assertEquals(2, proofs.size)
        assertNotEquals(proofs[0], proofs[1])
        assertNotEquals(tokens[0], tokens[1])
    }

    private companion object {
        const val PROOF_HEADER = "x-test-invite-proof"
    }
}
