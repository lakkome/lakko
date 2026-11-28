// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * No publish-back (ADR-0073 section 4.2): what a session landing does once
 * it has read the identity the directory publishes for the account, BEFORE
 * it uploads anything.
 *
 * Until ADR-0073 a landing that found a different key published raised a
 * dismissible banner and then re-published its own bundle over it: the
 * "heal", which is exactly how a device signed out by a reset would put the
 * old identity back. Discovery now refuses an unattested key change
 * outright, and the client never tries: a landing compares what is
 * published with what it holds and either lands, or shows the signed-out
 * screen (`docs/ux/identity-recovery.md` section 15.2), or publishes
 * because nothing is published yet.
 *
 * The generation is what tells a known reset from an anomaly: a published
 * key of a HIGHER generation than this device's own token is the account's
 * new identity, and the device wipes by itself; a different key at the SAME
 * generation cannot happen through a reset (every reset bumps it), so the
 * device blocks and lets the person decide, never uploading either way.
 */

import type { KeyResetOwed } from "./key-reset-owed";

/** What the directory served, as the landing reads it. */
export interface PublishedIdentityView {
  /** `signature_pubkey` equals the key this device derives from its seed. */
  readonly keyMatches: boolean;
  /** The `key_generation` the published key belongs to. */
  readonly keyGeneration: bigint;
}

export type LandingVerdict =
  /** The published key is this device's: land, upload where the landing
   *  uploads today. */
  | "matches"
  /** Nothing is published yet (404): land and publish, as a first sign-in
   *  always did. */
  | "not-published"
  /** The directory could not be read: land on local data, upload nothing,
   *  check again on the next landing. */
  | "unknown"
  /** The account's keys were reset on another device (a higher generation
   *  is published): the signed-out screen and the automatic wipe. */
  | "superseded"
  /** A different key at the same (or a lower) generation: the blocking
   *  screen with the wipe on the person's tap. Never upload. */
  | "mismatch"
  /** ADR-0073 "publish owed" (walk of 2026-11-28): THIS device reset the
   *  account's keys and its attested publish has not landed yet (the
   *  directory's cool-down, a network failure): the directory still serves
   *  the key from before the reset. Land, upload nothing at the landing; the
   *  owed record's retry publishes the new keys with the same attestation. */
  | "publish-owed";

/** A key-reset publish this device owes for the account (`key-reset-owed.ts`),
 *  as the landing reads it. */
export interface OwedResetView {
  /** The record's new key is the key this device derives from its seed. */
  readonly ownKey: boolean;
  /** The generation the owed reset moved the account to. */
  readonly keyGeneration: bigint;
}

/**
 * The rule. `published` is `null` for a 404 and `undefined` when the fetch
 * failed; `ownKeyGeneration` is the generation of the device's session pair.
 */
export function landingVerdict(
  published: PublishedIdentityView | null | undefined,
  ownKeyGeneration: bigint,
  /** The directory step of a reset this device owes, or `null` / absent. */
  owed?: OwedResetView | null,
): LandingVerdict {
  if (published === undefined) return "unknown";
  if (published !== null && published.keyMatches) return "matches";
  // The device that made the reset reads the key from before it: its own
  // reset, not yet published. Only a key of a HIGHER generation than the
  // owed reset's (another device reset after this one) signs it out, and a
  // different key at the owed generation itself is the anomaly.
  if (owed !== null && owed !== undefined && owed.ownKey) {
    if (published === null || published.keyGeneration < owed.keyGeneration) return "publish-owed";
    return published.keyGeneration > owed.keyGeneration ? "superseded" : "mismatch";
  }
  if (published === null) return "not-published";
  return published.keyGeneration > ownKeyGeneration ? "superseded" : "mismatch";
}

/** Whether a verdict allows the landing's uploads (the bundle re-publish,
 *  the KeyPackage). Only `matches` and `not-published` do. */
export function landingMayUpload(verdict: LandingVerdict): boolean {
  return verdict === "matches" || verdict === "not-published";
}

/** Whether a verdict ends the session on this device. */
export function landingSignsOut(verdict: LandingVerdict): boolean {
  return verdict === "superseded" || verdict === "mismatch";
}

/**
 * The owed reset as the landing reads it: present only while the record's
 * DIRECTORY step has not landed, with whether the record's new key is the
 * key this device derives (`ownKeyB64`, standard base64 or bytes). A record
 * whose generation cannot be read drives nothing. Pure.
 */
export function owedResetViewOf(
  record: KeyResetOwed | null,
  ownKey: Uint8Array | string,
): OwedResetView | null {
  if (record === null || record.done.directory) return null;
  let keyGeneration: bigint;
  try {
    keyGeneration = BigInt(record.keyGeneration);
  } catch {
    return null;
  }
  const ownKeyB64 = typeof ownKey === "string" ? ownKey : bytesToBase64(ownKey);
  return { ownKey: record.newSignaturePubkeyB64 === ownKeyB64, keyGeneration };
}

function bytesToBase64(bytes: Uint8Array): string {
  let bin = "";
  for (const b of bytes) bin += String.fromCharCode(b);
  return btoa(bin);
}
