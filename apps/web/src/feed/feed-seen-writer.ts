// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * Files what the feed showed into the message log (ADR-0063 section 5),
 * through the same serialized `updateGroupInMessageLog` every other writer uses, so
 * a background receive or an open chat writing the same group cannot lose
 * the mark or be lost to it.
 */

import type { DeviceCipher } from "../auth/device-cipher";
import { updateGroupInMessageLog } from "../chat/message-log-store";
import { markSeenInSlot, type ContiguousSeen } from "./feed-seen";

/**
 * Mark `seen` (group log key -> message ids) and return, per group whose
 * watermark moved, the new watermark. A group absent from the log is
 * skipped.
 */
export async function recordFeedSeen(
  accountIdB64: string,
  deviceKey: DeviceCipher,
  seen: ReadonlyMap<string, readonly string[]>,
  contiguous: ContiguousSeen,
): Promise<Map<string, bigint>> {
  const advanced = new Map<string, bigint>();
  // One conversation's record at a time (docs/ux/storage.md section 8): each
  // group's seen ids are its own, and a write of one reads nothing else.
  for (const [hex, ids] of seen) {
    await updateGroupInMessageLog(accountIdB64, deviceKey, hex, (slot) => {
      advanced.delete(hex);
      if (slot === undefined) return null;
      const res = markSeenInSlot(slot, ids, contiguous);
      if (res.advancedTo !== null) advanced.set(hex, res.advancedTo);
      return res.slot;
    });
  }
  return advanced;
}
