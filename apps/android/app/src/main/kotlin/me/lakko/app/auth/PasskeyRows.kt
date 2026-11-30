// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.auth

import android.content.pm.PackageManager
import android.os.Build

/**
 * `docs/ux/identity-recovery.md` section 19.1a, "The passkey row is named by
 * what unlocks this device" (2026-11-30): on the protect step the single
 * `Create a passkey` row becomes one row per way this phone is unlocked.
 * Every row runs the same passkey creation; the system decides how it
 * confirms the person.
 */
public enum class PasskeyRowKind(
    /** Catalog key of the row title. */
    public val titleKey: String,
    /** Catalog key of the line under it. */
    public val bodyKey: String,
) {
    FINGERPRINT("protect.passkey.fingerprint.title", "protect.passkey.fingerprint.body"),
    FACE_UNLOCK("protect.passkey.face_unlock.title", "protect.passkey.face_unlock.body"),
    SCREEN_LOCK("protect.passkey.screen_lock.title", "protect.passkey.screen_lock.body"),
}

/**
 * The passkey rows of the step, in the order drawn. None where no passkey
 * can be made on this device ([passkeysSupported] false, as `Create a
 * passkey` before); `Fingerprint` then `Face unlock` where the phone has
 * them (both when it has both); `Screen lock` where it has neither.
 */
public fun passkeyRows(
    passkeysSupported: Boolean,
    hasFingerprint: Boolean,
    hasFace: Boolean,
): List<PasskeyRowKind> {
    if (!passkeysSupported) return emptyList()
    val sensors = listOfNotNull(
        PasskeyRowKind.FINGERPRINT.takeIf { hasFingerprint },
        PasskeyRowKind.FACE_UNLOCK.takeIf { hasFace },
    )
    return sensors.ifEmpty { listOf(PasskeyRowKind.SCREEN_LOCK) }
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
