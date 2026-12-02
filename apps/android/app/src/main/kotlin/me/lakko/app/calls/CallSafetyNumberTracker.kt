// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.calls

import uniffi.lakko_ffi_uniffi.callSafetyNumber

/**
 * The call safety number the encryption chip shows, and the seed it was
 * derived from (`docs/ux/calls.md` section 5). Both follow every rekey
 * (ADR-0029): a number of a seed the call has left would vouch for a key no
 * longer in use and disagree with anyone who joined after the rekey.
 *
 * [derive] is `callSafetyNumber(seed)` in production; a failure is `null`,
 * and the chip then shows no number rather than a wrong one. Called on the
 * session scope only (the adapter's state callback and its `rekey`), like
 * the rest of [SfuCallUi]'s per-call state.
 */
public class CallSafetyNumberTracker(
    seed: ByteArray?,
    private val derive: (ByteArray) -> String? = ::deriveCallSafetyNumber,
) {
    private var seed: ByteArray? = seed?.copyOf()

    /** The number the chip shows for the current seed. */
    public var number: String? = seed?.let(::safeDerive)
        private set

    /**
     * The call moved to [newSeed]. Publishes the new number to [ui] at once
     * when [connected] (before that, the connected transition publishes the
     * number held then). An unchanged seed changes nothing.
     */
    public fun rekey(newSeed: ByteArray, connected: Boolean, ui: CallUiState) {
        val held = seed
        if (held != null && held.contentEquals(newSeed)) return
        seed = newSeed.copyOf()
        number = safeDerive(newSeed)
        if (connected) publish(ui)
    }

    /** The chip: armed, with the current number. */
    public fun publish(ui: CallUiState) {
        ui.setE2ee(CallUiState.E2eeState(active = true, shortFingerprint = number))
    }

    private fun safeDerive(seed: ByteArray): String? =
        try {
            derive(seed)
        } catch (e: Exception) {
            null
        }
}

/** The core's call safety number of [seed]; display-only, `null` on failure. */
private fun deriveCallSafetyNumber(seed: ByteArray): String? =
    try {
        callSafetyNumber(seed)
    } catch (e: Exception) {
        null
    }
