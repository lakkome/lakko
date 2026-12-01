// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * A date separator only above a day that has at least one drawn row: the
 * rows that draw nothing are left out BEFORE the layout (seen 2026-12-01, a
 * group's membership rows whose people have no name on this device).
 * Also the standalone `Call ended at` rows (`docs/ux/call-links.md` 3.1).
 */
import { describe, expect, it } from "vitest";

import { rowDraws, withDrawnRows, withStandaloneCallEnds } from "./drawn-rows";
import { layoutTimeline, type TimelineItem } from "./timeline-layout";
import { rowCreatedAt, type TimelineRow } from "./timeline-row";

const NOW = new Date(2026, 10, 28, 12, 0);
const at = (d: number, h: number): string => new Date(2026, 10, d, h, 0).toISOString();

const message = (id: number, createdAt: string, text = "hi"): TimelineRow => ({
  kind: "incoming",
  event: {
    kind: "application",
    messageId: id,
    text,
    plaintext: text,
    attachments: [],
    senderLeaf: undefined,
    senderKey: "alice",
    createdAt,
  },
});

const membership = (id: number, createdAt: string, joined: string[]): TimelineRow => ({
  kind: "incoming",
  event: { kind: "system", messageId: id, systemKind: "commit", createdAt, membership: { joined, left: [] } },
});

const names: Record<string, string> = { bob: "Bob" };
const nameOf = (k: string): string | null => names[k] ?? null;

function separators(rows: readonly TimelineRow[]): (string | null)[] {
  return layoutTimeline(
    rows.map((r): TimelineItem => ({
      createdAt: rowCreatedAt(r),
      senderKey: undefined,
      side: r.kind === "incoming" && r.event.kind === "application" ? "incoming" : "system",
    })),
    NOW,
    "en-GB",
  ).map((l) => l.dayLabel);
}

describe("rowDraws", () => {
  it("a membership row draws only when someone in it has a name", () => {
    expect(rowDraws(membership(1, at(23, 9), ["nameless"]), nameOf)).toBe(false);
    expect(rowDraws(membership(1, at(23, 9), ["nameless", "bob"]), nameOf)).toBe(true);
  });

  it("a commit row naming nobody draws nothing; a message always draws", () => {
    const commit: TimelineRow = {
      kind: "incoming",
      event: { kind: "system", messageId: 2, systemKind: "commit", createdAt: at(23, 9) },
    };
    expect(rowDraws(commit, nameOf)).toBe(false);
    expect(rowDraws(message(3, at(23, 9)), nameOf)).toBe(true);
  });

  it("a row the receive loop consumes draws nothing", () => {
    const op: TimelineRow = {
      kind: "incoming",
      event: { kind: "serviceEnvelope", messageId: 4, createdAt: at(23, 9) },
    };
    expect(rowDraws(op, nameOf)).toBe(false);
  });
});

describe("date separators over the drawn rows", () => {
  it("no separator above a day whose only rows draw nothing", () => {
    const rows = [
      message(1, at(22, 10)),
      membership(2, at(23, 9), ["nameless"]),
      membership(3, at(25, 9), ["nameless"]),
      message(4, at(27, 10)),
    ];
    // Before the rule: four separators, two above days with nothing drawn.
    expect(separators(rows).filter((l) => l !== null)).toHaveLength(4);
    const drawn = withDrawnRows(rows, nameOf);
    expect(drawn.map((r) => (r.kind === "incoming" ? r.event.messageId : -1))).toEqual([1, 4]);
    expect(separators(drawn)).toEqual(["22 November", "Yesterday"]);
  });

  it("the row comes back with its separator once the name lands", () => {
    const rows = [message(1, at(22, 10)), membership(2, at(23, 9), ["carol"])];
    expect(separators(withDrawnRows(rows, nameOf))).toEqual(["22 November"]);
    const later = (k: string): string | null => (k === "carol" ? "Carol" : nameOf(k));
    expect(separators(withDrawnRows(rows, later))).toEqual(["22 November", "23 November"]);
  });

  it("keeps the same array when every row draws", () => {
    const rows = [message(1, at(22, 10)), message(2, at(23, 10))];
    expect(withDrawnRows(rows, nameOf)).toBe(rows);
  });
});

describe("withStandaloneCallEnds", () => {
  const ends = { AbCd_12x: { messageId: 5, createdAt: at(24, 10) } };

  it("adds the earliest call-ended row at its place when no card of the link is shown", () => {
    const rows = [message(1, at(22, 10)), message(9, at(25, 10))];
    const out = withStandaloneCallEnds(rows, ends, new Set());
    expect(out.map((r) => (r.kind === "incoming" ? r.event.kind : "out"))).toEqual([
      "application",
      "callEnded",
      "application",
    ]);
    const added = out[1];
    if (added?.kind !== "incoming" || added.event.kind !== "callEnded") throw new Error("expected call ended");
    expect(added.event.linkId).toBe("AbCd_12x");
    expect(added.event.createdAt).toBe(at(24, 10));
  });

  it("adds nothing when the chat shows the card", () => {
    const rows = [message(1, at(22, 10))];
    expect(withStandaloneCallEnds(rows, ends, new Set(["AbCd_12x"]))).toBe(rows);
    expect(withStandaloneCallEnds(rows, undefined, new Set())).toBe(rows);
  });

  it("reuses the row it made, so the timeline keeps it", () => {
    const made = new Map<string, TimelineRow>();
    const rows = [message(1, at(22, 10))];
    const a = withStandaloneCallEnds(rows, ends, new Set(), made);
    const b = withStandaloneCallEnds(rows, ends, new Set(), made);
    expect(a[1]).toBe(b[1]);
  });
});
