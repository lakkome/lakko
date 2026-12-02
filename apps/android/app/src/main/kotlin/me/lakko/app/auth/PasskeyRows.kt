// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.auth

import android.content.pm.PackageManager
import android.os.Build

/**
 * `docs/ux/identity-recovery.md` section 19.1a, "Rows replaced the same day"
 * (2026-11-30): on the protect step the single `Create a passkey` row
 * becomes the biometric rows this phone reports, then always `Passkey`
 * ("Keep a key in your password manager."). Every row runs the same passkey
 * creation; in the system sheet the person picks the password manager and
 * the system decides how it confirms them.
 */
public enum class PasskeyRowKind(
    /** Catalog key of the row title. */
    public val titleKey: String,
    /** Catalog key of the line under it. */
    public val bodyKey: String,
    /** Catalog key of the password screen's line ("Enter your password to
     *  turn on fingerprint."), shown only without a live fresh-auth proof. */
    public val passwordKey: String,
) {
    FINGERPRINT(
        "protect.passkey.fingerprint.title",
        "protect.passkey.fingerprint.body",
        "protect.passkey.fingerprint.password",
    ),
    FACE_UNLOCK(
        "protect.passkey.face_unlock.title",
        "protect.passkey.face_unlock.body",
        "protect.passkey.face_unlock.password",
    ),
    PASSKEY(
        "protect.passkey.manager.title",
        "protect.passkey.manager.body",
        "protect.passkey.manager.password",
    ),
}

/**
 * The passkey rows of the step, in the order drawn. None where no passkey
 * can be made on this device ([passkeysSupported] false, as `Create a
 * passkey` before); otherwise `Fingerprint` then `Face unlock` where the
 * phone has them, then always `Passkey` (alone when it has neither).
 */
public fun passkeyRows(
    passkeysSupported: Boolean,
    hasFingerprint: Boolean,
    hasFace: Boolean,
): List<PasskeyRowKind> {
    if (!passkeysSupported) return emptyList()
    return listOfNotNull(
        PasskeyRowKind.FINGERPRINT.takeIf { hasFingerprint },
        PasskeyRowKind.FACE_UNLOCK.takeIf { hasFace },
        PasskeyRowKind.PASSKEY,
    )
}

/** What unlocks this phone, as the device declares its hardware. */
public data class UnlockSensors(val fingerprint: Boolean, val face: Boolean)

/**
 * The sensors this phone declares: `FEATURE_FINGERPRINT`, and
 * `FEATURE_FACE` (Android 10 and later; there is no declaration before it).
 */
public fun unlockSensors(packageManager: PackageManager): UnlockSensors = UnlockSensors(
    fingerprint = packageManager.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT),
    face = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
        packageManager.hasSystemFeature(PackageManager.FEATURE_FACE),
)

/** What tapping a passkey row does ("Tapping a row", 19.1a, 2026-11-30). */
public enum class PasskeyRowTap {
    /** The system sheet opens at once; no screen in between. */
    SHEET,

    /** The password screen first, titled by the row: the session holds no
     *  live fresh-auth proof (a sign-up or a password sign-in in the last
     *  ten minutes holds one). */
    PASSWORD,
}

public fun passkeyRowTap(freshProofLive: Boolean): PasskeyRowTap =
    if (freshProofLive) PasskeyRowTap.SHEET else PasskeyRowTap.PASSWORD

/** How one passkey creation from a row ended. */
public enum class PasskeyRowOutcome {
    /** The passkey exists: the rows are marked done, no line. */
    ADDED,

    /** The passkey exists (the rows are done) but storing its keys failed:
     *  it signs in, it does not bring the keys back yet. Said under the row. */
    NO_KEYS,

    /** The person closed the system sheet. */
    CANCELLED,

    /** The proof ran out between the tap and the server's answer. */
    PROOF_REFUSED,

    /** This device already holds a passkey for the account. */
    ALREADY_EXISTS,

    /** Anything else; nothing was added. */
    FAILED,
}

/** What the step does after [outcome]. */
public sealed interface PasskeyRowAfter {
    /** Back on the step with nothing under the row. */
    public data object Nothing : PasskeyRowAfter

    /** Back on the step with [key] under the tapped row; [error] lines are
     *  drawn in the danger colour, the cancelled line is not (nothing went
     *  wrong). */
    public data class Line(val key: String, val error: Boolean) : PasskeyRowAfter

    /** The password screen of the tapped row: the proof is needed now. */
    public data object AskPassword : PasskeyRowAfter
}

public fun passkeyRowAfter(outcome: PasskeyRowOutcome): PasskeyRowAfter = when (outcome) {
    PasskeyRowOutcome.ADDED -> PasskeyRowAfter.Nothing
    // Not an error: the row is done and the passkey signs in.
    PasskeyRowOutcome.NO_KEYS -> PasskeyRowAfter.Line("protect.passkey.no_keys", error = false)
    // "Not turned on. Try again or choose another way."
    PasskeyRowOutcome.CANCELLED -> PasskeyRowAfter.Line("protect.passkey.cancelled", error = false)
    PasskeyRowOutcome.PROOF_REFUSED -> PasskeyRowAfter.AskPassword
    // Neither line says "passkey" (19.1a, "Tapping a row").
    PasskeyRowOutcome.ALREADY_EXISTS -> PasskeyRowAfter.Line("protect.passkey.already", error = true)
    PasskeyRowOutcome.FAILED -> PasskeyRowAfter.Line("protect.passkey.failed", error = true)
}

/**
 * The outcome of a creation that threw: once the passkey was [made], an
 * exception after it (while storing its keys, a second system sheet closed
 * included) means the passkey exists without its keys, so [NO_KEYS]; before
 * it, [thrown] stands.
 */
public fun passkeyRowOutcomeAfterThrow(made: Boolean, thrown: PasskeyRowOutcome): PasskeyRowOutcome =
    if (made) PasskeyRowOutcome.NO_KEYS else thrown

/**
 * How a creation that made the passkey ended, from how storing its keys
 * ended. Stored, or a provider that gives no secret to store them under
 * (it signs in only, by design, and Settings > Passkeys says so): added.
 * Any other end left keys the passkey should hold unstored: [NO_KEYS].
 */
public fun passkeyRowOutcomeOf(keys: me.lakko.app.webauthn.PasskeyKeysStoreEnd): PasskeyRowOutcome = when (keys) {
    me.lakko.app.webauthn.PasskeyKeysStoreEnd.Stored,
    me.lakko.app.webauthn.PasskeyKeysStoreEnd.NoPrf,
    -> PasskeyRowOutcome.ADDED
    me.lakko.app.webauthn.PasskeyKeysStoreEnd.PhraseNeeded,
    me.lakko.app.webauthn.PasskeyKeysStoreEnd.PhraseInvalid,
    me.lakko.app.webauthn.PasskeyKeysStoreEnd.PhraseMismatch,
    me.lakko.app.webauthn.PasskeyKeysStoreEnd.OtherPasskey,
    me.lakko.app.webauthn.PasskeyKeysStoreEnd.Cancelled,
    me.lakko.app.webauthn.PasskeyKeysStoreEnd.Unavailable,
    me.lakko.app.webauthn.PasskeyKeysStoreEnd.Network,
    me.lakko.app.webauthn.PasskeyKeysStoreEnd.Failed,
    -> PasskeyRowOutcome.NO_KEYS
}
