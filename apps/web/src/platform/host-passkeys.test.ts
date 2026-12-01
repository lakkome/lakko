// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import { afterEach, describe, expect, it, vi } from "vitest";

const platform = { desktop: true };
vi.mock("./index", () => ({ isDesktop: () => platform.desktop }));

import {
  bytesToB64url,
  hostPasskeyCeremony,
  hostPasskeyErrorCodeOf,
  HostPasskeyError,
  hostSystemPasskeys,
  parseHostCeremonyAnswer,
  SYSTEM_PASSKEYS_GLOBAL,
  systemPasskeysOf,
} from "./host-passkeys";

afterEach(() => {
  vi.unstubAllGlobals();
  platform.desktop = true;
});

describe("the host's passkey global", () => {
  it("is read leniently: no object is no passkeys, an unknown platform is none", () => {
    expect(systemPasskeysOf(undefined)).toBeNull();
    expect(systemPasskeysOf("touch-id")).toBeNull();
    expect(systemPasskeysOf({})).toEqual({ platform: null, prf: false });
    expect(systemPasskeysOf({ platform: "touch-id", prf: true })).toEqual({ platform: "touch-id", prf: true });
    expect(systemPasskeysOf({ platform: "windows-hello", prf: "yes" })).toEqual({
      platform: "windows-hello",
      prf: false,
    });
    expect(systemPasskeysOf({ platform: "face-id", prf: true })).toEqual({ platform: null, prf: true });
  });

  it("counts only in the desktop app", () => {
    vi.stubGlobal(SYSTEM_PASSKEYS_GLOBAL, { platform: "touch-id", prf: true });
    expect(hostSystemPasskeys()).toEqual({ platform: "touch-id", prf: true });
    platform.desktop = false;
    expect(hostSystemPasskeys()).toBeNull();
  });
});

describe("a host answer", () => {
  const credential = { id: "AQ", rawId: "AQ", type: "public-key", response: {} };

  it("needs a credential of the right shape", () => {
    expect(parseHostCeremonyAnswer(null)).toBeNull();
    expect(parseHostCeremonyAnswer({ credential: { ...credential, type: "x" } })).toBeNull();
    expect(parseHostCeremonyAnswer({ credential: { ...credential, response: null } })).toBeNull();
    expect(parseHostCeremonyAnswer({ credential })?.prf).toEqual({ enabled: null, first: null, second: null });
  });

  it("keeps a PRF output only when it is 32 bytes", () => {
    const ok = bytesToB64url(new Uint8Array(32).fill(3));
    const short = bytesToB64url(new Uint8Array(16));
    const out = parseHostCeremonyAnswer({ credential, prf: { enabled: false, first: ok, second: short } });
    expect(out?.prf.enabled).toBe(false);
    expect(out?.prf.first).toEqual(new Uint8Array(32).fill(3));
    expect(out?.prf.second).toBeNull();
    expect(parseHostCeremonyAnswer({ credential, prf: { first: "not base64!" } })?.prf.first).toBeNull();
  });

  it("reads a refusal code, anything unknown as failed", () => {
    for (const code of ["cancelled", "excluded", "unsupported", "refused-rp", "failed"]) {
      expect(hostPasskeyErrorCodeOf({ error: code })).toBe(code);
    }
    expect(hostPasskeyErrorCodeOf({ error: "nope" })).toBe("failed");
    expect(hostPasskeyErrorCodeOf(null)).toBe("failed");
  });
});

describe("a host ceremony", () => {
  it("posts the options and the salts to the host route", async () => {
    const fetchImpl = vi.fn(() =>
      Promise.resolve(
        new Response(JSON.stringify({ credential: { id: "AQ", rawId: "AQ", type: "public-key", response: {} } }), {
          status: 200,
        }),
      ),
    );
    await hostPasskeyCeremony("get", { challenge: "Yw" }, { first: new Uint8Array([255, 254]) }, fetchImpl);
    expect(fetchImpl).toHaveBeenCalledWith("/__host/passkeys/get", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ publicKey: { challenge: "Yw" }, prfFirst: "__4" }),
    });
  });

  it("is a failure when the host cannot be reached or answers garbage", async () => {
    const down = () => Promise.reject(new Error("no host"));
    const e1 = await hostPasskeyCeremony("create", {}, {}, down).catch((e: unknown) => e);
    expect((e1 as HostPasskeyError).code).toBe("failed");
    const garbage = () => Promise.resolve(new Response("<html>", { status: 500 }));
    const e2 = await hostPasskeyCeremony("create", {}, {}, garbage).catch((e: unknown) => e);
    expect((e2 as HostPasskeyError).code).toBe("failed");
  });
});
