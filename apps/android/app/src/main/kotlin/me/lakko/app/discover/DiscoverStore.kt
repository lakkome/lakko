// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.discover

import android.content.Context
import me.lakko.app.feed.FeedSealedStore

/**
 * Discover's per-account row on disk (ADR-0059, docs/ux/feed.md section 6),
 * sealed under the feed's Keystore-resident AES-256-GCM key in
 * `noBackupFilesDir`, like the feed's own state:
 *
 * ```text
 *   noBackupFilesDir/lakko-feed/
 *     discover-prefs/<accountIdB64>.bin    DiscoverPrefs (picked topics, decoys, cache)
 * ```
 *
 * Mirror of the web `lakko-discover` IndexedDB row. Deleted by forget-device.
 * Best-effort: a read failure reads as empty.
 */
public object DiscoverStore {
    private const val PREFS_DIR = "discover-prefs"

    public fun loadPrefs(context: Context, accountIdB64: String): DiscoverPrefs =
        decodeDiscoverPrefs(FeedSealedStore.read(context, PREFS_DIR, accountIdB64))

    public fun savePrefs(context: Context, accountIdB64: String, prefs: DiscoverPrefs): Boolean =
        FeedSealedStore.write(context, PREFS_DIR, accountIdB64, encodeDiscoverPrefs(prefs))

    /** Forget device: the account's row. */
    public fun deleteAccount(context: Context, accountIdB64: String) {
        FeedSealedStore.delete(context, PREFS_DIR, accountIdB64)
    }
}
