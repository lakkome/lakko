// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * The camera background the person chose (ADR-0089, UX
 * `docs/ux/call-backgrounds.md` section 2.1, section 8).
 *
 * Stored on this device only, in `localStorage`, filed under the signed-in
 * account (`lakko.call.background:<accountIdB64>`, wiped with the account,
 * written only while the account's stores are open, ADR-0077), as the shared
 * stored text: `none`, `blur`, `strong-blur`, `builtin:<id>` (a preset) or
 * `photo:<id>`. Per account because a `photo:` choice names one account's
 * photo. Never synced to the account's other devices and never sent to
 * anyone: the others see the result, not the setting (the rule of the noise
 * suppressor). With nobody signed in the choice is held in memory only.
 *
 * On a phone only None, Blur and Strong blur exist (maintainer, 2026-12-01,
 * `backgroundPicturesAllowed`): a stored picture reads as Blur there, and the
 * stored value is left as it is.
 *
 * What a stored value means is decided in Rust (`lakko_segment::Choice`,
 * through `backgroundChoiceNormalize`): empty or `none` is none, anything
 * unreadable is `blur`, so a damaged setting still hides the room. A change
 * applies at once: live call sessions subscribe with
 * {@link onBackgroundChoiceChange}.
 */

import { accountStoresWritable } from "../auth/account-store-gate";
import { wasmSync } from "../wasm";
import { backgroundPicturesAllowed } from "./background-support";

/** The `localStorage` key prefix; the account id (standard base64) follows.
 *  Holds the stored text of the choice. */
export const BACKGROUND_STORAGE_PREFIX = "lakko.call.background:";

/** The `localStorage` key of `accountId`'s choice. */
export function backgroundStorageKey(accountId: string): string {
  return `${BACKGROUND_STORAGE_PREFIX}${accountId}`;
}

/** A choice, decoded from its stored text. */
export type BackgroundChoice =
  | { readonly kind: "none" }
  | { readonly kind: "blur"; readonly strong: boolean }
  /** A preset (section 5); stored as `builtin:<id>`. */
  | { readonly kind: "preset"; readonly id: string }
  | { readonly kind: "photo"; readonly id: string };

/** The part of `Storage` the setting uses. */
export interface ChoiceStorage {
  getItem(key: string): string | null;
  setItem(key: string, value: string): void;
  removeItem(key: string): void;
}

/** The Rust rule that turns a stored value into canonical stored text. */
export type ChoiceNormalizer = (stored: string) => string;

/**
 * The shared rule, or a stand-in that only knows `none` when the core is not
 * loaded (the app loads it at start, so this is a corner): anything else is
 * read as `blur`, toward hiding the room, never toward the raw camera.
 */
function rustNormalizer(stored: string): string {
  try {
    return wasmSync().backgroundChoiceNormalize(stored);
  } catch {
    const trimmed = stored.trim();
    return trimmed.length === 0 || trimmed === "none" ? "none" : "blur";
  }
}

/** Decodes canonical stored text (the normalizer's output). */
export function decodeChoice(canonical: string): BackgroundChoice {
  if (canonical === "none") return { kind: "none" };
  if (canonical === "blur") return { kind: "blur", strong: false };
  if (canonical === "strong-blur") return { kind: "blur", strong: true };
  if (canonical.startsWith("builtin:")) return { kind: "preset", id: canonical.slice(8) };
  if (canonical.startsWith("photo:")) return { kind: "photo", id: canonical.slice(6) };
  // The normalizer never gives anything else; read it as blur all the same.
  return { kind: "blur", strong: false };
}

/** The stored text of a choice. */
export function encodeChoice(choice: BackgroundChoice): string {
  switch (choice.kind) {
    case "none":
      return "none";
    case "blur":
      return choice.strong ? "strong-blur" : "blur";
    case "preset":
      return `builtin:${choice.id}`;
    case "photo":
      return `photo:${choice.id}`;
  }
}

/** Whether `choice` shows a picture (a preset or an own photo). */
export function isPicture(choice: BackgroundChoice): boolean {
  return choice.kind === "preset" || choice.kind === "photo";
}

/** `choice` as this device applies it: a picture where pictures are not
 *  offered (a phone) is Blur, toward hiding the room. */
export function choiceForDevice(choice: BackgroundChoice, allowed: boolean): BackgroundChoice {
  return isPicture(choice) && !allowed ? { kind: "blur", strong: false } : choice;
}

let picturesAllowed: () => boolean = () => backgroundPicturesAllowed();

/** Test seam: whether this "device" offers pictures. */
export function setPicturesAllowedForTest(rule: (() => boolean) | null): void {
  picturesAllowed = rule ?? ((): boolean => backgroundPicturesAllowed());
}

function forDevice(choice: BackgroundChoice): BackgroundChoice {
  return choiceForDevice(choice, picturesAllowed());
}

/** Whether `choice` replaces anything (every choice but none). */
export function isBackground(choice: BackgroundChoice): boolean {
  return choice.kind !== "none";
}

/** Whether two choices are the same. */
export function sameChoice(a: BackgroundChoice, b: BackgroundChoice): boolean {
  return encodeChoice(a) === encodeChoice(b);
}

function pageStorage(): ChoiceStorage | null {
  try {
    const storage = (globalThis as { localStorage?: unknown }).localStorage;
    if (typeof storage !== "object" || storage === null) return null;
    const s = storage as { getItem?: unknown; setItem?: unknown; removeItem?: unknown };
    return typeof s.getItem === "function" &&
      typeof s.setItem === "function" &&
      typeof s.removeItem === "function"
      ? (storage as ChoiceStorage)
      : null;
  } catch {
    return null;
  }
}

/**
 * Reads `accountId`'s stored choice. No account, nothing stored, or a
 * storage that cannot be read, is none (the default); a stored value nobody
 * can read, or a preset that no longer exists, is blur.
 */
export function readBackgroundChoice(
  accountId: string | null,
  storage: ChoiceStorage | null = pageStorage(),
  normalize: ChoiceNormalizer = rustNormalizer,
): BackgroundChoice {
  if (accountId === null) return { kind: "none" };
  let raw: string | null = null;
  try {
    raw = storage?.getItem(backgroundStorageKey(accountId)) ?? null;
  } catch {
    raw = null;
  }
  if (raw === null) return { kind: "none" };
  return decodeChoice(normalize(raw));
}

/**
 * The choice to apply in a call, given whether its own photo can be read:
 * a selected photo that is missing or unreadable is blur, never the camera
 * (UX section 2.3, contract item 1).
 */
export function choiceForCall(choice: BackgroundChoice, photoReadable: boolean): BackgroundChoice {
  if (choice.kind === "photo" && !photoReadable) return { kind: "blur", strong: false };
  return choice;
}

type Listener = (choice: BackgroundChoice) => void;

const listeners = new Set<Listener>();
let current: BackgroundChoice | null = null;
let boundAccount: string | null = null;

function tell(choice: BackgroundChoice): void {
  for (const listener of [...listeners]) {
    try {
      listener(choice);
    } catch {
      // One subscriber's failure must not stop the others.
    }
  }
}

/**
 * Binds the choice to the signed-in account (`null`: nobody signed in). A
 * different account reads its own choice, and every subscriber hears it when
 * it differs from the one in force.
 */
export function bindBackgroundChoiceAccount(
  accountId: string | null,
  storage: ChoiceStorage | null = pageStorage(),
): void {
  if (accountId === boundAccount) return;
  const before = current ?? forDevice(readBackgroundChoice(boundAccount, storage));
  boundAccount = accountId;
  current = forDevice(readBackgroundChoice(accountId, storage));
  if (!sameChoice(before, current)) tell(current);
}

/** The choice as it stands now (read from storage once per account). */
export function backgroundChoice(): BackgroundChoice {
  if (current === null) current = forDevice(readBackgroundChoice(boundAccount));
  return current;
}

/**
 * Sets the choice: remembered at once, stored under the bound account when
 * the storage and the account's store gate allow, and every subscriber told,
 * also when the same choice is picked again (picking a background again
 * restarts one that failed, UX section 3).
 */
export function setBackgroundChoice(
  requested: BackgroundChoice,
  storage: ChoiceStorage | null = pageStorage(),
): void {
  const choice = forDevice(requested);
  current = choice;
  const account = boundAccount;
  if (account !== null && accountStoresWritable(account)) {
    try {
      storage?.setItem(backgroundStorageKey(account), encodeChoice(choice));
    } catch {
      // Private window or full quota: the choice still holds for this page.
    }
  }
  tell(choice);
}

/** Forget device: removes `accountId`'s stored choice. */
export function clearBackgroundChoice(
  accountId: string,
  storage: ChoiceStorage | null = pageStorage(),
): void {
  storage?.removeItem(backgroundStorageKey(accountId));
  if (boundAccount === accountId) current = null;
}

/** Subscribes to changes; returns the unsubscribe function. */
export function onBackgroundChoiceChange(listener: Listener): () => void {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

/** Test seam: forget the page's remembered value, the bound account and
 *  every subscriber. */
export function resetBackgroundChoiceForTest(): void {
  current = null;
  boundAccount = null;
  listeners.clear();
  picturesAllowed = (): boolean => backgroundPicturesAllowed();
}
