// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.contacts

/**
 * Fix 2026-11-29 (F5) — what the invite ledger says about one of this
 * account's own `/i/` links when the link list is shown.
 *
 * The list is built from the synced link register, whose use count moves
 * only when an inviter's device records a use. A use spent any other way (a
 * requester who was already a contact, a requester whose send then failed)
 * left a used-up single-use link listed as live (seen on 2026-11-29). The
 * ledger knows: `GET /discovery/invite/{blob_id}` (no session) answers a
 * spent row `used_up` and a deleted or expired one `404`.
 */
public enum class OwnLinkLedgerState {
    /** The ledger still serves the link with a use left. */
    LIVE,

    /** The ledger has no row (`404`: expired, revoked or deleted). */
    GONE,

    /** Every use of the link is spent. */
    USED_UP,

    /** The ledger did not answer (network, rate limit): kept as listed. */
    UNKNOWN,
}

/** The rows of [rows] the ledger does not call spent: a [OwnLinkLedgerState.GONE]
 *  or [OwnLinkLedgerState.USED_UP] answer drops the row, any other keeps it
 *  (a link is never dropped for want of an answer). [ask] is asked once per
 *  row, in order. */
public suspend fun <T> dropSpentOwnLinks(
    rows: List<T>,
    slugOf: (T) -> String,
    ask: suspend (slug: String) -> OwnLinkLedgerState,
): List<T> = rows.filter { row ->
    when (ask(slugOf(row))) {
        OwnLinkLedgerState.GONE, OwnLinkLedgerState.USED_UP -> false
        OwnLinkLedgerState.LIVE, OwnLinkLedgerState.UNKNOWN -> true
    }
}
