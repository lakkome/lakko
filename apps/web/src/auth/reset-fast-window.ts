// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * 2026-11-30 (R4) - the reset device's first minutes.
 *
 * Right after a key reset everything the account gets back arrives through
 * two places nobody pushes to: the continuity mailbox (successor Welcomes,
 * channel returns) and the rendezvous a history answer is posted to. They
 * were read once per account-mailbox long poll (25 s) and at most once a
 * minute. For the first {@link RESET_FAST_WINDOW_MS} after the reset, while
 * the app is in the foreground, both are read every
 * {@link RESET_FAST_INTERVAL_MS}; then back to the ordinary cadence. Only the
 * resetting device holds the record this reads, so no other device and no
 * other account polls faster.
 */
import { RESET_CONTINUITY_WINDOW_MS, type ResetContinuity } from "./reset-continuity";

/** How long after a reset the fast reads last (chosen, not measured). */
export const RESET_FAST_WINDOW_MS = 10 * 60_000;

/** How often they read in that window (chosen, not measured). */
export const RESET_FAST_INTERVAL_MS = 5_000;

/** When the reset was signed, from the record's window end. Pure. */
export function resetAtMsOf(record: Pick<ResetContinuity, "expiresAtMs">): number {
  return record.expiresAtMs - RESET_CONTINUITY_WINDOW_MS;
}

/** Whether `nowMs` is in the fast window of this device's own reset record.
 *  A clock before the reset reads as outside. Pure. */
export function inResetFastWindow(record: Pick<ResetContinuity, "expiresAtMs"> | null, nowMs: number): boolean {
  if (record === null) return false;
  const at = resetAtMsOf(record);
  return nowMs >= at && nowMs < at + RESET_FAST_WINDOW_MS;
}
