// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * The `call ended` messages each conversation holds, by call link
 * (`docs/ux/call-links.md` section 3.1, ADR-0032 amendment 2026-12-01).
 *
 * A `call ended` message is not a timeline row: the receive loop files it
 * here at receipt (`chat/client.ts`, and the sweep verdict's path in
 * `contacts/client.ts`), for a chat that is open as much as for one that is
 * not, and the journal will not hand it over twice. The device that sends
 * one files its own here too, since its own echo never comes back.
 *
 * Per conversation and link only the EARLIEST message is kept: its DS row's
 * server time (`createdAt`) is the time the card shows, and later messages
 * for the same link change nothing (`earliestCallEnd` in the core is the same
 * minimum). The message id is kept so the standalone row can sit at the
 * message's place in the timeline.
 *
 * One sealed `account-kv` row per conversation (`callEnds:<groupIdB64>`), the
 * posture of `attach/content-store.ts`. Pure reducer + a small persistence
 * seam; the reducer is exported for tests.
 */
import { createSignal } from "solid-js";

import { registerAccountMemory } from "../auth/account-memory";
import { loadAccountJson, saveAccountJson } from "../storage/account-kv";

/** The earliest `call ended` message of one link in one conversation. */
export interface CallEndRecord {
  /** The DS message id of that message. */
  readonly messageId: number;
  /** Its DS row's `created_at` (ISO), the call's end as shown. */
  readonly createdAt: string;
}

/** Per link id (the 8-character `/c/` ledger id). */
export type CallEnds = Readonly<Record<string, CallEndRecord>>;

export const NO_CALL_ENDS: CallEnds = {};

const LINK_ID = /^[A-Za-z0-9_-]{8}$/;

/** Whether `id` has the shape of a call link's ledger id. */
export function isLinkIdShape(id: string): boolean {
  return LINK_ID.test(id);
}

function millis(iso: string): number | null {
  const t = Date.parse(iso);
  return Number.isNaN(t) ? null : t;
}

/**
 * File one `call ended` message: kept when it is the first for its link, or
 * earlier than the one held (a tie goes to the lower message id). Anything
 * else returns `state` itself, so a caller can tell nothing changed. A
 * malformed link id or an unparseable time is never filed.
 */
export function withCallEnd(state: CallEnds, linkId: string, record: CallEndRecord): CallEnds {
  if (!isLinkIdShape(linkId)) return state;
  const at = millis(record.createdAt);
  if (at === null || !Number.isFinite(record.messageId)) return state;
  const held = state[linkId];
  if (held !== undefined) {
    const heldAt = millis(held.createdAt);
    if (heldAt !== null) {
      if (heldAt < at) return state;
      if (heldAt === at && held.messageId <= record.messageId) return state;
    }
  }
  return { ...state, [linkId]: { messageId: record.messageId, createdAt: record.createdAt } };
}

/** A stored row back as `CallEnds`; anything not shaped like one is left out. */
export function callEndsFromStored(raw: unknown): CallEnds {
  if (raw === null || typeof raw !== "object" || Array.isArray(raw)) return NO_CALL_ENDS;
  let out: CallEnds = NO_CALL_ENDS;
  for (const [linkId, value] of Object.entries(raw as Record<string, unknown>)) {
    if (value === null || typeof value !== "object") continue;
    const v = value as { messageId?: unknown; createdAt?: unknown };
    if (typeof v.messageId !== "number" || typeof v.createdAt !== "string") continue;
    out = withCallEnd(out, linkId, { messageId: v.messageId, createdAt: v.createdAt });
  }
  return out;
}

// ----- the live store ---------------------------------------------------

const ROW = (groupIdB64: string): string => `callEnds:${groupIdB64}`;

const [version, setVersion] = createSignal(0);
let account: string | null = null;
const memory = new Map<string, CallEnds>();
const loading = new Map<string, Promise<CallEnds>>();
const writes = new Map<string, Promise<void>>();

/** The account whose rows are read; switching drops everything in memory. */
export function bindCallEndsAccount(accountId: string | null): void {
  if (account === accountId) return;
  account = accountId;
  memory.clear();
  loading.clear();
  setVersion((v) => v + 1);
}

/** Read a conversation's call ends (loads once). */
export async function loadCallEnds(groupIdB64: string): Promise<CallEnds> {
  const have = memory.get(groupIdB64);
  if (have !== undefined) return have;
  const pending = loading.get(groupIdB64);
  if (pending !== undefined) return pending;
  const acct = account;
  const p = (async (): Promise<CallEnds> => {
    if (acct === null) return NO_CALL_ENDS;
    try {
      const value = callEndsFromStored(await loadAccountJson(acct, ROW(groupIdB64)));
      if (account === acct && !memory.has(groupIdB64)) {
        memory.set(groupIdB64, value);
        setVersion((v) => v + 1);
      }
      return memory.get(groupIdB64) ?? value;
    } catch {
      return NO_CALL_ENDS;
    } finally {
      loading.delete(groupIdB64);
    }
  })();
  loading.set(groupIdB64, p);
  return p;
}

/** The in-memory value, reactive. `undefined` until {@link loadCallEnds}
 *  ran for the conversation. */
export function callEndsOf(groupIdB64: string): CallEnds | undefined {
  version();
  return memory.get(groupIdB64);
}

/** File one `call ended` message and persist; serial per conversation so two
 *  receives never write over each other. Never throws. */
export async function recordCallEnd(
  groupIdB64: string,
  linkId: string,
  record: CallEndRecord,
): Promise<void> {
  const before = writes.get(groupIdB64) ?? Promise.resolve();
  const run = before.then(async () => {
    const current = await loadCallEnds(groupIdB64);
    const next = withCallEnd(current, linkId, record);
    if (next === current) return;
    memory.set(groupIdB64, next);
    setVersion((v) => v + 1);
    const acct = account;
    if (acct === null) return;
    try {
      await saveAccountJson(acct, ROW(groupIdB64), next);
    } catch (err) {
      console.warn("[call-ended] row not saved", err instanceof Error ? err.name : "unknown");
    }
  });
  const settled = run.catch(() => undefined);
  writes.set(groupIdB64, settled);
  await settled;
}

registerAccountMemory("call-ends", (ids) => {
  if (account !== null && ids.includes(account)) bindCallEndsAccount(null);
});
