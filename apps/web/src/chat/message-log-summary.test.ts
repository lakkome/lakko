// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * The chat list reads a conversation's summary slot instead of its whole
 * history, so the summary must answer every list question as the full slot
 * does (`docs/ux/storage.md` section 8).
 */
import { describe, expect, it } from "vitest";

import { newestMessageId, summarizeGroupSlot } from "./background-log";
import type { PersistedGroup, PersistedMessage } from "./message-log-store";
import { UNREAD_COUNT_CAP, summarySlotOf } from "./message-log-summary";

/** A small deterministic generator, so a failure reproduces. */
function rng(seed: number): () => number {
  let s = seed >>> 0;
  return () => {
    s = (Math.imul(s, 1664525) + 1013904223) >>> 0;
    return s / 0x1_0000_0000;
  };
}

const OWN = "b3du";
const PEER = "cGVlcg==";
const PEER2 = "cGVlcjI=";
const BLOCKED = "YmxvY2s=";

/** Who wrote an incoming row: mostly a peer, sometimes this account's other
 *  device or a blocked person. */
function smallAuthor(r: () => number): string | undefined {
  return r() < 0.1 ? OWN : r() < 0.1 ? BLOCKED : PEER;
}

/** A crowd of unread rows mostly from this account's other device and a
 *  blocked person, a few from two peers and some with no author: the case
 *  where keeping only the newest rows overall would undercount. */
function crowdAuthor(r: () => number): string | undefined {
  const x = r();
  if (x < 0.45) return OWN;
  if (x < 0.85) return BLOCKED;
  if (x < 0.92) return PEER;
  if (x < 0.97) return PEER2;
  return undefined;
}

function randomGroup(
  seed: number,
  size: number,
  author: (r: () => number) => string | undefined = smallAuthor,
  incomingShare = 0.6,
): PersistedGroup {
  const r = rng(seed);
  const messages: PersistedMessage[] = [];
  let id = 1;
  for (let i = 0; i < size; i += 1) {
    id += 1 + Math.floor(r() * 3);
    const roll = r();
    const direction: PersistedMessage["direction"] =
      roll < incomingShare ? "incoming" : roll < incomingShare + (1 - incomingShare) * 0.75 ? "outgoing" : "system";
    const writer = author(r);
    messages.push({
      messageId: String(id),
      direction,
      text: `m${id}`,
      attachments: [],
      createdAt: new Date(1_700_000_000_000 + id * 1000).toISOString(),
      ...(direction === "incoming" && writer !== undefined ? { authorKeyB64: writer } : {}),
      ...(r() < 0.1 ? { deleted: true } : {}),
    });
  }
  const viewed = r() < 0.3 ? undefined : String(Math.floor(r() * id));
  const synced = r() < 0.7 ? undefined : String(Math.floor(r() * id));
  const feedSeen = messages.filter(() => r() < 0.05).map((m) => m.messageId);
  return {
    cursor: String(id),
    messages,
    ...(viewed === undefined ? {} : { lastViewedMessageId: viewed }),
    ...(synced === undefined ? {} : { syncedThroughMessageId: synced }),
    ...(feedSeen.length === 0 ? {} : { feedSeen }),
  };
}

describe("summarySlotOf", () => {
  it("answers the chat list as the full slot does", () => {
    for (let seed = 1; seed <= 300; seed += 1) {
      const full = randomGroup(seed, 1 + (seed % 120));
      const summary = summarySlotOf(full);
      for (const readUpTo of [null, 0n, 30n, 100000n]) {
        for (const blocked of [undefined, (k: string) => k === BLOCKED]) {
          expect(summarizeGroupSlot(summary, readUpTo, OWN, blocked), `seed ${seed}`).toEqual(
            summarizeGroupSlot(full, readUpTo, OWN, blocked),
          );
        }
      }
      expect(newestMessageId(summary)).toBe(newestMessageId(full));
      expect(summary.cursor).toBe(full.cursor);
    }
  });

  it("keeps no history beyond what the list reads", () => {
    const full: PersistedGroup = {
      cursor: "1000",
      lastViewedMessageId: "990",
      messages: Array.from({ length: 1000 }, (_, i) => ({
        messageId: String(i + 1),
        direction: "incoming" as const,
        text: "x",
        attachments: [],
        createdAt: "2026-01-01T00:00:00Z",
      })),
    };
    expect(summarySlotOf(full).messages.map((m) => m.messageId)).toEqual(
      Array.from({ length: 10 }, (_, i) => String(991 + i)),
    );
  });

  it("stays exact with far more unread rows than the list states, most of them not counted", () => {
    for (let seed = 1; seed <= 300; seed += 1) {
      // 400 to 3000 rows, 95% incoming: hundreds to thousands unread.
      const full = randomGroup(10_000 + seed, 400 + ((seed * 37) % 2600), crowdAuthor, 0.95);
      const summary = summarySlotOf(full);
      const top = newestMessageId(full) ?? 0n;
      for (const readUpTo of [null, 0n, top / 4n, top / 2n, top - 300n, top - 40n, top]) {
        for (const blocked of [undefined, (k: string) => k === BLOCKED, (k: string) => k === BLOCKED || k === PEER]) {
          expect(summarizeGroupSlot(summary, readUpTo, OWN, blocked), `seed ${seed}`).toEqual(
            summarizeGroupSlot(full, readUpTo, OWN, blocked),
          );
        }
      }
      expect(newestMessageId(summary)).toBe(newestMessageId(full));
    }
  });

  it("an unread crowd from one's own other device and a blocked person still leaves the cap reachable", () => {
    // 600 own and 600 blocked rows newer than 150 rows from a peer: the newest
    // rows overall say nothing about the peer.
    const rows: PersistedMessage[] = [];
    let id = 0;
    const row = (author: string): PersistedMessage => {
      id += 1;
      return {
        messageId: String(id),
        direction: "incoming",
        text: "x",
        attachments: [],
        createdAt: "2026-01-01T00:00:00Z",
        authorKeyB64: author,
      };
    };
    for (let i = 0; i < 150; i += 1) rows.push(row(PEER));
    for (let i = 0; i < 600; i += 1) rows.push(row(OWN));
    for (let i = 0; i < 600; i += 1) rows.push(row(BLOCKED));
    const full: PersistedGroup = { cursor: String(id), messages: rows };
    const blocked = (k: string): boolean => k === BLOCKED;
    const summary = summarySlotOf(full);
    expect(summarizeGroupSlot(full, null, OWN, blocked).unread).toBe(UNREAD_COUNT_CAP);
    expect(summarizeGroupSlot(summary, null, OWN, blocked).unread).toBe(UNREAD_COUNT_CAP);
    // Read up to 100 of the peer's rows: 50 remain, exactly.
    expect(summarizeGroupSlot(summary, 100n, OWN, blocked).unread).toBe(50);
    expect(summarizeGroupSlot(full, 100n, OWN, blocked).unread).toBe(50);
  });

  it("keeps at most the cap of unread candidates per author", () => {
    const full: PersistedGroup = {
      cursor: "1000",
      messages: Array.from({ length: 1000 }, (_, i) => ({
        messageId: String(i + 1),
        direction: "incoming" as const,
        text: "x",
        attachments: [],
        createdAt: "2026-01-01T00:00:00Z",
      })),
    };
    const summary = summarySlotOf(full);
    // The cap of stubs, the newest row being one of them and kept whole.
    expect(summary.messages).toHaveLength(UNREAD_COUNT_CAP);
    expect(summarizeGroupSlot(summary, null).unread).toBe(summarizeGroupSlot(full, null).unread);
  });

  it("drops the report evidence", () => {
    const full: PersistedGroup = {
      cursor: "1",
      messages: [
        {
          messageId: "1",
          direction: "incoming",
          text: "x",
          attachments: [],
          createdAt: "2026-01-01T00:00:00Z",
          evidence: { attestation: "verified", plaintextB64: "AAAA", leafKeyB64: "AA==", bindingB64: null },
        },
      ],
    };
    expect(summarySlotOf(full).messages[0]?.evidence).toBeUndefined();
  });
});
