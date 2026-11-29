// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.chat

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import me.lakko.app.auth.MarkerStorage

/*
 * ADR-0101 section 9 - the history comes back after a key reset, newest
 * first. Mirror of `apps/web/src/chat/history-return.ts`.
 *
 * ## The requester (the reset device)
 *
 * Once it joined a conversation inside its own continuity window (every
 * conversation it joins then is a returned one: the reset identity knows
 * nobody else), it asks there for history: a field-less request
 * (`composeHistoryRequestEnvelope`) carrying a fresh ADR-0091 gap key and
 * `before` (0: the newest). The answer is read by the ADR-0091 gap look,
 * whose signer rule is the core's `gapHistorySignerAccepted`. Each page filed
 * moves `before` to the oldest DS id it carried and asks again; an empty page
 * ends it ([nextHistoryStep]).
 *
 * ## The answerer
 *
 * [historyAnswerAllowed]: only for a request from the CURRENT key of an
 * account whose reset this device accepted, whose retired key was in the
 * conversation's earlier group this device holds; in a one-to-one the other
 * person answers, in a group an owner or admin. The page is drawn from the
 * rows of EVERY earlier segment the requester was in that this device holds
 * ([historyAnswerPage], the core's `historyAnswerSegments` and
 * `historyPageRows`, F1 2026-11-29: before it one segment only was served,
 * so a second reset brought back nothing), sealed to the request's gap key
 * for the successor, posted to `gapHistoryRendezvous(gap key)`. An EMPTY
 * page is sealed and posted too.
 */

/** The frozen history-request domain separator, `lakko/history-request/v1`
 *  followed by one NUL byte. Built programmatically: a raw NUL in a source
 *  file makes git treat it as binary. */
internal val HISTORY_REQUEST_ENVELOPE_DOMAIN: ByteArray =
    "lakko/history-request/v1".toByteArray(Charsets.US_ASCII) + byteArrayOf(0)

/** The fixed length of a history request (domain, version, gap key, before). */
internal val HISTORY_REQUEST_ENVELOPE_LEN: Int = HISTORY_REQUEST_ENVELOPE_DOMAIN.size + 1 + 32 + 8

/** Does this application plaintext open with the history-request domain and
 *  have its fixed length? A complete classification (the separator ends in
 *  NUL). Pure. */
internal fun looksLikeHistoryRequestEnvelope(bytes: ByteArray): Boolean {
    if (bytes.size != HISTORY_REQUEST_ENVELOPE_LEN) return false
    for (i in HISTORY_REQUEST_ENVELOPE_DOMAIN.indices) {
        if (bytes[i] != HISTORY_REQUEST_ENVELOPE_DOMAIN[i]) return false
    }
    return true
}

/* Rows per page: the core's `historyPageSize()` (200, chosen, not measured). */

/** Pages asked for at most per conversation (chosen: a stop for a peer that
 *  never sends an empty page). */
public const val HISTORY_MAX_PAGES: Int = 50

/** A request with no page after this long is posted again (chosen). */
public const val HISTORY_RESEND_MS: Long = 10L * 60 * 1000

/** A page asked for this many times with no answer is not asked for again
 *  (chosen). */
public const val HISTORY_MAX_ASKS: Int = 6

/**
 * Whether this device answers one history request.
 *
 * | from self | reset accepted | was in earlier group | earlier group held | kind  | own role       | answers |
 * |-----------|----------------|----------------------|--------------------|-------|----------------|---------|
 * | yes       | -              | -                    | -                  | -     | -              | no      |
 * | no        | no             | -                    | -                  | -     | -              | no      |
 * | no        | yes            | no                   | -                  | -     | -              | no      |
 * | no        | yes            | yes                  | no                 | -     | -              | no      |
 * | no        | yes            | yes                  | yes                | chat  | -              | yes     |
 * | no        | yes            | yes                  | yes                | group | owner or admin | yes     |
 * | no        | yes            | yes                  | yes                | group | member         | no      |
 *
 * The reset device accepts a page only from its own account, an owner or an
 * admin, or the other person of a one-to-one (`gapHistorySignerAccepted`), so
 * the founder of an owned group's successor holds the ownership hand-over back
 * until it served the history ([HistoryServedStore], live walk 2026-11-26, D4).
 */
public fun historyAnswerAllowed(
    fromSelf: Boolean,
    requesterResetAccepted: Boolean,
    requesterWasInEarlierGroup: Boolean,
    earlierGroupHeld: Boolean,
    kind: ConversationKind,
    ownIsOwnerOrAdmin: Boolean,
): Boolean {
    if (fromSelf || !requesterResetAccepted) return false
    if (!requesterWasInEarlierGroup || !earlierGroupHeld) return false
    return kind == ConversationKind.Chat || ownIsOwnerOrAdmin
}

/** The requester's state for one conversation. */
@Serializable
public data class HistoryRequestState(
    /** The next request's `before` (decimal string; "0" = the newest). */
    val before: String = "0",
    /** Pages asked for so far. */
    val pages: Int = 0,
    /** When the current request was posted (unix ms); 0 = not yet. */
    val sentAtMs: Long = 0L,
    /** How many times the current page was asked for with no answer. */
    val asks: Int = 0,
    /** No more pages. */
    val done: Boolean = false,
)

/** The first request of a returned conversation. */
public val FIRST_HISTORY_REQUEST: HistoryRequestState = HistoryRequestState()

/** The state after one more post of the current request. */
public fun historyAsked(state: HistoryRequestState, nowMs: Long): HistoryRequestState =
    state.copy(sentAtMs = nowMs, asks = state.asks + 1)

/** Whether the current request is to be posted now. */
public fun historyRequestDue(state: HistoryRequestState, nowMs: Long): Boolean {
    if (state.done || state.asks >= HISTORY_MAX_ASKS) return false
    return state.sentAtMs == 0L || nowMs < state.sentAtMs || nowMs - state.sentAtMs >= HISTORY_RESEND_MS
}

/**
 * What a filed page does to the state: the oldest DS id among its rows is
 * the next `before`; an empty page, or one whose oldest id is not below the
 * current `before`, or the page cap, ends it.
 */
public fun nextHistoryStep(state: HistoryRequestState, filedMessageIds: List<Long>): HistoryRequestState {
    if (state.done) return state
    val oldest = filedMessageIds.filter { it > 0L }.minOrNull()
    val before = state.before.toLongOrNull() ?: 0L
    val pages = state.pages + 1
    if (oldest == null || (before > 0L && oldest >= before) || pages >= HISTORY_MAX_PAGES) {
        return state.copy(pages = pages, done = true)
    }
    return HistoryRequestState(before = oldest.toString(), pages = pages, sentAtMs = 0L, asks = 0, done = false)
}

/** One segment of the conversation's lineage, as the answerer sees it. */
public data class HistorySegmentFact(
    val groupIdHex: String,
    /** This device holds the segment's group. */
    val held: Boolean,
    /** The segment's roster holds a person key the requester's accepted
     *  sealed reset retired. */
    val requesterWasMember: Boolean,
)

/** One row offered to a page. */
public data class HistoryCandidate(val messageId: Long, val resendOriginMessageId: Long?)

/** The core's answer rules (`lakko-contacts::history_answer`), behind a
 *  seam so the host tests, which cannot load the native library, drive the
 *  wiring. */
public interface HistoryAnswerRules {
    /** The segments to serve, newest first; empty: do not answer.
     *  [lineage] is oldest first. */
    public fun segments(lineage: List<HistorySegmentFact>, requestGroupIdHex: String): List<String>

    /** The indices of [candidates] that go on one page, ascending. */
    public fun pageRows(candidates: List<HistoryCandidate>, beforeMessageId: Long): List<Int>
}

/** The production [HistoryAnswerRules]: the core through UniFFI. */
public object CoreHistoryAnswerRules : HistoryAnswerRules {
    override fun segments(lineage: List<HistorySegmentFact>, requestGroupIdHex: String): List<String> {
        val request = hexBytesOrNull(requestGroupIdHex) ?: return emptyList()
        val ffi = lineage.mapNotNull { f ->
            // A malformed id cannot be served; the core never serves a non-32-byte id.
            val id = hexBytesOrNull(f.groupIdHex) ?: return@mapNotNull null
            uniffi.lakko_ffi_uniffi.FfiHistorySegment(id, f.held, f.requesterWasMember)
        }
        return uniffi.lakko_ffi_uniffi.historyAnswerSegments(ffi, request).map { id ->
            id.joinToString("") { "%02x".format(it) }
        }
    }

    override fun pageRows(candidates: List<HistoryCandidate>, beforeMessageId: Long): List<Int> =
        uniffi.lakko_ffi_uniffi.historyPageRows(
            candidates.map { uniffi.lakko_ffi_uniffi.FfiHistoryCandidate(it.messageId, it.resendOriginMessageId) },
            beforeMessageId,
            uniffi.lakko_ffi_uniffi.historyPageSize(),
        ).map { it.toInt() }

    private fun hexBytesOrNull(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }
}

/**
 * F1 (2026-11-29) — the rows of one history page: [HistoryAnswerRules.segments]
 * decides which earlier segments are served (every one the requester was in
 * that this device holds), the rows of all of them ([rowsOf]: the caller's
 * own filters applied, `null` when a segment's log is not here) are offered
 * together, and [HistoryAnswerRules.pageRows] picks one page below
 * [beforeMessageId] (one DS id counter over every journal, so one cursor
 * pages across segments). `null`: nothing to serve, do not answer. An empty
 * list is the empty, last page.
 */
public fun <T> historyAnswerPage(
    lineage: List<HistorySegmentFact>,
    requestGroupIdHex: String,
    beforeMessageId: Long,
    rules: HistoryAnswerRules,
    rowsOf: (groupIdHex: String) -> List<T>?,
    idOf: (T) -> Long,
    resendOriginOf: (T) -> Long?,
): List<T>? {
    val served = rules.segments(lineage, requestGroupIdHex)
    if (served.isEmpty()) return null
    val rows = served.flatMap { rowsOf(it).orEmpty() }
    val picked = rules.pageRows(rows.map { HistoryCandidate(idOf(it), resendOriginOf(it)) }, beforeMessageId)
    return picked.mapNotNull { rows.getOrNull(it) }
}

/** The requester's states, per signed-in account: group id hex -> state. */
public class HistoryReturnStore(private val storage: MarkerStorage) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val serializer = MapSerializer(String.serializer(), HistoryRequestState.serializer())

    /** Every conversation's state. */
    public fun all(account: String): Map<String, HistoryRequestState> {
        val raw = runCatching { storage.get(KEY_PREFIX + account) }.getOrNull() ?: return emptyMap()
        return runCatching { json.decodeFromString(serializer, raw) }.getOrElse { emptyMap() }
            .filterValues { it.before.matches(DECIMAL) }
    }

    /** One conversation's state, or `null`. */
    public fun get(account: String, groupIdHex: String): HistoryRequestState? = all(account)[groupIdHex]

    /** Write one conversation's state. Never throws. */
    public fun put(account: String, groupIdHex: String, state: HistoryRequestState) {
        val next = all(account) + (groupIdHex to state)
        try {
            me.lakko.app.account.AccountStoreGate.write(account) {
                storage.set(KEY_PREFIX + account, json.encodeToString(serializer, next))
            }
        } catch (_: Throwable) {
            // Asked again next poll; a duplicate page files once.
        }
    }

    /** Start asking for a returned conversation's history (idempotent). */
    public fun noteReturned(account: String, groupIdHex: String) {
        if (get(account, groupIdHex) == null) put(account, groupIdHex, FIRST_HISTORY_REQUEST)
    }

    /** Wipe. */
    public fun clear(account: String) {
        runCatching { storage.remove(KEY_PREFIX + account) }
    }

    public companion object {
        public const val KEY_PREFIX: String = "history-return:"
        private val DECIMAL = Regex("^[0-9]+$")

        public fun onDevice(context: Context): HistoryReturnStore =
            HistoryReturnStore(me.lakko.app.auth.ResetReturnStorage.plain(context))
    }
}

/**
 * ADR-0101 section 9 (live walk 2026-11-26, D4) — the founder of an owned
 * group's successor serves the reset person's history before it hands them the
 * ownership: a page is accepted only from an owner or an admin, which a founder
 * that was no admin of the old group stops being at the hand-over. Per signed-in
 * account: successor group id hex -> when the founder first held the hand-over
 * back, and whether the history was served (an empty page, the requester's
 * last, was posted). Mirror of iOS `HistoryServedStore` and web
 * `chat/history-served.ts`.
 */
public class HistoryServedStore(private val storage: MarkerStorage) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val serializer = MapSerializer(String.serializer(), Entry.serializer())

    /** One successor's record. */
    @Serializable
    public data class Entry(val firstHeldMs: Long, val served: Boolean = false)

    public fun read(account: String): Map<String, Entry> {
        val raw = runCatching { storage.get(KEY_PREFIX + account) }.getOrNull() ?: return emptyMap()
        return runCatching { json.decodeFromString(serializer, raw) }.getOrElse { emptyMap() }
    }

    private fun write(account: String, all: Map<String, Entry>) {
        try {
            me.lakko.app.account.AccountStoreGate.write(account) {
                storage.set(KEY_PREFIX + account, json.encodeToString(serializer, all))
            }
        } catch (_: Throwable) {
            // Read again next pass: the hand-over waits, never runs early.
        }
    }

    /** Whether the hand-over of [successorGroupIdHex] is due; the first ask
     *  starts the wait. */
    public fun transferDue(account: String, successorGroupIdHex: String, nowMs: Long): Boolean {
        val key = successorGroupIdHex.lowercase()
        val all = read(account)
        val entry = all[key]
        if (entry == null) {
            write(account, all + (key to Entry(firstHeldMs = nowMs)))
            return false
        }
        return transferDue(entry, nowMs)
    }

    /** The history of [successorGroupIdHex] was served. */
    public fun markServed(account: String, successorGroupIdHex: String, nowMs: Long) {
        val key = successorGroupIdHex.lowercase()
        val all = read(account)
        val entry = all[key] ?: Entry(firstHeldMs = nowMs)
        if (entry.served) return
        write(account, all + (key to entry.copy(served = true)))
    }

    public companion object {
        public const val KEY_PREFIX: String = "history-served:"

        /** How long the hand-over waits for the history at most (chosen): the
         *  reset person may never ask (an older client, or not online). */
        public const val WAIT_MS: Long = 3L * 24 * 60 * 60 * 1000

        /**
         * | served | held back since      | due |
         * |--------|----------------------|-----|
         * | yes    | -                    | yes |
         * | no     | never (now recorded) | no  |
         * | no     | less than [WAIT_MS]  | no  |
         * | no     | [WAIT_MS] or more    | yes |
         *
         * A clock that went back reads as just held back. Pure.
         */
        public fun transferDue(entry: Entry?, nowMs: Long): Boolean {
            if (entry == null) return false
            if (entry.served) return true
            return nowMs >= entry.firstHeldMs && nowMs - entry.firstHeldMs >= WAIT_MS
        }

        public fun onDevice(context: Context): HistoryServedStore =
            HistoryServedStore(me.lakko.app.auth.ResetReturnStorage.plain(context))
    }
}
