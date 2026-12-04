// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.push

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import uniffi.lakko_ffi_uniffi.FfiPushProvider
import uniffi.lakko_ffi_uniffi.FfiPushTokenEntry

/**
 * This device's FCM token (ADR-0078 section 3).
 *
 * Before ADR-0078 the device registered its token once at push-gw under a
 * random device pseudonym and subscribed that pseudonym to every group, so
 * push-gw held the devices x groups graph. Now push-gw holds no pseudonym and
 * no token in the clear: every group subscription carries this device's token
 * sealed under that group's unlock key ([GroupPushRouting] via
 * [NativePushRoutingPorts]). So the token is kept here, on the device, and
 * sealed afresh into each subscription; when it changes, every subscription
 * of the signed-in account is sent again ([PushSubscriber.tokensChanged]).
 *
 * Device state, not account state. `EncryptedSharedPreferences` named
 * `"lakko-push"` (the file the retired device pseudonym lived in), value
 * encrypted under a Keystore master key. Cleared at Log out and Forget device
 * after the account's subscriptions were removed.
 */
public class PushDeviceTokens(private val prefsProvider: () -> SharedPreferences) {

    public constructor(context: Context) : this({ openPrefs(context) })

    /** The FCM token, or `null`. */
    public val fcm: String?
        get() = runCatching { prefsProvider().getString(KEY_FCM, null) }.getOrNull()
            ?.takeIf { it.isNotEmpty() && it.toByteArray(Charsets.UTF_8).size <= MAX_TOKEN_BYTES }

    /** Store the FCM token. Returns whether it changed. An empty or over-long
     *  token is not stored (it clears the slot). */
    public fun setFcm(token: String?): Boolean {
        val next = token?.takeIf { it.isNotEmpty() && it.toByteArray(Charsets.UTF_8).size <= MAX_TOKEN_BYTES }
        val before = fcm
        runCatching {
            val edit = prefsProvider().edit()
            if (next != null) edit.putString(KEY_FCM, next) else edit.remove(KEY_FCM)
            edit.commit()
        }
        return before != next
    }

    /** The entries a sealed subscription carries; empty when this device has
     *  no token (push off): then nothing is subscribed. */
    public fun entries(): List<FfiPushTokenEntry> =
        fcm?.let { listOf(FfiPushTokenEntry(FfiPushProvider.FCM, it.toByteArray(Charsets.UTF_8))) }
            ?: emptyList()

    /** Forget the token. */
    public fun clear() {
        runCatching { prefsProvider().edit().remove(KEY_FCM).commit() }
    }

    public companion object {
        private const val PREFS_NAME = "lakko-push"
        private const val KEY_FCM = "fcm-token-v1"

        /** Longest token a subscription carries (mirror of `MAX_PUSH_TOKEN_LEN`). */
        public const val MAX_TOKEN_BYTES: Int = 2048

        private fun openPrefs(context: Context): SharedPreferences {
            val master = MasterKey.Builder(context.applicationContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            return EncryptedSharedPreferences.create(
                context.applicationContext,
                PREFS_NAME,
                master,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }
    }
}

/**
 * push-gw subscription ids this device owes an unsubscribe (ADR-0078;
 * 2026-12-04).
 *
 * Device-level, not any account's: its own preferences file, which no account
 * wipe clears, so an id survives sign-out, Forget device, account deletion and
 * a key-reset wipe, and the next sign-in of ANY account on this device sends
 * it. Written by those wipes (the ids of the account's route rows, before the
 * rows go), by an account switch, by a rotation whose old-id removal failed
 * and by [LakkoMessagingService] for a wake whose subscription the signed-in
 * account does not hold ([foreignSubscriptionHex]). An id leaves only when
 * push-gw answered ([retry]); a failure keeps it for the next run.
 *
 * One key per id (`<hex>` -> the time it was owed, Unix ms), at most [LIMIT]
 * ids (chosen), the oldest dropped past it. Plain app [SharedPreferences]: an
 * id names a push-gw row and nothing else.
 */
public class PendingPushUnsubscribes(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Record [ids] as owed. */
    public fun stash(ids: List<ByteArray>, nowMs: Long = System.currentTimeMillis()) {
        stashHex(ids.map(PushClient::pseudonymHex), nowMs)
    }

    /** Record the ids given as hex; a malformed one is ignored. */
    @Synchronized
    public fun stashHex(hexes: List<String>, nowMs: Long = System.currentTimeMillis()) {
        val editor = prefs.edit()
        var wrote = false
        for (hex in hexes) {
            val normal = normalizeSubscriptionIdHex(hex) ?: continue
            if (prefs.contains(normal)) continue
            editor.putLong(normal, nowMs)
            wrote = true
        }
        if (!wrote) return
        editor.commit()
        val all = entries()
        if (all.size > LIMIT) {
            val trim = prefs.edit()
            for ((hex, _) in all.take(all.size - LIMIT)) trim.remove(hex)
            trim.commit()
        }
    }

    /** Every owed id, oldest first. */
    public fun all(): List<ByteArray> = entries().map { (hex, _) -> hexBytes(hex) }

    /** push-gw answered the unsubscribe of [id]: it is no longer owed. */
    @Synchronized
    public fun remove(id: ByteArray) {
        prefs.edit().remove(PushClient.pseudonymHex(id)).commit()
    }

    private fun entries(): List<Pair<String, Long>> =
        prefs.all.mapNotNull { (key, value) ->
            val hex = normalizeSubscriptionIdHex(key) ?: return@mapNotNull null
            hex to ((value as? Long) ?: 0L)
        }.sortedWith(compareBy({ it.second }, { it.first }))

    public companion object {
        private const val PREFS_NAME = "me.lakko.push-sub.pending-unsubscribe.v1"

        /** Chosen, not measured: far above what one device accumulates. */
        public const val LIMIT: Int = 256

        private fun hexBytes(hex: String): ByteArray =
            ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

        /**
         * Send the unsubscribe of each of [ids], one after another. Each id is
         * owed before it is tried and leaves the list only when [unsubscribe]
         * returned (push-gw answered, whether or not it still had the row); a
         * failure keeps it. An id the signed-in account holds now
         * ([heldBySignedIn], hex) is never sent: it leaves the list unsent.
         */
        public suspend fun retry(
            ids: List<ByteArray>,
            owed: PendingPushUnsubscribes,
            heldBySignedIn: Set<String>,
            unsubscribe: suspend (ByteArray) -> Unit,
        ) {
            val seen = HashSet<String>()
            for (id in ids) {
                val hex = PushClient.pseudonymHex(id)
                if (!seen.add(hex)) continue
                if (hex in heldBySignedIn) {
                    owed.remove(id)
                    continue
                }
                owed.stash(listOf(id))
                try {
                    unsubscribe(id)
                    owed.remove(id)
                } catch (cause: kotlinx.coroutines.CancellationException) {
                    throw cause
                } catch (cause: Throwable) {
                    android.util.Log.w(PushSubscriber.TAG, "push unsubscribe failed; kept for the next run")
                }
            }
        }
    }
}
