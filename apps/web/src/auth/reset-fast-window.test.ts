// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/** 2026-11-30 (R4) - the reset device's first minutes. */
import { describe, expect, it } from "vitest";

import { resetContinuityExpiryMs } from "./reset-continuity";
import { inResetFastWindow, RESET_FAST_INTERVAL_MS, RESET_FAST_WINDOW_MS, resetAtMsOf } from "./reset-fast-window";

describe("the reset fast window", () => {
  const signedAt = 1_800_000_000_000;
  const record = { expiresAtMs: resetContinuityExpiryMs(signedAt) };

  it("lasts ten minutes from the reset, read every five seconds", () => {
    expect(resetAtMsOf(record)).toBe(signedAt);
    expect(RESET_FAST_WINDOW_MS).toBe(600_000);
    expect(RESET_FAST_INTERVAL_MS).toBe(5_000);
    expect(inResetFastWindow(record, signedAt)).toBe(true);
    expect(inResetFastWindow(record, signedAt + RESET_FAST_WINDOW_MS - 1)).toBe(true);
    expect(inResetFastWindow(record, signedAt + RESET_FAST_WINDOW_MS)).toBe(false);
  });

  it("not on a device with no reset record, nor with a clock before the reset", () => {
    expect(inResetFastWindow(null, signedAt)).toBe(false);
    expect(inResetFastWindow(record, signedAt - 1)).toBe(false);
  });
});
