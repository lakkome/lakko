// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.contacts

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** Fix 2026-11-29 (F5) — the own-link list drops what the ledger calls spent. */
class OwnLinkLedgerCheckTest {
    @Test
    fun `a used-up or gone link leaves the list, an unanswered one stays`() = runTest {
        val answers = mapOf(
            "live" to OwnLinkLedgerState.LIVE,
            "spent" to OwnLinkLedgerState.USED_UP,
            "gone" to OwnLinkLedgerState.GONE,
            "offline" to OwnLinkLedgerState.UNKNOWN,
        )
        val asked = ArrayList<String>()
        val kept = dropSpentOwnLinks(listOf("live", "spent", "gone", "offline"), { it }) {
            asked += it
            answers.getValue(it)
        }
        assertEquals(listOf("live", "offline"), kept)
        assertEquals(listOf("live", "spent", "gone", "offline"), asked)
    }
}
