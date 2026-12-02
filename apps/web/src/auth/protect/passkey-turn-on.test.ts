// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * How turning on a passkey row ends (UX 19.1a "Tapping a row", 2026-11-30):
 * each outcome of the ceremony maps to what the step shows, and no line it
 * shows says "passkey".
 */
import { beforeEach, describe, expect, it, vi } from "vitest";

const addPasskey = vi.fn();
vi.mock("../passkey-add", () => ({ addPasskey: (...a: unknown[]) => addPasskey(...a) }));
vi.mock("../AuthContext", () => ({
  useAuth: () => ({
    state: () => ({ kind: "anon" }),
    identitySecrets: () => null,
    passkeySealAdded: () => Promise.resolve(false),
  }),
}));
vi.mock("../use-webauthn-client", () => ({
  useWebauthnClient: () => ({ client: () => ({}), username: () => "alice" }),
}));
const failure = { kind: "other" };
const gate = { failed: vi.fn(() => failure) };

import { t } from "../../l10n";
import type { ProofGate } from "../proof-gate";
import { WebauthnCredentialExistsError, WebauthnUserCancelledError } from "../webauthn-client";
import { storingKeysFailed, usePasskeyTurnOn } from "./passkey-turn-on";

const run = (): Promise<{ kind: string; key?: string }> =>
  usePasskeyTurnOn().run(gate as unknown as ProofGate, "grant");

beforeEach(() => {
  addPasskey.mockReset();
  gate.failed.mockClear();
  failure.kind = "other";
});

describe("turning on a passkey row", () => {
  it("is added when the ceremony succeeds", async () => {
    addPasskey.mockResolvedValue({ outcome: "no-prf", credentialIdB64: "id" });
    expect(await run()).toEqual({ kind: "added", keysFailed: false });
  });

  it("is cancelled when the system sheet is closed", async () => {
    addPasskey.mockRejectedValue(new WebauthnUserCancelledError());
    expect(await run()).toEqual({ kind: "cancelled" });
  });

  it("says this device is already set up when the provider holds one", async () => {
    addPasskey.mockRejectedValue(new WebauthnCredentialExistsError());
    expect(await run()).toEqual({ kind: "failed", key: "protect.passkey.already" });
  });

  it("goes back to the password when the proof was refused", async () => {
    failure.kind = "required";
    addPasskey.mockRejectedValue(new Error("403"));
    expect(await run()).toEqual({ kind: "proof" });
    expect(gate.failed).toHaveBeenCalledTimes(1);
  });

  it("any other failure is the plain line", async () => {
    addPasskey.mockRejectedValue(new Error("boom"));
    expect(await run()).toEqual({ kind: "failed", key: "protect.passkey.failed" });
  });

  it("says the keys failed only when storing them failed", () => {
    for (const o of ["failed", "offline", "unavailable", "other-passkey"] as const) expect(storingKeysFailed(o)).toBe(true);
    // A second system sheet closed while storing: the chats cannot come back.
    expect(storingKeysFailed("cancelled")).toBe(true);
    // No phrase on this device to store them with: not stored either (as on Android).
    for (const o of ["phrase-needed", "phrase-mismatch", "invalid-phrase"] as const) expect(storingKeysFailed(o)).toBe(true);
    for (const o of ["stored", "no-prf"] as const) expect(storingKeysFailed(o)).toBe(false);
  });

  it("no line it can show says passkey", () => {
    for (const key of ["protect.passkey.failed", "protect.passkey.already", "protect.passkey.cancelled"]) {
      expect(t(key).toLowerCase()).not.toContain("passkey");
    }
  });
});
