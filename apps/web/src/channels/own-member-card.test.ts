// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import { describe, expect, it, vi } from "vitest";

vi.mock("../wasm", () => ({ loadWasm: async () => ({}) }));

import { readerCardTargets } from "./own-member-card";

const keys = (n: number) => ({ public: new Uint8Array(32).fill(n), secret: new Uint8Array(32).fill(n + 1) });

describe("readerCardTargets (2026-11-29)", () => {
  it("every channel this device reads, at its newest held epoch, not the ones it publishes to", () => {
    const seed1 = new Uint8Array(32).fill(1);
    const seed4 = new Uint8Array(32).fill(4);
    const targets = readerCardTargets({
      subscriberKeys: new Map([
        ["bb", keys(1)],
        ["aa", keys(2)],
        ["pp", keys(3)],
        ["ww", keys(4)],
      ]),
      seeds: new Map([
        ["aa", new Map([[1, seed1], [4, seed4]])],
        ["bb", new Map([[0, seed1]])],
        ["pp", new Map([[0, seed1]])],
      ]),
      publishing: new Set(["pp"]),
      reading: (id) => id !== "ww",
    });
    expect(targets.map((t) => [t.idHex, t.epoch])).toEqual([
      ["aa", 4],
      ["bb", 0],
    ]);
    expect(targets[0]!.seed).toBe(seed4);
  });

  it("a channel waiting to be let in (no seed) has no card yet", () => {
    expect(
      readerCardTargets({
        subscriberKeys: new Map([["aa", keys(1)]]),
        seeds: new Map(),
        publishing: new Set(),
        reading: () => true,
      }),
    ).toEqual([]);
  });
});
