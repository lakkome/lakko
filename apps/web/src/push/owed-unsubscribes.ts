// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * push-gw subscription ids this browser owes an unsubscribe (ADR-0078;
 * 2026-12-04).
 *
 * push-gw keeps a row per subscription and knows no account, so a row whose
 * removal did not reach it (a sign-out offline, an account switch without a
 * sign-out, a rotation whose old-id removal timed out) keeps waking this
 * browser for an account that is no longer signed in here. Such an id is
 * owed: written here before the removal is tried, and taken out only when
 * push-gw answered, by whichever account is signed in next.
 *
 * Device-level, not any account's: its own IndexedDB database
 * (`lakko-push-owed`), which no account wipe touches. The service worker
 * writes to it too, for a wake whose subscription the signed-in account does
 * not hold (`recordForeignWake` in `public/sw.js`, which opens the same
 * database and store with the same version). One row per id (key = the
 * lowercase hex, value = `{ at }`, Unix ms); at most {@link OWED_LIMIT} rows,
 * the oldest dropped past it.
 */

import { listRoutesForAccount } from "./group-routing-store";

/** Database and store names; `public/sw.js` repeats them. */
export const OWED_DB_NAME = "lakko-push-owed";
export const OWED_STORE = "owed";
const OWED_DB_VERSION = 1;

/** Chosen, not measured: far above what one browser accumulates. */
export const OWED_LIMIT = 256;

/** What the retry needs from the list. */
export interface OwedStore {
  /** Every owed id (lowercase hex), oldest first. */
  all(): Promise<string[]>;
  /** Record ids (hex; malformed ones ignored). */
  add(hexes: readonly string[], nowMs?: number): Promise<void>;
  /** push-gw answered: the id is no longer owed. */
  remove(hex: string): Promise<void>;
}

/** Trimmed, lowercase, exactly 32 hex digits; `null` otherwise. */
export function normaliseSubIdHex(hex: unknown): string | null {
  if (typeof hex !== "string") return null;
  const s = hex.trim().toLowerCase();
  return /^[0-9a-f]{32}$/.test(s) ? s : null;
}

/**
 * The wake's `s` when it is a well-formed subscription id that no account
 * signed in here holds: no account is bound, or none of the bound account's
 * route rows carries it. `null` otherwise (a wake without a well-formed `s`
 * names nothing to unsubscribe). Mirrors `foreignSubscriptionHex` in
 * `public/sw.js`.
 */
export function foreignSubscriptionHex(
  wakeSubHex: unknown,
  boundAccountId: string | null,
  heldIds: (accountId: string) => readonly string[],
): string | null {
  const presented = normaliseSubIdHex(wakeSubHex);
  if (presented === null) return null;
  if (boundAccountId === null || boundAccountId.length === 0) return presented;
  const held = heldIds(boundAccountId).map(normaliseSubIdHex);
  return held.includes(presented) ? null : presented;
}

/**
 * Send the unsubscribe of each owed id, one after another. Each id leaves the
 * list only when `unsubscribe` resolved (push-gw answered, whether or not it
 * still had the row); a failure keeps it for the next run. An id the
 * signed-in account holds now is never sent: it leaves the list unsent.
 */
export async function retryOwed(
  store: OwedStore,
  heldBySignedIn: ReadonlySet<string>,
  unsubscribe: (hex: string) => Promise<void>,
): Promise<void> {
  const seen = new Set<string>();
  for (const hex of await store.all()) {
    if (seen.has(hex)) continue;
    seen.add(hex);
    if (heldBySignedIn.has(hex)) {
      await store.remove(hex);
      continue;
    }
    try {
      await unsubscribe(hex);
      await store.remove(hex);
    } catch {
      // eslint-disable-next-line no-console
      console.warn("push unsubscribe failed; kept for the next run");
    }
  }
}

/** An in-memory list, for the tests. */
export function memoryOwedStore(): OwedStore & { rows: Map<string, number> } {
  const rows = new Map<string, number>();
  return {
    rows,
    async all() {
      return [...rows.entries()].sort((a, b) => a[1] - b[1] || (a[0] < b[0] ? -1 : 1)).map(([h]) => h);
    },
    async add(hexes, nowMs = Date.now()) {
      for (const h of hexes) {
        const n = normaliseSubIdHex(h);
        if (n !== null && !rows.has(n)) rows.set(n, nowMs);
      }
      const all = await this.all();
      for (const h of all.slice(0, Math.max(0, all.length - OWED_LIMIT))) rows.delete(h);
    },
    async remove(hex) {
      rows.delete(hex);
    },
  };
}

function openOwedDb(): Promise<IDBDatabase> {
  return new Promise((resolve, reject) => {
    const req = indexedDB.open(OWED_DB_NAME, OWED_DB_VERSION);
    req.onupgradeneeded = (): void => {
      const db = req.result;
      if (!db.objectStoreNames.contains(OWED_STORE)) db.createObjectStore(OWED_STORE);
    };
    req.onsuccess = (): void => resolve(req.result);
    req.onerror = (): void => reject(req.error ?? new Error("indexedDB.open failed"));
  });
}

function done(tx: IDBTransaction): Promise<void> {
  return new Promise((resolve, reject) => {
    tx.oncomplete = (): void => resolve();
    tx.onerror = (): void => reject(tx.error ?? new Error("idb transaction failed"));
    tx.onabort = (): void => reject(tx.error ?? new Error("idb transaction aborted"));
  });
}

/** Where IndexedDB is absent (a test, a browser that refuses it), the list
 *  lives in this page's memory. */
const memoryFallback = memoryOwedStore();

/** The list in IndexedDB (in memory where IndexedDB is absent). */
export const idbOwedStore: OwedStore = {
  async all() {
    if (typeof indexedDB === "undefined") return memoryFallback.all();
    const db = await openOwedDb();
    try {
      const tx = db.transaction(OWED_STORE, "readonly");
      const store = tx.objectStore(OWED_STORE);
      const keysReq = store.getAllKeys();
      const valuesReq = store.getAll();
      await done(tx);
      const keys = keysReq.result as IDBValidKey[];
      const values = valuesReq.result as Array<{ at?: unknown }>;
      return keys
        .map((k, i) => ({ hex: normaliseSubIdHex(k), at: typeof values[i]?.at === "number" ? (values[i].at as number) : 0 }))
        .filter((r): r is { hex: string; at: number } => r.hex !== null)
        .sort((a, b) => a.at - b.at || (a.hex < b.hex ? -1 : 1))
        .map((r) => r.hex);
    } finally {
      db.close();
    }
  },
  async add(hexes, nowMs = Date.now()) {
    if (typeof indexedDB === "undefined") return memoryFallback.add(hexes, nowMs);
    const fresh = hexes.map(normaliseSubIdHex).filter((h): h is string => h !== null);
    if (fresh.length === 0) return;
    const db = await openOwedDb();
    try {
      const tx = db.transaction(OWED_STORE, "readwrite");
      const store = tx.objectStore(OWED_STORE);
      for (const hex of fresh) {
        const req = store.get(hex);
        req.onsuccess = (): void => {
          if (req.result === undefined) store.put({ at: nowMs }, hex);
        };
      }
      await done(tx);
    } finally {
      db.close();
    }
    const all = await this.all();
    for (const hex of all.slice(0, Math.max(0, all.length - OWED_LIMIT))) await this.remove(hex);
  },
  async remove(hex) {
    if (typeof indexedDB === "undefined") return memoryFallback.remove(hex);
    const db = await openOwedDb();
    try {
      const tx = db.transaction(OWED_STORE, "readwrite");
      tx.objectStore(OWED_STORE).delete(hex);
      await done(tx);
    } finally {
      db.close();
    }
  },
};

/**
 * Record every subscription id `accountId` holds on this browser as owed an
 * unsubscribe, without sending anything: an account switch (the removals are
 * sent once the new account is bound) and the account wipe (before its route
 * rows go). Never throws.
 */
export async function oweAllForAccount(accountId: string, store: OwedStore = idbOwedStore): Promise<void> {
  let ids: string[] = [];
  try {
    ids = (await listRoutesForAccount(accountId)).map((r) => r.subIdHex ?? "");
  } catch (err) {
    // eslint-disable-next-line no-console
    console.warn("push owed list: routes unreadable", err);
  }
  try {
    await store.add(ids);
  } catch (err) {
    // eslint-disable-next-line no-console
    console.warn("push owed list: unwritable", err);
  }
}
