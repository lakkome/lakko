// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.contacts

import org.junit.Assert.assertEquals
import org.junit.Test

/** R1 (2026-11-30) — the accounts the reset filter tests: this account's pins only. */
class PinnedAccountsTest {
    @Test
    fun `only this account's v2 pins are listed`() {
        val keys = listOf(
            PeerPinStore.pinKey("me", "A"),
            PeerPinStore.pinKey("me", "B"),
            PeerPinStore.pinKey("other", "C"),
            "pin-v1:D",
            "unrelated",
        )
        assertEquals(listOf("A", "B"), PeerPinStore.pinnedAccountsIn(keys, "me").sorted())
    }
}
