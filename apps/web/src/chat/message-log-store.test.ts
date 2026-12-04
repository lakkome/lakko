// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * A wiped account's message log is neither read nor written, and the device
 * key is not touched (ADR-0077): in the desktop app the host releases the key
 * at the wipe, so a late background write used to fail inside the cipher.
 */
import { afterEach, beforeEach, describe, expect, it } from "vitest";

import { FakeIndexedDb, MemoryStorage } from "../test/fake-storage";
import { resetAccountStoreGateForTests, sealAccountStoresForWipe } from "../auth/account-store-gate";
import type { DeviceCipher } from "../auth/device-cipher";
import { WebDeviceCipher } from "../auth/device-cipher";
import {
  MESSAGE_LOG_VERSION,
  deleteGroupFromMessageLog,
  deleteMessageLog,
  loadGroupFromMessageLog,
  loadMessageLog,
  loadMessageLogSide,
  loadMessageLogSummaries,
  resetMessageLogConversionForTests,
  saveMessageLog,
  setHeldInMessageLog,
  updateGroupInMessageLog,
  updateMessageLog,
  type MessageLogPayload,
  type PersistedGroup,
  type PersistedMessage,
} from "./message-log-store";
import { summarySlotOf } from "./message-log-summary";

const A = "QUFBQUFBQUFBQUFBQUFBQQ==";
const B = "QkJCQkJCQkJCQkJCQkJCQg==";

let idb: FakeIndexedDb;

/** A key that records every use and refuses it, like a released host handle. */
function releasedKey(): { key: DeviceCipher; uses: string[] } {
  const uses: string[] = [];
  const refuse = (name: string) => (): Promise<ArrayBuffer> => {
    uses.push(name);
    return Promise.reject(new Error("host device key: 400 handle"));
  };
  return { key: { encrypt: refuse("encrypt"), decrypt: refuse("decrypt") }, uses };
}

beforeEach(() => {
  const g = globalThis as unknown as Record<string, unknown>;
  g["localStorage"] = new MemoryStorage();
  idb = new FakeIndexedDb();
  g["indexedDB"] = idb;
  resetAccountStoreGateForTests();
  resetMessageLogConversionForTests();
});

afterEach(() => {
  const g = globalThis as unknown as Record<string, unknown>;
  delete g["localStorage"];
  delete g["indexedDB"];
  resetAccountStoreGateForTests();
});

describe("message log of a wiped account", () => {
  it("saves nothing and never uses the device key", async () => {
    sealAccountStoresForWipe([A]);
    const { key, uses } = releasedKey();
    await expect(saveMessageLog(A, key, { version: MESSAGE_LOG_VERSION, groups: {} })).resolves.toBeUndefined();
    expect(uses).toEqual([]);
  });

  it("an update neither reads nor writes", async () => {
    sealAccountStoresForWipe([A]);
    const { key, uses } = releasedKey();
    let mutated = false;
    await expect(
      updateMessageLog(A, key, () => {
        mutated = true;
        return { version: MESSAGE_LOG_VERSION, groups: {} };
      }),
    ).resolves.toBeUndefined();
    expect(mutated).toBe(false);
    expect(uses).toEqual([]);
  });
});

// ---------------------------------------------------------------------------
// Per-conversation records (docs/ux/storage.md section 8).
// ---------------------------------------------------------------------------

const DB = "lakko-message-log";

/** A working device key that counts its uses. */
async function countingKey(): Promise<{ key: DeviceCipher; counts: { encrypt: number; decrypt: number } }> {
  const raw = await crypto.subtle.generateKey({ name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]);
  const inner = new WebDeviceCipher(raw);
  const counts = { encrypt: 0, decrypt: 0 };
  return {
    counts,
    key: {
      encrypt: (iv, pt) => {
        counts.encrypt += 1;
        return inner.encrypt(iv, pt);
      },
      decrypt: (iv, ct) => {
        counts.decrypt += 1;
        return inner.decrypt(iv, ct);
      },
    },
  };
}

function msg(id: number, direction: PersistedMessage["direction"] = "incoming", extra: Partial<PersistedMessage> = {}): PersistedMessage {
  return {
    messageId: String(id),
    direction,
    text: `m${id}`,
    attachments: [],
    createdAt: new Date(1_700_000_000_000 + id * 1000).toISOString(),
    ...extra,
  };
}

function group(ids: readonly number[], extra: Partial<PersistedGroup> = {}): PersistedGroup {
  return { cursor: String(ids.length === 0 ? 0 : Math.max(...ids)), messages: ids.map((i) => msg(i)), ...extra };
}

/** The rows of `store` as `{ key, ciphertext }`. */
function rowsOf(store: string): { key: string; ciphertext: Uint8Array }[] {
  const s = idb.dbs.get(DB)?.stores.get(store);
  if (s === undefined) return [];
  return [...s.rows.values()].map((r) => ({
    key: JSON.stringify(r.key),
    ciphertext: (r.value as { ciphertext: Uint8Array }).ciphertext,
  }));
}

/** Seed a v1 database holding the old single row for `account`. */
async function seedLegacy(account: string, key: DeviceCipher, payload: MessageLogPayload): Promise<void> {
  if (!idb.dbs.has(DB)) {
    await new Promise<void>((resolve) => {
      const req = idb.open(DB, 1);
      req.onupgradeneeded = (): void => {
        (req.result as unknown as { createObjectStore(n: string, o: object): void }).createObjectStore("logs", {
          keyPath: "accountId",
        });
      };
      req.onsuccess = (): void => resolve();
    });
  }
  const iv = new Uint8Array(12).fill(7);
  const ct = new Uint8Array(await key.encrypt(iv, new TextEncoder().encode(JSON.stringify(payload))));
  const blob = new Uint8Array(12 + ct.length);
  blob.set(iv, 0);
  blob.set(ct, 12);
  idb.seed(DB, "logs", { accountId: account, ciphertext: blob });
}

describe("per-conversation message log", () => {
  it("writing one conversation reads and writes that conversation only", async () => {
    const { key, counts } = await countingKey();
    await saveMessageLog(A, key, {
      version: MESSAGE_LOG_VERSION,
      groups: { aa: group([1, 2]), bb: group([3]), cc: group([4, 5, 6]) },
    });
    const before = rowsOf("conversations");
    expect(before).toHaveLength(3);
    expect(rowsOf("summaries")).toHaveLength(3);

    counts.encrypt = 0;
    counts.decrypt = 0;
    await updateGroupInMessageLog(A, key, "bb", (slot) => ({
      ...(slot as PersistedGroup),
      messages: [...(slot?.messages ?? []), msg(7)],
      cursor: "7",
    }));
    // One record opened, one record and its summary sealed.
    expect(counts.decrypt).toBe(1);
    expect(counts.encrypt).toBe(2);
    const after = rowsOf("conversations");
    const changed = after.filter((r) => {
      const was = before.find((b) => b.key === r.key);
      return was === undefined || was.ciphertext.join() !== r.ciphertext.join();
    });
    expect(changed.map((r) => r.key)).toEqual([JSON.stringify([A, "bb"])]);
    expect((await loadGroupFromMessageLog(A, key, "bb"))?.messages.map((m) => m.messageId)).toEqual(["3", "7"]);
    expect((await loadGroupFromMessageLog(A, key, "aa"))?.messages.map((m) => m.messageId)).toEqual(["1", "2"]);
  });

  it("a whole-log update rewrites only the conversation that changed", async () => {
    const { key, counts } = await countingKey();
    await saveMessageLog(A, key, { version: MESSAGE_LOG_VERSION, groups: { aa: group([1]), bb: group([2]) } });
    const before = rowsOf("conversations");
    counts.encrypt = 0;
    await updateMessageLog(A, key, (current) => ({
      version: MESSAGE_LOG_VERSION,
      groups: { ...(current?.groups ?? {}), bb: group([2, 3]) },
    }));
    expect(counts.encrypt).toBe(2);
    const aa = rowsOf("conversations").find((r) => r.key === JSON.stringify([A, "aa"]));
    expect(aa?.ciphertext.join()).toBe(before.find((r) => r.key === JSON.stringify([A, "aa"]))?.ciphertext.join());
  });

  it("a whole-log update that leaves a conversation out drops it", async () => {
    const { key } = await countingKey();
    await saveMessageLog(A, key, { version: MESSAGE_LOG_VERSION, groups: { aa: group([1]), bb: group([2]) } });
    await updateMessageLog(A, key, (current) => ({
      version: MESSAGE_LOG_VERSION,
      groups: { aa: (current as MessageLogPayload).groups["aa"] as PersistedGroup },
    }));
    expect(Object.keys((await loadMessageLog(A, key))?.groups ?? {})).toEqual(["aa"]);
    expect(rowsOf("summaries").map((r) => r.key)).toEqual([JSON.stringify([A, "aa"])]);
  });

  it("the side lists live in the meta row and ride every whole-log write", async () => {
    const { key, counts } = await countingKey();
    await saveMessageLog(A, key, { version: MESSAGE_LOG_VERSION, groups: { aa: group([1]) } });
    counts.decrypt = 0;
    await setHeldInMessageLog(A, key, [{ conversationHex: "aa", heldAtMs: 1, text: "held", attachments: [] }]);
    // The meta row only: no conversation is opened.
    expect(counts.decrypt).toBe(1);
    await updateMessageLog(A, key, (current) => ({
      version: MESSAGE_LOG_VERSION,
      groups: { ...(current?.groups ?? {}), bb: group([2]) },
    }));
    expect((await loadMessageLogSide(A, key))?.held.map((h) => h.text)).toEqual(["held"]);
    expect((await loadMessageLog(A, key))?.held?.map((h) => h.text)).toEqual(["held"]);
  });

  it("the chat list reads summaries, which answer as the full slot does", async () => {
    const { key } = await countingKey();
    const big = group(
      Array.from({ length: 50 }, (_, i) => i + 1),
      { lastViewedMessageId: "40" },
    );
    await saveMessageLog(A, key, { version: MESSAGE_LOG_VERSION, groups: { aa: big } });
    const summaries = await loadMessageLogSummaries(A, key);
    expect(summaries["aa"]?.messages.map((m) => m.messageId)).toEqual(
      ["41", "42", "43", "44", "45", "46", "47", "48", "49", "50"],
    );
    expect(summaries["aa"]?.cursor).toBe("50");
    expect(summaries["aa"]).toEqual(summarySlotOf(big));
  });

  it("deleting one conversation drops its record and summary only", async () => {
    const { key } = await countingKey();
    await saveMessageLog(A, key, { version: MESSAGE_LOG_VERSION, groups: { aa: group([1]), bb: group([2]) } });
    expect(await deleteGroupFromMessageLog(A, key, "aa")).toBe(true);
    expect(await deleteGroupFromMessageLog(A, key, "aa")).toBe(false);
    expect(rowsOf("conversations").map((r) => r.key)).toEqual([JSON.stringify([A, "bb"])]);
    expect(rowsOf("summaries").map((r) => r.key)).toEqual([JSON.stringify([A, "bb"])]);
  });

  it("the wipe drops every row of the account and nothing of another", async () => {
    const { key } = await countingKey();
    await seedLegacy(A, key, { version: 5, groups: { zz: group([9]) } });
    // The legacy row stays unconverted for this test: the wipe must take it too.
    idb.seed(DB, "logs", { accountId: A, ciphertext: new Uint8Array(40) });
    await saveMessageLog(B, key, { version: MESSAGE_LOG_VERSION, groups: { aa: group([1]) } });
    await updateGroupInMessageLog(B, key, "bb", () => group([2]));
    // An A row in every new store, written directly so nothing converts.
    idb.seed(DB, "conversations", { accountId: A, groupIdHex: "aa", ciphertext: new Uint8Array(40) });
    idb.seed(DB, "summaries", { accountId: A, groupIdHex: "aa", ciphertext: new Uint8Array(40) });
    idb.seed(DB, "meta", { accountId: A, ciphertext: new Uint8Array(40) });
    await deleteMessageLog(A);
    for (const store of ["logs", "conversations", "summaries", "meta"]) {
      expect(rowsOf(store).filter((r) => r.key.includes(A)), store).toEqual([]);
    }
    expect(rowsOf("conversations").map((r) => r.key).sort()).toEqual(
      [JSON.stringify([B, "aa"]), JSON.stringify([B, "bb"])],
    );
    expect(rowsOf("meta").map((r) => r.key)).toEqual([JSON.stringify(B)]);
  });

  it("a sealed account's conversation write neither reads nor writes", async () => {
    sealAccountStoresForWipe([A]);
    const { key, uses } = releasedKey();
    let mutated = false;
    await updateGroupInMessageLog(A, key, "aa", () => {
      mutated = true;
      return group([1]);
    });
    expect(mutated).toBe(false);
    expect(uses).toEqual([]);
    expect(rowsOf("conversations")).toEqual([]);
  });
});

describe("one-time conversion of the old single row", () => {
  const legacyPayload = (): MessageLogPayload => ({
    version: 5,
    groups: {
      aa: group([1, 2, 3], { lastViewedMessageId: "2" }),
      bb: group([10, 11]),
    },
    held: [{ conversationHex: "aa", heldAtMs: 5, text: "waiting", attachments: [] }],
    outbox: [{ id: "o1" }],
  });

  it("splits the row into conversations, keeps the side lists, and deletes it", async () => {
    const { key } = await countingKey();
    await seedLegacy(A, key, legacyPayload());
    const log = await loadMessageLog(A, key);
    expect(log?.groups["aa"]?.messages.map((m) => m.messageId)).toEqual(["1", "2", "3"]);
    expect(log?.groups["aa"]?.lastViewedMessageId).toBe("2");
    expect(log?.groups["bb"]?.messages.map((m) => m.messageId)).toEqual(["10", "11"]);
    expect(log?.held?.map((h) => h.text)).toEqual(["waiting"]);
    expect(log?.outbox).toEqual([{ id: "o1" }]);
    expect(rowsOf("logs")).toEqual([]);
    expect(rowsOf("conversations")).toHaveLength(2);
    expect(Object.keys(await loadMessageLogSummaries(A, key)).sort()).toEqual(["aa", "bb"]);
  });

  it("a write before any read converts first, so no old message is lost", async () => {
    const { key } = await countingKey();
    await seedLegacy(A, key, legacyPayload());
    await updateGroupInMessageLog(A, key, "aa", (slot) => ({
      ...(slot as PersistedGroup),
      messages: [...(slot?.messages ?? []), msg(4)],
      cursor: "4",
    }));
    expect((await loadGroupFromMessageLog(A, key, "aa"))?.messages.map((m) => m.messageId)).toEqual([
      "1",
      "2",
      "3",
      "4",
    ]);
    expect((await loadGroupFromMessageLog(A, key, "bb"))?.messages.map((m) => m.messageId)).toEqual(["10", "11"]);
    expect(rowsOf("logs")).toEqual([]);
  });

  it("cut off after the records were written, a rerun merges without duplicates", async () => {
    const { key } = await countingKey();
    // The records a first run wrote, one of them already holding a newer row,
    // and the old row still there because the run stopped before its delete.
    await saveMessageLog(A, key, {
      version: MESSAGE_LOG_VERSION,
      groups: { aa: group([1, 2, 3, 4]) },
    });
    resetMessageLogConversionForTests();
    await seedLegacy(A, key, legacyPayload());
    const log = await loadMessageLog(A, key);
    expect(log?.groups["aa"]?.messages.map((m) => m.messageId)).toEqual(["1", "2", "3", "4"]);
    expect(log?.groups["aa"]?.lastViewedMessageId).toBe("2");
    expect(log?.groups["bb"]?.messages.map((m) => m.messageId)).toEqual(["10", "11"]);
    expect(rowsOf("logs")).toEqual([]);
  });

  it("a run that fails part way keeps the old row, and the next run completes", async () => {
    const { key, counts } = await countingKey();
    await seedLegacy(A, key, legacyPayload());
    let fail = true;
    const flaky: DeviceCipher = {
      encrypt: (iv, pt) => {
        // The second record's seal fails once.
        if (fail && counts.encrypt >= 2) {
          fail = false;
          return Promise.reject(new Error("disk"));
        }
        return key.encrypt(iv, pt);
      },
      decrypt: (iv, ct) => key.decrypt(iv, ct),
    };
    counts.encrypt = 0;
    await expect(loadMessageLog(A, flaky)).rejects.toThrow();
    expect(rowsOf("logs")).toHaveLength(1);
    const log = await loadMessageLog(A, flaky);
    expect(log?.groups["aa"]?.messages.map((m) => m.messageId)).toEqual(["1", "2", "3"]);
    expect(log?.groups["bb"]?.messages.map((m) => m.messageId)).toEqual(["10", "11"]);
    expect(rowsOf("logs")).toEqual([]);
  });

  it("running it twice changes nothing", async () => {
    const { key } = await countingKey();
    await seedLegacy(A, key, legacyPayload());
    const first = await loadMessageLog(A, key);
    // The same old row turns up again (another tab still on old code).
    resetMessageLogConversionForTests();
    await seedLegacy(A, key, legacyPayload());
    const second = await loadMessageLog(A, key);
    expect(second).toEqual(first);
    expect(rowsOf("conversations")).toHaveLength(2);
  });

  it("an old row this device key does not open is left in place", async () => {
    const { key } = await countingKey();
    const { key: other } = await countingKey();
    await seedLegacy(A, other, legacyPayload());
    expect(await loadMessageLog(A, key)).toBeNull();
    expect(rowsOf("logs")).toHaveLength(1);
  });

  it("converts one account and leaves another account's old row alone", async () => {
    const { key } = await countingKey();
    await seedLegacy(A, key, legacyPayload());
    await seedLegacy(B, key, { version: 5, groups: { cc: group([7]) } });
    await loadMessageLog(A, key);
    expect(rowsOf("logs").map((r) => r.key)).toEqual([JSON.stringify(B)]);
    expect((await loadMessageLog(B, key))?.groups["cc"]?.messages.map((m) => m.messageId)).toEqual(["7"]);
  });
});
