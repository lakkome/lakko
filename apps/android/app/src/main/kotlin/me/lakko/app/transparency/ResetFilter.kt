// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.transparency

import me.lakko.app.auth.MarkerStorage

/*
 * ADR-0078 section 7 (as built 2026-11-30) — the reset filter client (R1 of
 * the "return within 3 minutes" brief).
 *
 * The transparency service closes one filter per minute over the
 * `account_username_hash` of every account whose key was reset in that
 * minute. Every client fetches the same filters (no account named, so the
 * server learns nothing about who is whose contact), verifies them against
 * the operator key and the witness quorum it already pins for the KT log,
 * and tests the hash of every person this device holds a pin for. A hit runs
 * the existing identity check for that person at once (the R.2 path that
 * accepts a sealed reset); a miss is never acted on. Before this the only
 * detection was a per-chat identity re-check every 10 minutes, one directory
 * fetch per person per chat.
 *
 * A verification refusal keeps the held head and the lazy checks (opening a
 * one-to-one, before a send); it is logged with its code only.
 */

/** The head kept from the last verified batch (period, 32-byte chain). */
public data class ResetFilterHead(val period: ULong, val chain: ByteArray) {
    override fun equals(other: Any?): Boolean =
        other is ResetFilterHead && other.period == period && other.chain.contentEquals(chain)

    override fun hashCode(): Int = 31 * period.hashCode() + chain.contentHashCode()

    override fun toString(): String = "ResetFilterHead(period=$period)"
}

/** What to fetch next ([ResetFilterPort.catchUp]). */
public sealed class ResetFilterFetch {
    /** No head held: the newest period alone. */
    public data object StartAtHead : ResetFilterFetch()

    /** From the held period to the newest. */
    public data class Since(val period: ULong) : ResetFilterFetch()

    /** Away longer than the filters cover: check every known person once,
     *  then start at the head. */
    public data object CheckContactsOnce : ResetFilterFetch()
}

/** One verified batch, as the watcher uses it. */
public class VerifiedResetFilter(
    public val head: ResetFilterHead,
    /** More periods wait: ask again with [head]. */
    public val more: Boolean,
    /** Indexes into the hashes passed to [ResetFilterPort.verify] that hit. */
    public val hits: List<Int>,
)

/** The verification refused the batch; [code] is the core's error code. */
public class ResetFilterRefused(public val code: String) : Exception("reset filter refused ($code)")

/** What the watcher needs: the core, the network, the people, the check. */
public interface ResetFilterPort {
    public fun catchUp(heldPeriod: ULong?, nowUnixSecs: ULong): ResetFilterFetch

    /** The batch bytes: `/latest` when [sincePeriod] is `null`, else `/since/{period}`. */
    public suspend fun fetch(sincePeriod: ULong?): ByteArray

    /** Verify [batch] against the pinned keys; throws [ResetFilterRefused]. */
    public fun verify(
        batch: ByteArray,
        held: ResetFilterHead?,
        nowUnixSecs: ULong,
        usernameHashes: List<ByteArray>,
    ): VerifiedResetFilter

    /** The 16-byte account id of every person this device holds a pin for
     *  (contacts and the people of every held conversation). */
    public fun knownAccountIds(): List<ByteArray>

    /** `account_username_hash` of [accountId]. */
    public fun usernameHash(accountId: ByteArray): ByteArray

    /** The R.2 identity check of one person (accepts a sealed reset). */
    public suspend fun checkIdentity(accountId: ByteArray)
}

/** The held head, per account, in the plain reset-return file (public values). */
public class ResetFilterHeadStore(private val storage: MarkerStorage) {
    public fun get(accountIdB64: String): ResetFilterHead? {
        val raw = runCatching { storage.get(KEY_PREFIX + accountIdB64) }.getOrNull() ?: return null
        val cut = raw.indexOf('|')
        if (cut <= 0) return null
        val period = raw.substring(0, cut).toULongOrNull() ?: return null
        val chain = runCatching { java.util.Base64.getDecoder().decode(raw.substring(cut + 1)) }.getOrNull() ?: return null
        if (chain.size != CHAIN_LEN) return null
        return ResetFilterHead(period, chain)
    }

    /** Write (behind the account's store gate). Throws when storage refuses. */
    public fun put(accountIdB64: String, head: ResetFilterHead) {
        me.lakko.app.account.AccountStoreGate.write(accountIdB64) {
            storage.set(KEY_PREFIX + accountIdB64, "${head.period}|${java.util.Base64.getEncoder().encodeToString(head.chain)}")
        }
    }

    public companion object {
        /** The row prefix (listed in [me.lakko.app.auth.ResetReturnStorage.PLAIN_PREFIXES]). */
        public const val KEY_PREFIX: String = "reset-filter-head:"

        private const val CHAIN_LEN: Int = 32

        public fun onDevice(context: android.content.Context): ResetFilterHeadStore =
            ResetFilterHeadStore(me.lakko.app.auth.ResetReturnStorage.plain(context))
    }
}

/** What one pass did, for the tests and the log. */
public enum class ResetFilterPassOutcome {
    /** Verified up to the newest period. */
    CAUGHT_UP,

    /** Verified some periods; the rest wait for the next pass. */
    PARTIAL,

    /** Every known person was checked once (away too long). */
    CHECKED_ALL,

    /** The batch was refused or could not be fetched: the head stays. */
    FAILED,
}

/**
 * One account's reset-filter watcher. [pass] runs at the period cadence while
 * the app is in front and once on its return there.
 */
public class ResetFilterWatcher(
    private val port: ResetFilterPort,
    private val store: ResetFilterHeadStore,
    private val accountIdB64: String,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = { android.util.Log.i("ResetFilter", it) },
) {
    /** One pass. Never throws but for cancellation. */
    public suspend fun pass(): ResetFilterPassOutcome {
        var held = store.get(accountIdB64)
        val now = (clockMs() / 1000L).coerceAtLeast(0L).toULong()
        val fetch = port.catchUp(held?.period, now)
        val ids = port.knownAccountIds()
        if (fetch is ResetFilterFetch.CheckContactsOnce) {
            for (id in ids) checkQuietly(id)
            held = null
        }
        val hashes = ids.map { id -> runCatching { port.usernameHash(id) }.getOrDefault(ByteArray(0)) }
        val checked = HashSet<Int>()
        var since: ULong? = if (fetch is ResetFilterFetch.Since) fetch.period else null
        repeat(MAX_ROUNDS) {
            val verified = try {
                val batch = port.fetch(since)
                port.verify(batch, held, now, hashes)
            } catch (cause: kotlinx.coroutines.CancellationException) {
                throw cause
            } catch (refused: ResetFilterRefused) {
                log("[transparency] a reset filter batch was refused (${refused.code}); the lazy checks stay")
                return ResetFilterPassOutcome.FAILED
            } catch (cause: Throwable) {
                log("[transparency] reset filters not read (${cause.javaClass.simpleName})")
                return ResetFilterPassOutcome.FAILED
            }
            // A hit is a reset (or a false positive at 2^-32): the check of
            // that person runs now. Each person once per pass.
            for (i in verified.hits) {
                if (i in ids.indices && checked.add(i) && fetch !is ResetFilterFetch.CheckContactsOnce) checkQuietly(ids[i])
            }
            try {
                store.put(accountIdB64, verified.head)
            } catch (cause: Throwable) {
                // Kept in memory for this pass; the next asks from the old head.
                log("[transparency] reset filter head not saved (${cause.javaClass.simpleName})")
            }
            held = verified.head
            if (!verified.more) {
                return if (fetch is ResetFilterFetch.CheckContactsOnce) {
                    ResetFilterPassOutcome.CHECKED_ALL
                } else {
                    ResetFilterPassOutcome.CAUGHT_UP
                }
            }
            since = verified.head.period
        }
        return ResetFilterPassOutcome.PARTIAL
    }

    private suspend fun checkQuietly(accountId: ByteArray) {
        try {
            port.checkIdentity(accountId)
        } catch (cause: kotlinx.coroutines.CancellationException) {
            throw cause
        } catch (_: Throwable) {
            // Refused, inconclusive or offline: the lazy checks stay.
        }
    }

    public companion object {
        /** Batches one pass reads at most (chosen): a device back after an
         *  absence catches up over a few passes. */
        public const val MAX_ROUNDS: Int = 8
    }
}

/** The production [ResetFilterPort] over the core, the transparency client,
 *  the pin store and the contacts repository's identity check. */
public class CoreResetFilterPort(
    private val client: TransparencyClient,
    private val operatorKey: ByteArray,
    private val witnessKeys: List<ByteArray>,
    private val witnessThreshold: UInt,
    private val known: () -> List<ByteArray>,
    private val check: suspend (accountId: ByteArray) -> Unit,
) : ResetFilterPort {
    override fun catchUp(heldPeriod: ULong?, nowUnixSecs: ULong): ResetFilterFetch =
        when (val c = uniffi.lakko_ffi_uniffi.resetFilterCatchUp(heldPeriod, nowUnixSecs)) {
            uniffi.lakko_ffi_uniffi.FfiResetFilterCatchUp.StartAtHead -> ResetFilterFetch.StartAtHead
            is uniffi.lakko_ffi_uniffi.FfiResetFilterCatchUp.Filters -> ResetFilterFetch.Since(c.since)
            uniffi.lakko_ffi_uniffi.FfiResetFilterCatchUp.CheckContactsOnce -> ResetFilterFetch.CheckContactsOnce
        }

    override suspend fun fetch(sincePeriod: ULong?): ByteArray = client.fetchResetFilters(sincePeriod)

    override fun verify(
        batch: ByteArray,
        held: ResetFilterHead?,
        nowUnixSecs: ULong,
        usernameHashes: List<ByteArray>,
    ): VerifiedResetFilter {
        val result = try {
            uniffi.lakko_ffi_uniffi.verifyResetFilterBatch(
                batch,
                held?.let { uniffi.lakko_ffi_uniffi.FfiResetFilterHead(it.period, it.chain) },
                operatorKey,
                witnessKeys,
                witnessThreshold,
                nowUnixSecs,
            )
        } catch (e: uniffi.lakko_ffi_uniffi.FfiException.ResetFilter) {
            // The message starts with the code; nothing else of it is kept.
            throw ResetFilterRefused(e.message.orEmpty().substringBefore(':').trim().ifEmpty { "refused" }.take(32))
        }
        return result.use { r ->
            val head = r.head()
            VerifiedResetFilter(
                head = ResetFilterHead(head.period, head.chain),
                more = r.more(),
                hits = r.hits(usernameHashes).map { it.toInt() },
            )
        }
    }

    override fun knownAccountIds(): List<ByteArray> = known()

    override fun usernameHash(accountId: ByteArray): ByteArray = uniffi.lakko_ffi_uniffi.accountUsernameHash(accountId)

    override suspend fun checkIdentity(accountId: ByteArray) {
        check(accountId)
    }
}

/** The people the reset filter tests: every pinned account and every
 *  accepted contact's account, each once, never this account itself. */
public fun resetFilterPeople(
    ownAccountIdB64: String,
    pinnedB64: List<String>,
    contactIds: List<ByteArray>,
): List<ByteArray> {
    val enc = java.util.Base64.getEncoder()
    val dec = java.util.Base64.getDecoder()
    val seen = LinkedHashMap<String, ByteArray>()
    for (b64 in pinnedB64) {
        val id = runCatching { dec.decode(b64) }.getOrNull() ?: continue
        if (id.size == ACCOUNT_ID_LEN) seen.putIfAbsent(enc.encodeToString(id), id)
    }
    for (id in contactIds) if (id.size == ACCOUNT_ID_LEN) seen.putIfAbsent(enc.encodeToString(id), id)
    seen.remove(ownAccountIdB64)
    return seen.values.toList()
}

private const val ACCOUNT_ID_LEN: Int = 16
