// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * UX 16.11 (extended 2026-11-28): the row of an account that started over
 * is offered in no people picker (`offeredInPickers`,
 * `pickerRowsWithoutStartedOver`, `loadPickerContacts`); the new account and
 * every other contact are; Contacts itself keeps the row.
 */
import { afterEach, beforeEach, describe, expect, it } from "vitest";

import { contactRows, type ContactCandidate } from "../chat/add-members";
import {
  accountIdB64OfHex,
  adoptStartedOver,
  bindContactsAccount,
  loadAccepted,
  loadPickerContacts,
  loadStartedOverKeys,
  recordStartedOver,
  setPin,
  upsertAccepted,
} from "./local-store";
import { offeredInPickers, pickerRowsWithoutStartedOver } from "./started-over";

class MemoryStorage {
  private map = new Map<string, string>();
  getItem(k: string): string | null {
    return this.map.has(k) ? (this.map.get(k) as string) : null;
  }
  setItem(k: string, v: string): void {
    this.map.set(k, String(v));
  }
  removeItem(k: string): void {
    this.map.delete(k);
  }
  clear(): void {
    this.map.clear();
  }
  get length(): number {
    return this.map.size;
  }
  key(i: number): string | null {
    return Array.from(this.map.keys())[i] ?? null;
  }
}

const OWNER = "b3duZXItYWNjb3VudC0wMDAwMA==";
const ANNA_HEX = "0123456789abcdef0123456789abcdef";
const ANNA = accountIdB64OfHex(ANNA_HEX) as string;
const OLD = "b2xkLWtleQ==";
const NEW = "bmV3LWtleQ==";
const BOB = "Ym9iLWtleQ==";

beforeEach(() => {
  (globalThis as unknown as { localStorage: Storage }).localStorage =
    new MemoryStorage() as unknown as Storage;
  bindContactsAccount(OWNER);
  setPin(ANNA, OLD, 0, undefined, { keyGeneration: 1 });
  upsertAccepted({ signaturePubkeyB64: OLD, displayName: "", acceptedAtMs: 1, accountIdHex: ANNA_HEX });
  upsertAccepted({ signaturePubkeyB64: BOB, displayName: "", acceptedAtMs: 1 });
});
afterEach(() => {
  bindContactsAccount(null);
  delete (globalThis as unknown as { localStorage?: Storage }).localStorage;
});

function startOver(): void {
  recordStartedOver({
    accountIdB64: ANNA,
    heldKeyB64: OLD,
    newKeyB64: NEW,
    keyGeneration: 2,
    signedAtMs: 1_700_000_000_000,
    nowMs: 1_700_000_500_000,
  });
}

describe("offeredInPickers", () => {
  it("refuses exactly the keys an account left behind", () => {
    const leftBehind = new Set([OLD]);
    expect(offeredInPickers(OLD, leftBehind)).toBe(false);
    expect(offeredInPickers(NEW, leftBehind)).toBe(true);
    expect(offeredInPickers(BOB, new Map())).toBe(true);
    expect(pickerRowsWithoutStartedOver([OLD, BOB, NEW], (k) => k, leftBehind)).toEqual([BOB, NEW]);
  });
});

describe("loadPickerContacts", () => {
  it("offers every contact while nobody started over", () => {
    expect(loadPickerContacts().map((c) => c.signaturePubkeyB64)).toEqual([OLD, BOB]);
  });

  it("drops the old row once the account started over, and offers the new account once accepted", () => {
    startOver();
    expect(loadPickerContacts().map((c) => c.signaturePubkeyB64)).toEqual([BOB]);
    adoptStartedOver(ANNA, NEW, 1_700_001_000_000);
    upsertAccepted({ signaturePubkeyB64: NEW, displayName: "", acceptedAtMs: 2, accountIdHex: ANNA_HEX });
    expect(loadPickerContacts().map((c) => c.signaturePubkeyB64)).toEqual([BOB, NEW]);
    // Contacts itself keeps the old row.
    expect(loadAccepted().map((c) => c.signaturePubkeyB64)).toEqual([OLD, BOB, NEW]);
  });
});

describe("the Add members picker (add to a group)", () => {
  it("offers no row of an account that started over", () => {
    startOver();
    const candidates: ContactCandidate[] = loadAccepted().map((c) => ({
      keyB64: c.signaturePubkeyB64,
      accountIdHex: c.accountIdHex ?? ANNA_HEX,
      name: c.signaturePubkeyB64,
      username: null,
    }));
    const offered = pickerRowsWithoutStartedOver(candidates, (c) => c.keyB64, loadStartedOverKeys());
    const rows = contactRows(offered, "", { memberKeysB64: new Set(), pendingKeysB64: new Set(), ownKeyB64: null }, () => true);
    expect(rows.map((r) => r.contact.keyB64)).toEqual([BOB]);
  });
});
