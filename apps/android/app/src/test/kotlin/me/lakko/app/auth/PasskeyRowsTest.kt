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
    fun `a phone with a fingerprint sensor shows Fingerprint, then Passkey`() {
        assertEquals(
            listOf(PasskeyRowKind.FINGERPRINT, PasskeyRowKind.PASSKEY),
            passkeyRows(passkeysSupported = true, hasFingerprint = true, hasFace = false),
        )
    }

    @Test
    fun `a phone with face unlock shows Face unlock, then Passkey`() {
        assertEquals(
            listOf(PasskeyRowKind.FACE_UNLOCK, PasskeyRowKind.PASSKEY),
            passkeyRows(passkeysSupported = true, hasFingerprint = false, hasFace = true),
        )
    }

    @Test
    fun `a phone with both shows both, Fingerprint first, then Passkey`() {
        assertEquals(
            listOf(PasskeyRowKind.FINGERPRINT, PasskeyRowKind.FACE_UNLOCK, PasskeyRowKind.PASSKEY),
            passkeyRows(passkeysSupported = true, hasFingerprint = true, hasFace = true),
        )
    }

    @Test
    fun `a phone with neither shows Passkey alone`() {
        assertEquals(
            listOf(PasskeyRowKind.PASSKEY),
            passkeyRows(passkeysSupported = true, hasFingerprint = false, hasFace = false),
        )
    }

    @Test
    fun `there is no Screen lock or Your phone row any more`() {
        assertEquals(
            listOf("FINGERPRINT", "FACE_UNLOCK", "PASSKEY"),
            PasskeyRowKind.entries.map { it.name },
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
        assertEquals("protect.passkey.manager.title", PasskeyRowKind.PASSKEY.titleKey)
        assertEquals("protect.passkey.manager.body", PasskeyRowKind.PASSKEY.bodyKey)
        assertEquals("protect.passkey.fingerprint.password", PasskeyRowKind.FINGERPRINT.passwordKey)
        assertEquals("protect.passkey.face_unlock.password", PasskeyRowKind.FACE_UNLOCK.passwordKey)
        assertEquals("protect.passkey.manager.password", PasskeyRowKind.PASSKEY.passwordKey)
    }

    @Test
    fun `a tap opens the system sheet at once while a fresh proof is live`() {
        // Right after sign-up, or a password sign-in in the last ten minutes.
        assertEquals(PasskeyRowTap.SHEET, passkeyRowTap(freshProofLive = true))
    }

    @Test
    fun `a tap asks for the password first only without a live proof`() {
        assertEquals(PasskeyRowTap.PASSWORD, passkeyRowTap(freshProofLive = false))
    }

    @Test
    fun `after the sheet the step says only what the person needs`() {
        assertEquals(PasskeyRowAfter.Nothing, passkeyRowAfter(PasskeyRowOutcome.ADDED))
        // "Not turned on. Try again or choose another way.", no error styling.
        assertEquals(
            PasskeyRowAfter.Line("protect.passkey.cancelled", error = false),
            passkeyRowAfter(PasskeyRowOutcome.CANCELLED),
        )
        // The proof ran out between the tap and the server: the password screen.
        assertEquals(PasskeyRowAfter.AskPassword, passkeyRowAfter(PasskeyRowOutcome.PROOF_REFUSED))
        assertEquals(
            PasskeyRowAfter.Line("protect.passkey.failed", error = true),
            passkeyRowAfter(PasskeyRowOutcome.FAILED),
        )
        assertEquals(
            PasskeyRowAfter.Line("protect.passkey.already", error = true),
            passkeyRowAfter(PasskeyRowOutcome.ALREADY_EXISTS),
        )
        // The passkey was made but its keys were not stored: said, not an error.
        assertEquals(
            PasskeyRowAfter.Line("protect.passkey.no_keys", error = false),
            passkeyRowAfter(PasskeyRowOutcome.NO_KEYS),
        )
    }

    @Test
    fun `anything thrown after the passkey was made tells the missing keys`() {
        // A second system sheet closed while storing the keys, or any other
        // failure after the creation: the passkey exists, its keys do not.
        for (thrown in PasskeyRowOutcome.entries) {
            assertEquals(PasskeyRowOutcome.NO_KEYS, passkeyRowOutcomeAfterThrow(made = true, thrown = thrown))
        }
        // Before it, the failure stands (the first sheet closed, and so on).
        assertEquals(PasskeyRowOutcome.CANCELLED, passkeyRowOutcomeAfterThrow(false, PasskeyRowOutcome.CANCELLED))
        assertEquals(PasskeyRowOutcome.FAILED, passkeyRowOutcomeAfterThrow(false, PasskeyRowOutcome.FAILED))
    }

    @Test
    fun `a passkey whose keys were not stored is told under its row`() {
        assertEquals(PasskeyRowOutcome.ADDED, passkeyRowOutcomeOf(me.lakko.app.webauthn.PasskeyKeysStoreEnd.Stored))
        // A provider with no secret signs in only, by design: no line here.
        assertEquals(PasskeyRowOutcome.ADDED, passkeyRowOutcomeOf(me.lakko.app.webauthn.PasskeyKeysStoreEnd.NoPrf))
        val untold = me.lakko.app.webauthn.PasskeyKeysStoreEnd.entries.filter {
            it != me.lakko.app.webauthn.PasskeyKeysStoreEnd.Stored &&
                it != me.lakko.app.webauthn.PasskeyKeysStoreEnd.NoPrf &&
                passkeyRowOutcomeOf(it) != PasskeyRowOutcome.NO_KEYS
        }
        assertEquals(emptyList<me.lakko.app.webauthn.PasskeyKeysStoreEnd>(), untold)
    }

    @Test
    fun `no line after the sheet says passkey, except the one naming Settings, Passkeys`() {
        val catalog = listOf("src/main/assets/l10n/source.json", "app/src/main/assets/l10n/source.json")
            .map { java.io.File(it) }.first { it.exists() }.readText()
        for (outcome in PasskeyRowOutcome.entries) {
            val line = passkeyRowAfter(outcome) as? PasskeyRowAfter.Line ?: continue
            val at = catalog.indexOf("\"${line.key}\": {")
            assertEquals("missing catalog key ${line.key}", true, at >= 0)
            // Points to the screen by its name, which keeps the word (19.1a).
            if (outcome == PasskeyRowOutcome.NO_KEYS) continue
            val text = Regex("\"text\"\\s*:\\s*\"([^\"]*)\"").find(catalog, at)!!.groupValues[1]
            assertEquals("${line.key} says passkey: $text", false, text.contains("passkey", ignoreCase = true))
        }
    }
}
