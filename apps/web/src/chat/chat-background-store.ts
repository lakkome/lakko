// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * Where the chat background choice lives (`docs/ux/settings.md` section
 * 7.2), per device and per account, like the theme:
 *
 * - the choice: `localStorage` `lakko.chatBackground.<accountId>`, one of the
 *   ids of `chat-background.ts`;
 * - the person's photo, when chosen:
 *
 * ```text
 *   db   "lakko-chat-background"  v1
 *   └── store "photo"  keyPath: "account"
 *         row { account: <accountId>, ciphertext: Uint8Array  // [12-byte IV | AES-GCM ct+tag] }
 * ```
 *
 * The photo (scaled to at most 2048 pixels on its longer side, JPEG) is
 * sealed under the account's device key, never uploaded. Every read-write
 * transaction asks the ADR-0077 gate right before it is created, and Forget
 * device removes both ({@link deleteChatBackground}, `auth/wipe-account.ts`).
 */

import { accountStoresWritable } from "../auth/account-store-gate";
import type { DeviceCipher } from "../auth/device-cipher";
import { BUILT_IN_BACKGROUNDS, type ChatBackgroundId } from "./chat-background";

export const CHAT_BACKGROUND_DB_NAME = "lakko-chat-background";
const DB_VERSION = 1;
const STORE = "photo";
const IV_LEN = 12;
export const CHAT_BACKGROUND_CHOICE_PREFIX = "lakko.chatBackground.";

/** Longest side of a stored photo, in pixels (chosen). */
export const CHAT_BACKGROUND_MAX_SIDE = 2048;

function storage(): Storage | null {
  try {
    return typeof localStorage === "undefined" ? null : localStorage;
  } catch {
    return null;
  }
}

/** A stored choice read back; anything unknown is None. */
export function parseChatBackgroundChoice(raw: string | null): ChatBackgroundId {
  if (raw === "photo" || raw === "none") return raw;
  return (BUILT_IN_BACKGROUNDS as readonly string[]).includes(raw ?? "") ? (raw as ChatBackgroundId) : "none";
}

export function loadChatBackgroundChoice(accountId: string): ChatBackgroundId {
  return parseChatBackgroundChoice(storage()?.getItem(CHAT_BACKGROUND_CHOICE_PREFIX + accountId) ?? null);
}

export function saveChatBackgroundChoice(accountId: string, id: ChatBackgroundId): void {
  if (!accountStoresWritable(accountId)) return;
  const s = storage();
  if (s === null) return;
  if (id === "none") s.removeItem(CHAT_BACKGROUND_CHOICE_PREFIX + accountId);
  else s.setItem(CHAT_BACKGROUND_CHOICE_PREFIX + accountId, id);
}

function openDb(): Promise<IDBDatabase> {
  return new Promise((resolve, reject) => {
    if (typeof indexedDB === "undefined") {
      reject(new Error("IndexedDB unavailable in this environment"));
      return;
    }
    const req = indexedDB.open(CHAT_BACKGROUND_DB_NAME, DB_VERSION);
    req.onupgradeneeded = (): void => {
      if (!req.result.objectStoreNames.contains(STORE)) req.result.createObjectStore(STORE, { keyPath: "account" });
    };
    req.onsuccess = (): void => resolve(req.result);
    req.onerror = (): void => reject(req.error ?? new Error("indexedDB.open failed"));
  });
}

function done(tx: IDBTransaction): Promise<void> {
  return new Promise((resolve, reject) => {
    tx.oncomplete = (): void => resolve();
    tx.onabort = (): void => reject(tx.error ?? new Error("idb tx aborted"));
    tx.onerror = (): void => reject(tx.error ?? new Error("idb tx errored"));
  });
}

/** The account's photo (an encoded JPEG), or `null`. */
export async function loadChatBackgroundPhoto(accountId: string, key: DeviceCipher): Promise<Uint8Array | null> {
  const db = await openDb();
  let row: { ciphertext: Uint8Array } | undefined;
  try {
    const tx = db.transaction(STORE, "readonly");
    const req = tx.objectStore(STORE).get(accountId);
    row = await new Promise((resolve, reject) => {
      req.onsuccess = (): void => resolve(req.result as { ciphertext: Uint8Array } | undefined);
      req.onerror = (): void => reject(req.error ?? new Error("idb get failed"));
    });
    await done(tx);
  } finally {
    db.close();
  }
  if (row === undefined || row.ciphertext.length < IV_LEN + 16) return null;
  try {
    return new Uint8Array(await key.decrypt(row.ciphertext.slice(0, IV_LEN), row.ciphertext.slice(IV_LEN)));
  } catch {
    return null;
  }
}

/** Store the account's photo. Rejects when the account's stores are sealed. */
export async function saveChatBackgroundPhoto(accountId: string, key: DeviceCipher, picture: Uint8Array): Promise<void> {
  const iv = crypto.getRandomValues(new Uint8Array(IV_LEN));
  const ct = new Uint8Array(await key.encrypt(iv.slice(), picture.slice()));
  const ciphertext = new Uint8Array(IV_LEN + ct.length);
  ciphertext.set(iv, 0);
  ciphertext.set(ct, IV_LEN);
  const db = await openDb();
  try {
    if (!accountStoresWritable(accountId)) throw new Error("account stores sealed");
    const tx = db.transaction(STORE, "readwrite");
    tx.objectStore(STORE).put({ account: accountId, ciphertext });
    await done(tx);
  } finally {
    db.close();
  }
}

/** Remove the photo ("Remove photo"). */
export async function removeChatBackgroundPhoto(accountId: string): Promise<void> {
  const db = await openDb();
  try {
    if (!accountStoresWritable(accountId)) return;
    const tx = db.transaction(STORE, "readwrite");
    tx.objectStore(STORE).delete(accountId);
    await done(tx);
  } finally {
    db.close();
  }
}

/** Forget device: the choice and the photo. */
export async function deleteChatBackground(accountId: string): Promise<void> {
  storage()?.removeItem(CHAT_BACKGROUND_CHOICE_PREFIX + accountId);
  const db = await openDb();
  try {
    const tx = db.transaction(STORE, "readwrite");
    tx.objectStore(STORE).delete(accountId);
    await done(tx);
  } finally {
    db.close();
  }
}

/** The scaled size: longer side at most {@link CHAT_BACKGROUND_MAX_SIDE}. */
export function chatBackgroundPhotoSize(width: number, height: number): { width: number; height: number } {
  const longer = Math.max(width, height);
  if (longer <= CHAT_BACKGROUND_MAX_SIDE) return { width, height };
  const scale = CHAT_BACKGROUND_MAX_SIDE / longer;
  return { width: Math.max(1, Math.round(width * scale)), height: Math.max(1, Math.round(height * scale)) };
}

/** Decode a picked file and re-encode it as a JPEG of at most 2048 px.
 *  Browser-bound (`createImageBitmap`, canvas). */
export async function prepareChatBackgroundPhoto(file: Blob): Promise<Uint8Array> {
  const bitmap = await createImageBitmap(file);
  try {
    if (bitmap.width < 1 || bitmap.height < 1) throw new Error("empty picture");
    const size = chatBackgroundPhotoSize(bitmap.width, bitmap.height);
    const canvas = document.createElement("canvas");
    canvas.width = size.width;
    canvas.height = size.height;
    const ctx = canvas.getContext("2d");
    if (ctx === null) throw new Error("no 2d context");
    ctx.drawImage(bitmap, 0, 0, size.width, size.height);
    const blob = await new Promise<Blob>((resolve, reject) => {
      canvas.toBlob((b) => (b === null ? reject(new Error("toBlob failed")) : resolve(b)), "image/jpeg", 0.85);
    });
    return new Uint8Array(await blob.arrayBuffer());
  } finally {
    bitmap.close();
  }
}
