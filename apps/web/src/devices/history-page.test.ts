// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * ADR-0101 section 9 (F1, 2026-11-29) - what a history request is answered
 * with: the segments and the page are the core's (`history_answer.rs`, over
 * the wasm build); these tests drive the web side of it with the real core.
 */
import { beforeAll, describe, expect, it } from "vitest";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

import init, * as core from "../../wasm/lakko_ffi_wasm";
import { historyCandidates, historyPageRowAuthored, selectHistoryPage } from "./history-bundle";
import { base64Encode } from "../auth/account-id";
import { historyAnswerSources } from "../chat/history-return";

beforeAll(async () => {
  const path = fileURLToPath(new URL("../../wasm/lakko_ffi_wasm_bg.wasm", import.meta.url));
  await init({ module_or_path: readFileSync(path) });
});

const G0 = "00".repeat(31) + "a0";
const G1 = "00".repeat(31) + "a1";
const G2 = "00".repeat(31) + "a2";
const idOf = (hex: string): Uint8Array => Uint8Array.from(hex.match(/../g)!, (h) => parseInt(h, 16));

interface Row {
  messageId: string;
  direction: "incoming" | "outgoing" | "system";
  text: string;
  createdAt: string;
  deleted?: boolean;
  attachments: never[];
  resendOf?: { groupIdB64: string; messageId: string };
}
const row = (messageId: string, over: Partial<Row> = {}): Row => ({
  messageId,
  direction: "incoming",
  text: `m${messageId}`,
  createdAt: "2026-11-01T00:00:00Z",
  attachments: [],
  ...over,
});

/** Every page a requester would get, `before` = the oldest id of the last. */
function allPages(candidates: readonly Row[], pageSize: number): string[][] {
  const pages: string[][] = [];
  let before = 0n;
  for (let n = 0; n < 50; n += 1) {
    const page = selectHistoryPage(core, candidates, before, pageSize);
    expect(page).not.toBeNull();
    const ids = page!.map((r) => r.messageId);
    pages.push(ids);
    if (ids.length === 0) break;
    before = BigInt(ids[0]!);
  }
  return pages;
}

describe("the history answer after two resets (F1)", () => {
  it("G0 (two messages) -> G1 (empty) -> a request in G2 serves G0's rows", () => {
    const sources = historyAnswerSources(
      core,
      [
        { hex: G0, held: true, requesterWasMember: true },
        { hex: G1, held: true, requesterWasMember: true },
        { hex: G2, held: true, requesterWasMember: true },
      ],
      idOf(G2),
    );
    // Every earlier segment, newest first, not only one of them.
    expect(sources).toEqual([G1, G0]);
    const log: Record<string, Row[]> = { [G0]: [row("3"), row("5")], [G1]: [] };
    const page = selectHistoryPage(core, historyCandidates(sources.map((h) => log[h]!), null), 0n, core.historyPageSize());
    expect(page!.map((r) => r.messageId)).toEqual(["3", "5"]);
  });

  it("a segment not held or without the requester is not served; none served means no answer", () => {
    expect(
      historyAnswerSources(
        core,
        [
          { hex: G0, held: false, requesterWasMember: true },
          { hex: G1, held: true, requesterWasMember: false },
          { hex: G2, held: true, requesterWasMember: true },
        ],
        idOf(G2),
      ),
    ).toEqual([]);
  });

  it("paging across two non-empty segments serves each row once, a re-send of a served original never", () => {
    const g0 = [row("1"), row("2"), row("3"), row("9", { direction: "system", text: "[mls commit]" })];
    const g1 = [row("10"), row("11"), row("12", { resendOf: { groupIdB64: "x", messageId: "2" } })];
    const candidates = historyCandidates([g1, g0], null);
    const pages = allPages(candidates, 2);
    expect(pages).toEqual([["10", "11"], ["2", "3"], ["1"], []]);
    const served = pages.flat();
    expect(new Set(served).size).toBe(served.length);
  });

  it("in a one-to-one the own rows sent after the reset are left out (they come back as re-sends)", () => {
    const rows = [
      row("1", { direction: "outgoing", createdAt: "2026-11-01T00:00:00Z" }),
      row("2", { direction: "outgoing", createdAt: "2026-11-03T00:00:00Z" }),
      row("3", { direction: "incoming", createdAt: "2026-11-03T00:00:00Z" }),
    ];
    const resetAt = Date.parse("2026-11-02T00:00:00Z");
    expect(historyCandidates([rows], resetAt).map((r) => r.messageId)).toEqual(["1", "3"]);
    expect(historyCandidates([rows], null).map((r) => r.messageId)).toEqual(["1", "2", "3"]);
  });

  it("a page size of 0, or a refusal of the core, serves nothing", () => {
    expect(selectHistoryPage(core, [row("1")], 0n, 0)).toEqual([]);
  });
});

describe("the author of a served row after several resets (G1)", () => {
  const key = (n: number): Uint8Array => new Uint8Array(32).fill(n);
  const retired = new Uint8Array(96);
  retired.set(key(10), 0); // key0
  retired.set(key(11), 32); // key1
  retired.set(key(12), 64); // key2
  const current = key(13); // key3

  it("after three resets a row authored by key0 is sent with key3", () => {
    const m = { direction: "incoming" as const, authorKeyB64: base64Encode(key(10)) };
    expect(historyPageRowAuthored(core, m, retired, current).authorKeyB64).toBe(base64Encode(current));
  });

  it("another person's row, an outgoing row and a row with no key are unchanged", () => {
    const other = { direction: "incoming" as const, authorKeyB64: base64Encode(key(20)) };
    expect(historyPageRowAuthored(core, other, retired, current)).toBe(other);
    const own = { direction: "outgoing" as const, authorKeyB64: base64Encode(key(10)) };
    expect(historyPageRowAuthored(core, own, retired, current)).toBe(own);
    const none = { direction: "incoming" as const, authorKeyB64: null };
    expect(historyPageRowAuthored(core, none, retired, current)).toBe(none);
    const noCurrent = { direction: "incoming" as const, authorKeyB64: base64Encode(key(10)) };
    expect(historyPageRowAuthored(core, noCurrent, retired, null)).toBe(noCurrent);
  });
});
