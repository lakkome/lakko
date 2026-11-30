// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * ADR-0078 section 7 (as built 2026-11-30) - the reset filter: how this
 * device learns, within a period, that a person it holds has reset their
 * account keys, without asking the server about anyone.
 *
 * Every period (`resetFilterPeriodSecs()`, 60 s) the transparency service
 * publishes one filter over the `account_username_hash` of every account
 * that reset in it, committed by a leaf of the witnessed KT log and chained
 * from period to period. While the app is in the foreground this device
 * fetches the periods after the head it holds (`/since/{period}`, or
 * `/latest` when it holds none), verifies them against the pinned operator
 * key and witness quorum (`verifyResetFilterBatch`), keeps the new head per
 * account, and tests the hash of every person it holds a pin or a verified
 * binding for. A hit runs the ordinary identity check of that person at once
 * (the ADR-0073 R.2 check that accepts a sealed reset). Every client asks
 * for the same range with no account in it, so the server learns nothing
 * about who is whose contact (CLAUDE.md scale requirement: no per-contact
 * polling).
 *
 * A head older than the filters cover (`checkContactsOnce`, 7 days) runs the
 * check once for every person instead, then starts again at the newest
 * period. A verification refusal keeps the held head and leaves the lazy
 * checks (opening a one-to-one, before a send) as the only detection until a
 * later batch verifies; it is logged without identifiers.
 *
 * This module is the pass over injected ports; the app wires them in
 * `chat/BackgroundReceiveContext.tsx`.
 */

/** The head this device holds: the newest verified period and its chain. */
export interface ResetFilterHead {
  readonly period: bigint;
  readonly chain: Uint8Array;
}

/** A verified batch, as the pass reads it (`ResetFilterResult` of the core). */
export interface VerifiedResetFilters {
  readonly headPeriod: bigint;
  readonly headChain: Uint8Array;
  readonly more: boolean;
  /** Indexes of the given 32-byte hashes (concatenated) that hit. */
  hits(usernameHashes: Uint8Array): Uint32Array;
}

/** One person the filter is tested for. */
export interface ResetFilterPerson {
  /** Standard base64 of the 16-byte account id. */
  readonly accountIdB64: string;
  /** `account_username_hash` of the account id (32 bytes). */
  readonly usernameHash: Uint8Array;
}

/** What the pass needs from the app. */
export interface ResetFilterPorts {
  /** Unix milliseconds. */
  now(): number;
  readHead(): ResetFilterHead | null;
  writeHead(head: ResetFilterHead): void;
  /** `resetFilterCatchUp` of the core. */
  catchUp(heldPeriod: bigint | null, nowUnixSecs: bigint): { readonly kind: string; readonly since: bigint | undefined };
  /** The served batch from `since` (`null`: the newest period alone), or
   *  `null` when no period has closed yet. Throws on a network failure. */
  fetchBatch(since: bigint | null): Promise<Uint8Array | null>;
  /** `verifyResetFilterBatch` with the pinned keys. Throws
   *  `resetFilter.<code>: <reason>` on a refusal. */
  verify(batch: Uint8Array, held: ResetFilterHead | null, nowUnixSecs: bigint): VerifiedResetFilters;
  /** Every person to test. */
  people(): ResetFilterPerson[];
  /** The identity check of one person. Never throws. */
  check(accountIdB64: string): Promise<void>;
  log(line: string): void;
}

/** What one pass did, for the tests and the log. */
export type ResetFilterPassResult =
  | { readonly kind: "checked"; readonly hits: number; readonly rounds: number }
  | { readonly kind: "checked-everyone"; readonly people: number }
  | { readonly kind: "not-yet" }
  | { readonly kind: "refused"; readonly code: string }
  | { readonly kind: "unreachable" };

/** At most this many batches per pass (each up to 1440 periods, chosen). */
export const RESET_FILTER_MAX_ROUNDS = 32;

/** The code of a core refusal (`resetFilter.<code>: ...`), else `error`. */
export function resetFilterRefusalCode(err: unknown): string {
  const message = err instanceof Error ? err.message : typeof err === "string" ? err : "";
  const m = /^resetFilter\.([A-Za-z]+):/.exec(message);
  return m?.[1] ?? "error";
}

function concatHashes(people: readonly ResetFilterPerson[]): Uint8Array {
  const out = new Uint8Array(people.length * 32);
  people.forEach((p, i) => out.set(p.usernameHash, i * 32));
  return out;
}

/**
 * One pass: catch up from the held head to the newest period, test every
 * person against each new period's filter, keep the new head. Hits run the
 * identity check of that person, once per pass. Never throws.
 */
export async function runResetFilterPass(ports: ResetFilterPorts): Promise<ResetFilterPassResult> {
  const nowSecs = (): bigint => BigInt(Math.max(0, Math.floor(ports.now() / 1000)));
  let held = ports.readHead();
  const step = ports.catchUp(held?.period ?? null, nowSecs());
  let checkedEveryone = 0;
  if (step.kind === "check-contacts-once") {
    // Absent longer than the filters cover: every person is checked once,
    // then the device starts again at the newest period.
    const everyone = ports.people();
    for (const p of everyone) await ports.check(p.accountIdB64);
    checkedEveryone = everyone.length;
    held = null;
  } else if (step.kind === "start-at-head") {
    held = null;
  }
  const people = checkedEveryone > 0 ? [] : ports.people().filter((p) => p.usernameHash.length === 32);
  const hashes = concatHashes(people);
  const hit = new Set<string>();
  let rounds = 0;
  for (; rounds < RESET_FILTER_MAX_ROUNDS; rounds += 1) {
    let batch: Uint8Array | null;
    try {
      batch = await ports.fetchBatch(held?.period ?? null);
    } catch {
      return { kind: "unreachable" };
    }
    if (batch === null) return { kind: "not-yet" };
    let result: VerifiedResetFilters;
    try {
      result = ports.verify(batch, held, nowSecs());
    } catch (err) {
      const code = resetFilterRefusalCode(err);
      ports.log(`[reset-filter] a batch was refused (${code}); the lazy identity checks stay`);
      return { kind: "refused", code };
    }
    if (people.length > 0) {
      for (const i of result.hits(hashes)) {
        const p = people[i];
        if (p !== undefined) hit.add(p.accountIdB64);
      }
    }
    held = { period: result.headPeriod, chain: result.headChain };
    ports.writeHead(held);
    if (!result.more) break;
  }
  for (const accountIdB64 of hit) await ports.check(accountIdB64);
  if (hit.size > 0) ports.log(`[reset-filter] ${hit.size} held person(s) reset; checked`);
  if (checkedEveryone > 0) return { kind: "checked-everyone", people: checkedEveryone };
  return { kind: "checked", hits: hit.size, rounds: rounds + 1 };
}

// ---------- the persisted head, per account ---------------------------------

const HEAD_PREFIX = "lakko:reset-filter-head:";

/** The stored head of `accountIdB64`, or `null`. */
export function readResetFilterHead(storage: Pick<Storage, "getItem"> | undefined, accountIdB64: string): ResetFilterHead | null {
  try {
    const raw = storage?.getItem(HEAD_PREFIX + accountIdB64) ?? null;
    if (raw === null) return null;
    const p = JSON.parse(raw) as { period?: unknown; chainB64?: unknown };
    if (typeof p.period !== "string" || !/^[0-9]+$/.test(p.period) || typeof p.chainB64 !== "string") return null;
    const chain = Uint8Array.from(atob(p.chainB64), (c) => c.charCodeAt(0));
    if (chain.length !== 32) return null;
    return { period: BigInt(p.period), chain };
  } catch {
    return null;
  }
}

/** Keep the head of `accountIdB64`. A refused write (storage full, the
 *  account's stores sealed) is the next pass's to redo. */
export function writeResetFilterHead(
  storage: Pick<Storage, "setItem"> | undefined,
  accountIdB64: string,
  head: ResetFilterHead,
): void {
  try {
    storage?.setItem(
      HEAD_PREFIX + accountIdB64,
      JSON.stringify({ period: head.period.toString(), chainB64: btoa(String.fromCharCode(...head.chain)) }),
    );
  } catch {
    /* the next pass writes it again */
  }
}

/** Sign-out and Forget device. */
export function clearResetFilterHead(storage: Pick<Storage, "removeItem"> | undefined, accountIdB64: string): void {
  try {
    storage?.removeItem(HEAD_PREFIX + accountIdB64);
  } catch {
    /* nothing held */
  }
}

// ---------- the schedule ----------------------------------------------------

/**
 * Run `run` every `periodMs` while the app is in the foreground, at once on
 * start, and once each time it comes back to the foreground; never two at
 * a time. Returns the stop. Timers and the foreground signal are injected
 * (the tests drive them).
 */
export function startResetFilterSchedule(deps: {
  readonly periodMs: number;
  visible(): boolean;
  run(): Promise<unknown>;
  every(fn: () => void, ms: number): () => void;
  onVisible(fn: () => void): () => void;
}): () => void {
  let inFlight = false;
  let stopped = false;
  const tick = (): void => {
    if (stopped || inFlight || !deps.visible()) return;
    inFlight = true;
    void deps
      .run()
      .catch(() => undefined)
      .finally(() => {
        inFlight = false;
      });
  };
  const stopTimer = deps.every(tick, deps.periodMs);
  const stopVisible = deps.onVisible(tick);
  tick();
  return () => {
    stopped = true;
    stopTimer();
    stopVisible();
  };
}
