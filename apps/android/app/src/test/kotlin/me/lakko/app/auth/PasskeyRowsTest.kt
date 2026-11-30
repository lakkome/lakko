// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.auth

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * UX 19.1a, "The passkey row is named by what unlocks this device"
 * (2026-11-30): which passkey rows the protect step shows on Android.
 */
class PasskeyRowsTest {

    @Test
    fun `a phone with a fingerprint sensor shows Fingerprint`() {
        assertEquals(
            listOf(PasskeyRowKind.FINGERPRINT),
            passkeyRows(passkeysSupported = true, hasFingerprint = true, hasFace = false),
        )
    }

    @Test
    fun `a phone with face unlock shows Face unlock`() {
        assertEquals(
            listOf(PasskeyRowKind.FACE_UNLOCK),
            passkeyRows(passkeysSupported = true, hasFingerprint = false, hasFace = true),
        )
    }

    @Test
    fun `a phone with both shows both, Fingerprint first`() {
        assertEquals(
            listOf(PasskeyRowKind.FINGERPRINT, PasskeyRowKind.FACE_UNLOCK),
            passkeyRows(passkeysSupported = true, hasFingerprint = true, hasFace = true),
        )
    }

    @Test
    fun `a phone with neither shows Screen lock`() {
        assertEquals(
            listOf(PasskeyRowKind.SCREEN_LOCK),
            passkeyRows(passkeysSupported = true, hasFingerprint = false, hasFace = false),
        )
    }

    @Test
    fun `no row where no passkey can be made, whatever the sensors`() {
        for (fingerprint in listOf(false, true)) {
            for (face in listOf(false, true)) {
                assertEquals(
                    emptyList<PasskeyRowKind>(),
                    passkeyRows(passkeysSupported = false, hasFingerprint = fingerprint, hasFace = face),
                )
            }
        }
    }

    @Test
    fun `each row names its own catalog keys`() {
        assertEquals("protect.passkey.fingerprint.title", PasskeyRowKind.FINGERPRINT.titleKey)
        assertEquals("protect.passkey.fingerprint.body", PasskeyRowKind.FINGERPRINT.bodyKey)
        assertEquals("protect.passkey.face_unlock.title", PasskeyRowKind.FACE_UNLOCK.titleKey)
        assertEquals("protect.passkey.face_unlock.body", PasskeyRowKind.FACE_UNLOCK.bodyKey)
        assertEquals("protect.passkey.screen_lock.title", PasskeyRowKind.SCREEN_LOCK.titleKey)
        assertEquals("protect.passkey.screen_lock.body", PasskeyRowKind.SCREEN_LOCK.bodyKey)
    }
}
