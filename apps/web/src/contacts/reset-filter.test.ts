// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/** ADR-0078 section 7 (2026-11-30) - the reset filter pass and its schedule. */
import { beforeAll, describe, expect, it } from "vitest";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

import init, * as core from "../../wasm/lakko_ffi_wasm";
import {
  readResetFilterHead,
  resetFilterRefusalCode,
  runResetFilterPass,
  startResetFilterSchedule,
  writeResetFilterHead,
  type ResetFilterHead,
  type ResetFilterPorts,
  type VerifiedResetFilters,
} from "./reset-filter";

beforeAll(async () => {
  const path = fileURLToPath(new URL("../../wasm/lakko_ffi_wasm_bg.wasm", import.meta.url));
  await init({ module_or_path: readFileSync(path) });
});

const hash = (n: number): Uint8Array => new Uint8Array(32).fill(n);

/** A served batch is its index; `verify` answers from `batches`. */
interface FakeBatch {
  readonly headPeriod: bigint;
  readonly more: boolean;
  /** The first byte of the hashes that hit. */
  readonly resetBytes: readonly number[];
}

function fakePorts(input: {
  head: ResetFilterHead | null;
  batches: FakeBatch[];
  people?: { accountIdB64: string; usernameHash: Uint8Array }[];
  catchUpKind?: string;
  refuse?: string;
}): { ports: ResetFilterPorts; fetched: (bigint | null)[]; checked: string[]; lines: string[]; head: () => ResetFilterHead | null } {
  let head = input.head;
  const fetched: (bigint | null)[] = [];
  const checked: string[] = [];
  const lines: string[] = [];
  let next = 0;
  const ports: ResetFilterPorts = {
    now: () => 1_000_000,
    readHead: () => head,
    writeHead: (h) => {
      head = h;
    },
    catchUp: (held) => ({
      kind: input.catchUpKind ?? (held === null ? "start-at-head" : "filters"),
      since: held ?? undefined,
    }),
    fetchBatch: async (since) => {
      fetched.push(since);
      const i = next++;
      return i < input.batches.length ? Uint8Array.of(i) : null;
    },
    verify: (batch): VerifiedResetFilters => {
      if (input.refuse !== undefined) throw new Error(`resetFilter.${input.refuse}: refused`);
      const b = input.batches[batch[0]!]!;
      return {
        headPeriod: b.headPeriod,
        headChain: hash(Number(b.headPeriod % 200n)),
        more: b.more,
        hits: (hashes) => {
          const out: number[] = [];
          for (let i = 0; i * 32 < hashes.length; i += 1) {
            if (b.resetBytes.includes(hashes[i * 32]!)) out.push(i);
          }
          return Uint32Array.from(out);
        },
      };
    },
    people: () =>
      input.people ?? [
        { accountIdB64: "alice", usernameHash: hash(1) },
        { accountIdB64: "bob", usernameHash: hash(2) },
      ],
    check: async (id) => {
      checked.push(id);
    },
    log: (l) => lines.push(l),
  };
  return { ports, fetched, checked, lines, head: () => head };
}

describe("the reset filter pass (R1)", () => {
  it("with no head it starts at the newest period, keeps the head and checks a hit at once", async () => {
    const f = fakePorts({ head: null, batches: [{ headPeriod: 50n, more: false, resetBytes: [2] }] });
    const r = await runResetFilterPass(f.ports);
    expect(f.fetched).toEqual([null]);
    expect(f.checked).toEqual(["bob"]);
    expect(f.head()?.period).toBe(50n);
    expect(r).toEqual({ kind: "checked", hits: 1, rounds: 1 });
  });

  it("asks from the held period, follows `more`, and checks each person once", async () => {
    const f = fakePorts({
      head: { period: 10n, chain: hash(0) },
      batches: [
        { headPeriod: 40n, more: true, resetBytes: [1] },
        { headPeriod: 41n, more: false, resetBytes: [1, 2] },
      ],
    });
    await runResetFilterPass(f.ports);
    expect(f.fetched).toEqual([10n, 40n]);
    expect([...f.checked].sort()).toEqual(["alice", "bob"]);
    expect(f.head()?.period).toBe(41n);
  });

  it("a miss checks nobody", async () => {
    const f = fakePorts({ head: { period: 10n, chain: hash(0) }, batches: [{ headPeriod: 11n, more: false, resetBytes: [] }] });
    await runResetFilterPass(f.ports);
    expect(f.checked).toEqual([]);
  });

  it("a refused batch keeps the held head, checks nobody and logs no identifier", async () => {
    const held = { period: 10n, chain: hash(0) };
    const f = fakePorts({ head: held, batches: [{ headPeriod: 11n, more: false, resetBytes: [1] }], refuse: "forkedChain" });
    expect(await runResetFilterPass(f.ports)).toEqual({ kind: "refused", code: "forkedChain" });
    expect(f.head()).toBe(held);
    expect(f.checked).toEqual([]);
    expect(f.lines).toEqual(["[reset-filter] a batch was refused (forkedChain); the lazy identity checks stay"]);
  });

  it("after an absence longer than the filters cover, everyone is checked once and the head starts anew", async () => {
    const f = fakePorts({
      head: { period: 10n, chain: hash(0) },
      catchUpKind: "check-contacts-once",
      batches: [{ headPeriod: 20_000n, more: false, resetBytes: [1] }],
    });
    expect(await runResetFilterPass(f.ports)).toEqual({ kind: "checked-everyone", people: 2 });
    expect(f.checked).toEqual(["alice", "bob"]);
    expect(f.fetched).toEqual([null]);
    expect(f.head()?.period).toBe(20_000n);
  });

  it("no period closed yet, or no network, changes nothing", async () => {
    const f = fakePorts({ head: null, batches: [] });
    expect(await runResetFilterPass(f.ports)).toEqual({ kind: "not-yet" });
    const g = fakePorts({ head: null, batches: [] });
    g.ports.fetchBatch = async () => {
      throw new TypeError("offline");
    };
    expect(await runResetFilterPass(g.ports)).toEqual({ kind: "unreachable" });
    expect(g.head()).toBeNull();
  });

  it("the core's catch-up rule and refusal codes as the pass reads them", () => {
    const now = 1_800_000_000n;
    const period = core.resetFilterPeriodAt(now);
    const startAtHead = core.resetFilterCatchUp(undefined, now);
    expect(startAtHead.kind).toBe("start-at-head");
    const filters = core.resetFilterCatchUp(period - 5n, now);
    expect(filters.kind).toBe("filters");
    expect(filters.since).toBe(period - 5n);
    const longAway = core.resetFilterCatchUp(period - core.resetFilterMaxAbsencePeriods() - 2n, now);
    expect(longAway.kind).toBe("check-contacts-once");
    let code = "";
    try {
      core.verifyResetFilterBatch(new Uint8Array([1, 2, 3]), undefined, undefined, new Uint8Array(32), new Uint8Array(0), 0, now);
    } catch (err) {
      code = resetFilterRefusalCode(err);
    }
    expect(code).not.toBe("");
    expect(code).not.toBe("error");
  });

  it("the held head round-trips through storage, per account", () => {
    const m = new Map<string, string>();
    const storage = { getItem: (k: string) => m.get(k) ?? null, setItem: (k: string, v: string) => void m.set(k, v) };
    writeResetFilterHead(storage, "acct", { period: 123n, chain: hash(7) });
    const back = readResetFilterHead(storage, "acct");
    expect(back?.period).toBe(123n);
    expect(Array.from(back!.chain)).toEqual(Array.from(hash(7)));
    expect(readResetFilterHead(storage, "other")).toBeNull();
  });
});

describe("the reset filter schedule (R1)", () => {
  function harness(visible: { value: boolean }) {
    let timerFn: (() => void) | null = null;
    let visibleFn: (() => void) | null = null;
    const pending: (() => void)[] = [];
    let runs = 0;
    const stop = startResetFilterSchedule({
      periodMs: 60_000,
      visible: () => visible.value,
      run: () => {
        runs += 1;
        return new Promise<void>((resolve) => pending.push(resolve));
      },
      every: (fn) => {
        timerFn = fn;
        return () => {
          timerFn = null;
        };
      },
      onVisible: (fn) => {
        visibleFn = fn;
        return () => {
          visibleFn = null;
        };
      },
    });
    return {
      tick: () => timerFn?.(),
      becomeVisible: () => visibleFn?.(),
      finish: async () => {
        pending.shift()?.();
        await Promise.resolve();
        await Promise.resolve();
      },
      runs: () => runs,
      stop,
    };
  }

  it("runs at once, every period while in front, never two at a time", async () => {
    const h = harness({ value: true });
    expect(h.runs()).toBe(1);
    h.tick();
    expect(h.runs()).toBe(1);
    await h.finish();
    h.tick();
    expect(h.runs()).toBe(2);
    h.stop();
  });

  it("not in the background; once on coming back to the foreground", async () => {
    const visible = { value: false };
    const h = harness(visible);
    expect(h.runs()).toBe(0);
    h.tick();
    expect(h.runs()).toBe(0);
    visible.value = true;
    h.becomeVisible();
    expect(h.runs()).toBe(1);
    await h.finish();
    h.stop();
    h.tick();
    expect(h.runs()).toBe(1);
  });
});
