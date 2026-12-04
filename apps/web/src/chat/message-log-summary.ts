// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * The chat-list summary of one conversation, kept beside its record
 * (`docs/ux/storage.md` section 8, "Per-conversation storage of the local
 * log").
 *
 * The conversation list needs, per conversation, the last message (preview
 * and time), the unread count and the DS cursor. Before per-conversation
 * storage it read the whole account's log for that. Now each conversation's
 * write also stores a SUMMARY SLOT: a `PersistedGroup` holding only the rows
 * those answers are made of, so the list reads one small record per
 * conversation and never a conversation's history.
 *
 * The summary slot is a `PersistedGroup` on purpose: `summarizeGroupSlot`,
 * `newestMessageId` and the cursor readers take it unchanged, and they give
 * the SAME answer over it as over the full slot, for any number of unread
 * messages (tested in `message-log-summary.test.ts`). What it keeps:
 *
 * - every field of the slot but `messages` (cursor, read positions, the
 *   history floor, the feed's seen ids);
 * - the newest message by DS id (what "Mark all as read" moves to);
 * - the last row in stored order that is not deleted and not a system row
 *   (the preview, `newestNotDeleted`), whole;
 * - the rows that may be unread: incoming, not deleted, not seen in the
 *   feed, above the later of `lastViewedMessageId` and
 *   `syncedThroughMessageId`. For EACH author key (and for rows with none)
 *   the newest {@link UNREAD_COUNT_CAP} of them by DS id, as stubs carrying
 *   only what the unread rule reads.
 *
 * Why that is exact: the unread rule counts the candidates above a read
 * position that only ever rises above the floor kept here (the cross-device
 * read cursor), leaving out whole authors (this account's own key, blocked
 * people), and stops at {@link UNREAD_COUNT_CAP}. Above any position, an
 * author's newest `UNREAD_COUNT_CAP` candidates hold `min(n, CAP)` of its
 * `n` counted rows, so the sum over the authors that count reaches the cap
 * exactly when the full sum does and equals it otherwise. A stub is never
 * the preview: every stub sits at or before the preview row in stored order,
 * and the preview row itself is kept whole.
 *
 * Pure.
 */
import type { PersistedGroup, PersistedMessage } from "./message-log-store";

/**
 * The highest unread count the chat list states (it reads "99+" from 100).
 * Defined here, where nothing else is imported, and used by
 * `summarizeGroupSlot`; the summary keeps this many unread candidates per
 * author, which is what keeps it exact (see the module comment).
 */
export const UNREAD_COUNT_CAP = 100;

function idOf(m: PersistedMessage): bigint | null {
  try {
    return BigInt(m.messageId);
  } catch {
    return null;
  }
}

function bigintOf(s: string | undefined): bigint | null {
  if (s === undefined) return null;
  try {
    return BigInt(s);
  } catch {
    return null;
  }
}

/** A row as the summary keeps it: without the report evidence (the raw
 *  attested plaintext, which no list line reads). */
function lean(m: PersistedMessage): PersistedMessage {
  if (m.evidence === undefined) return m;
  const { evidence: _evidence, ...rest } = m;
  return rest;
}

/** An unread candidate as the summary keeps it: what the unread rule reads
 *  (id, direction, author, deleted), nothing of its content. */
function stub(m: PersistedMessage): PersistedMessage {
  return {
    messageId: m.messageId,
    direction: m.direction,
    text: "",
    attachments: [],
    createdAt: m.createdAt,
    ...(m.authorKeyB64 === undefined ? {} : { authorKeyB64: m.authorKeyB64 }),
  };
}

/** The summary slot of `group` (see the module comment). */
export function summarySlotOf(group: PersistedGroup): PersistedGroup {
  const messages = group.messages;
  const keep = new Set<number>();

  // The newest by DS id.
  let newestAt = -1;
  let newest: bigint | null = null;
  messages.forEach((m, i) => {
    const id = idOf(m);
    if (id !== null && (newest === null || id > newest)) {
      newest = id;
      newestAt = i;
    }
  });
  if (newestAt >= 0) keep.add(newestAt);

  // The preview row: the last one in stored order that is shown.
  for (let i = messages.length - 1; i >= 0; i -= 1) {
    const m = messages[i] as PersistedMessage;
    if (m.deleted === true || m.direction === "system") continue;
    keep.add(i);
    break;
  }

  // The rows that may be unread: per author, the newest UNREAD_COUNT_CAP.
  const viewed = bigintOf(group.lastViewedMessageId);
  const through = bigintOf(group.syncedThroughMessageId);
  const floor = viewed === null ? through : through === null || viewed > through ? viewed : through;
  const feedSeen = new Set(group.feedSeen ?? []);
  const byAuthor = new Map<string, { index: number; id: bigint }[]>();
  messages.forEach((m, i) => {
    if (m.direction !== "incoming" || m.deleted === true || feedSeen.has(m.messageId)) return;
    const id = idOf(m);
    if (id === null || (floor !== null && id <= floor)) return;
    const author = typeof m.authorKeyB64 === "string" ? `k:${m.authorKeyB64}` : "none";
    const list = byAuthor.get(author) ?? [];
    list.push({ index: i, id });
    byAuthor.set(author, list);
  });
  const stubs = new Set<number>();
  for (const list of byAuthor.values()) {
    list.sort((a, b) => (a.id > b.id ? -1 : a.id < b.id ? 1 : 0));
    for (const c of list.slice(0, UNREAD_COUNT_CAP)) stubs.add(c.index);
  }

  const kept: PersistedMessage[] = [];
  messages.forEach((m, i) => {
    if (keep.has(i)) kept.push(lean(m));
    else if (stubs.has(i)) kept.push(stub(m));
  });
  return { ...group, messages: kept };
}
