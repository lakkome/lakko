// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.calls

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `docs/ux/call-links.md` section 3.1 — the device that leaves a link call
 * last, or the starter ending it for everyone, reports the call's link ids;
 * nobody else does.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LinkCallEndReportTest {

    private val slug = "AbCd_-12"

    private class Harness(val host: LinkCallHost, val port: HostedCallsTest.FakeLinkPort, val reports: MutableList<Set<String>>)

    private fun TestScope.harness(): Harness {
        val port = HostedCallsTest.FakeLinkPort()
        val reports = mutableListOf<Set<String>>()
        val host = LinkCallHost(
            scope = backgroundScope,
            otherOccupant = { null },
            onSlotChanged = { },
            warn = { _, _ -> },
            reportCallEnded = { reports += it },
        )
        host.attach(port)
        runCurrent()
        return Harness(host, port, reports)
    }

    private fun request(owner: Boolean, slug: String?) = LinkCallRequest(
        callId = ByteArray(16) { 0x11 },
        ownerAccountId = ByteArray(16),
        ownerSignatureKey = ByteArray(32),
        mediaVideo = false,
        isOwner = owner,
        slug = slug,
        accountIdentitySeed = ByteArray(64),
        sessionToken = "token",
        accountId = ByteArray(16),
    )

    private fun participant(id: String, local: Boolean) = CallUiState.Participant(
        id = id,
        displayName = id,
        isLocal = local,
        micOn = true,
        camOn = false,
        quality = CallUiState.QualityTier.Good,
        speaking = false,
    )

    @Test
    fun `the rule asks for a live call nobody else is in`() {
        assertTrue(reportsCallEndedOnLeave(live = true, alone = true))
        assertFalse(reportsCallEndedOnLeave(live = true, alone = false))
        assertFalse(reportsCallEndedOnLeave(live = false, alone = true))
    }

    @Test
    fun `leaving a live call alone reports the joined link`() = runTest {
        val h = harness()
        h.host.start(request(owner = false, slug = slug))
        h.port.events!!.onJoined()
        runCurrent()
        h.host.ui.setParticipants(listOf(participant("me", local = true)))
        h.host.leave()
        assertEquals(listOf(setOf(slug)), h.reports)
    }

    @Test
    fun `leaving while someone else is in reports nothing`() = runTest {
        val h = harness()
        h.host.start(request(owner = false, slug = slug))
        h.port.events!!.onJoined()
        runCurrent()
        h.host.ui.setParticipants(listOf(participant("me", local = true), participant("peer-x", local = false)))
        h.host.leave()
        assertTrue(h.reports.isEmpty())
    }

    @Test
    fun `leaving before being admitted reports nothing`() = runTest {
        val h = harness()
        h.host.start(request(owner = false, slug = slug))
        h.host.leave()
        assertTrue(h.reports.isEmpty())
    }

    @Test
    fun `ending for everyone reports even with people still in`() = runTest {
        val h = harness()
        h.host.start(request(owner = true, slug = slug))
        runCurrent()
        h.host.ui.setParticipants(listOf(participant("me", local = true), participant("peer-x", local = false)))
        h.host.endForEveryone()
        runCurrent()
        assertEquals(listOf(setOf(slug)), h.reports)
    }

    @Test
    fun `a call with no link reports nothing, and a sign-out reports nothing`() = runTest {
        val h = harness()
        h.host.start(request(owner = true, slug = null))
        runCurrent()
        h.host.leave()
        h.host.start(request(owner = true, slug = slug))
        runCurrent()
        h.host.reset()
        assertTrue(h.reports.isEmpty())
    }
}
