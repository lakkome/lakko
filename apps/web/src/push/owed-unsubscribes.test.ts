// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * 2026-12-04 — a wake for a subscription the signed-in account does not hold
 * (an account that used this browser before) shows nothing and is owed an
 * unsubscribe; the owed list keeps an id until push-gw answered. The worker's
 * inline copy of the rule (`recordForeignWake` in `public/sw.js`) is pinned
 * to the same shape by the source check at the end.
 */
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { describe, expect, it, vi } from "vitest";

import {
  OWED_DB_NAME,
  OWED_LIMIT,
  OWED_STORE,
  foreignSubscriptionHex,
  memoryOwedStore,
  oweAllForAccount,
  retryOwed,
} from "./owed-unsubscribes";

vi.mock("./group-routing-store", () => ({
  listRoutesForAccount: async (accountId: string) =>
    accountId === "ACCT"
      ? [{ subIdHex: "d".repeat(32) }, { subIdHex: undefined }, { subIdHex: "e".repeat(32) }]
      : [],
}));

const MINE = "a".repeat(32);
const THEIRS = "b".repeat(32);

describe("foreignSubscriptionHex", () => {
  const held = (): string[] => [MINE];
  it("the signed-in account's own subscription is not foreign", () => {
    expect(foreignSubscriptionHex(MINE, "ACCT", held)).toBeNull();
  });
  it("another account's subscription is foreign", () => {
    expect(foreignSubscriptionHex(THEIRS.toUpperCase(), "ACCT", held)).toBe(THEIRS);
  });
  it("with no account signed in every well-formed wake is foreign", () => {
    expect(foreignSubscriptionHex(MINE, null, held)).toBe(MINE);
  });
  it("a wake without a well-formed s names nothing", () => {
    expect(foreignSubscriptionHex("zz", null, held)).toBeNull();
    expect(foreignSubscriptionHex(undefined, "ACCT", held)).toBeNull();
  });
});

describe("oweAllForAccount", () => {
  it("owes every subscription id of the account's route rows, sending nothing", async () => {
    const store = memoryOwedStore();
    await oweAllForAccount("ACCT", store);
    expect(new Set(await store.all())).toEqual(new Set(["d".repeat(32), "e".repeat(32)]));
  });
});

describe("retryOwed", () => {
  it("keeps what failed, drops what push-gw answered, never sends the signed-in account's own", async () => {
    const store = memoryOwedStore();
    const c = "c".repeat(32);
    await store.add([MINE, THEIRS, c], 1);
    const sent: string[] = [];
    await retryOwed(store, new Set([c]), async (hex) => {
      sent.push(hex);
      if (hex === THEIRS) throw new Error("offline");
    });
    expect(sent).toEqual([MINE, THEIRS]);
    expect(await store.all()).toEqual([THEIRS]);
    await retryOwed(store, new Set(), async () => undefined);
    expect(await store.all()).toEqual([]);
  });

  it("is bounded, the oldest dropped", async () => {
    const store = memoryOwedStore();
    for (let n = 0; n < OWED_LIMIT + 2; n++) {
      await store.add([n.toString(16).padStart(32, "0")], 1_000 + n);
    }
    const all = await store.all();
    expect(all.length).toBe(OWED_LIMIT);
    expect(all[0]).toBe((2).toString(16).padStart(32, "0"));
  });
});

describe("the worker records a foreign wake in the same database", () => {
  const sw = readFileSync(fileURLToPath(new URL("../../public/sw.js", import.meta.url)), "utf8");
  it("opens the owed database and store the page reads", () => {
    expect(sw).toContain(`indexedDB.open("${OWED_DB_NAME}", 1)`);
    expect(sw).toContain(`createObjectStore("${OWED_STORE}")`);
  });
  it("records before returning on a refused wake, and shows nothing", () => {
    const handle = sw.slice(sw.indexOf("async function handlePush"));
    const refused = handle.slice(0, handle.indexOf("// (a) Notify open tabs"));
    expect(refused).toContain("if (admission === null) {");
    expect(refused).toContain("await recordForeignWake(wake);");
    expect(refused).not.toContain("showNotification");
  });
});
