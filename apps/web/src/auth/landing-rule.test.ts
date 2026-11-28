// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * No publish-back (`landing-rule.ts`, ADR-0073 section 4.2): what a landing
 * does with the identity the directory publishes, before it uploads
 * anything. The load-bearing property is that a different published key
 * never leads to an upload: it is either a known reset (a higher
 * generation: wipe) or an anomaly (block), never a heal.
 */
import { describe, expect, it } from "vitest";

import { landingMayUpload, landingSignsOut, landingVerdict, owedResetViewOf } from "./landing-rule";
import { owedPublishRetryDelayMs, type KeyResetOwed } from "./key-reset-owed";

describe("landingVerdict", () => {
  it("lands and may upload when the published key is this device's", () => {
    const verdict = landingVerdict({ keyMatches: true, keyGeneration: 1n }, 1n);
    expect(verdict).toBe("matches");
    expect(landingMayUpload(verdict)).toBe(true);
    expect(landingSignsOut(verdict)).toBe(false);
  });

  it("a matching key lands whatever the generations say (a higher published generation with the same key cannot happen, and is not a reason to wipe)", () => {
    expect(landingVerdict({ keyMatches: true, keyGeneration: 5n }, 1n)).toBe("matches");
    expect(landingVerdict({ keyMatches: true, keyGeneration: 1n }, 5n)).toBe("matches");
  });

  it("publishes when nothing is published yet", () => {
    const verdict = landingVerdict(null, 1n);
    expect(verdict).toBe("not-published");
    expect(landingMayUpload(verdict)).toBe(true);
    expect(landingSignsOut(verdict)).toBe(false);
  });

  it("lands on local data and uploads nothing when the directory could not be read", () => {
    const verdict = landingVerdict(undefined, 1n);
    expect(verdict).toBe("unknown");
    expect(landingMayUpload(verdict)).toBe(false);
    expect(landingSignsOut(verdict)).toBe(false);
  });

  it("signs out and wipes on a different key of a higher generation: a known reset", () => {
    const verdict = landingVerdict({ keyMatches: false, keyGeneration: 2n }, 1n);
    expect(verdict).toBe("superseded");
    expect(landingMayUpload(verdict)).toBe(false);
    expect(landingSignsOut(verdict)).toBe(true);
  });

  it("blocks (wipe on the tap) on a different key at the same or a lower generation: an anomaly", () => {
    for (const published of [1n, 0n]) {
      const verdict = landingVerdict({ keyMatches: false, keyGeneration: published }, 1n);
      expect(verdict).toBe("mismatch");
      expect(landingMayUpload(verdict)).toBe(false);
      expect(landingSignsOut(verdict)).toBe(true);
    }
    expect(landingVerdict({ keyMatches: false, keyGeneration: 3n }, 4n)).toBe("mismatch");
  });

  it("never allows an upload over a different key", () => {
    for (const published of [0n, 1n, 2n, 100n]) {
      for (const own of [1n, 2n, 3n]) {
        expect(landingMayUpload(landingVerdict({ keyMatches: false, keyGeneration: published }, own))).toBe(false);
      }
    }
  });
});

describe("the device that reset the keys while its publish is owed (walk of 2026-11-28)", () => {
  // The account was at generation 4 with the old key; this device reset it
  // to generation 5 and its session names 5; the directory refused the new
  // keys for its cool-down and still serves the old key at generation 4.
  const owed: KeyResetOwed = {
    v: 1,
    attestationB64Url: "AA",
    keyGeneration: "5",
    newSignaturePubkeyB64: "bmV3LWtleQ==",
    signedAtMs: 1_000,
    done: { directory: false, deviceGroup: false },
    waitUntilMs: 61_000,
  };
  const view = owedResetViewOf(owed, "bmV3LWtleQ==");

  it("a reload during the owed window keeps the account: it lands and the retry publishes", () => {
    const verdict = landingVerdict({ keyMatches: false, keyGeneration: 4n }, 5n, view);
    expect(verdict).toBe("publish-owed");
    expect(landingSignsOut(verdict)).toBe(false);
    // The landing itself uploads nothing: the owed record's attested publish does.
    expect(landingMayUpload(verdict)).toBe(false);
    // Nothing published at all reads the same.
    expect(landingVerdict(null, 5n, view)).toBe("publish-owed");
  });

  it("without the record the same read is the anomaly that blocks (what the walk saw)", () => {
    expect(landingVerdict({ keyMatches: false, keyGeneration: 4n }, 5n, null)).toBe("mismatch");
    expect(landingVerdict({ keyMatches: false, keyGeneration: 5n }, 5n)).toBe("mismatch");
  });

  it("a key of a HIGHER generation than the owed reset (another device reset after this one) still wipes", () => {
    const verdict = landingVerdict({ keyMatches: false, keyGeneration: 6n }, 5n, view);
    expect(verdict).toBe("superseded");
    expect(landingSignsOut(verdict)).toBe(true);
  });

  it("a different key at the owed generation itself is still the anomaly", () => {
    expect(landingVerdict({ keyMatches: false, keyGeneration: 5n }, 5n, view)).toBe("mismatch");
  });

  it("once the new keys are published the landing is ordinary", () => {
    expect(landingVerdict({ keyMatches: true, keyGeneration: 5n }, 5n, view)).toBe("matches");
  });

  it("a record for another key, or with its directory step landed, changes nothing", () => {
    const other = owedResetViewOf(owed, "b3RoZXIta2V5");
    expect(other?.ownKey).toBe(false);
    expect(landingVerdict({ keyMatches: false, keyGeneration: 4n }, 5n, other)).toBe("mismatch");
    expect(owedResetViewOf({ ...owed, done: { directory: true, deviceGroup: false } }, "bmV3LWtleQ==")).toBeNull();
    expect(owedResetViewOf(null, "bmV3LWtleQ==")).toBeNull();
    expect(owedResetViewOf({ ...owed, keyGeneration: "not a number" }, "bmV3LWtleQ==")).toBeNull();
    expect(owedResetViewOf(owed, new Uint8Array([110, 101, 119, 45, 107, 101, 121]))?.ownKey).toBe(true);
  });

  it("the open page tries the publish again once the directory's wait has ended", () => {
    expect(owedPublishRetryDelayMs(owed, 1_000)).toBe(62_000);
    expect(owedPublishRetryDelayMs(owed, 100_000)).toBe(2_000);
    const { waitUntilMs: _ignored, ...noWait } = owed;
    expect(owedPublishRetryDelayMs(noWait, 1_000)).toBeNull();
    expect(owedPublishRetryDelayMs({ ...owed, done: { directory: true, deviceGroup: true } }, 1_000)).toBeNull();
    expect(owedPublishRetryDelayMs(null, 1_000)).toBeNull();
  });
});
