// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * Passkeys in the desktop app through the host (ADR-0085 amendment
 * "Passkeys through the operating system", 2026-12-01): with
 * `__LAKKO_SYSTEM_PASSKEYS__` set, every ceremony goes to
 * `/__host/passkeys/{create,get}` with the server's options as they came,
 * never to the webview's `navigator.credentials`; the server half is
 * unchanged; the PRF outputs stay in the page. The host is mocked here: no
 * operating-system ceremony runs in these tests.
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

const platform = { desktop: true };
vi.mock("../platform", () => ({ isDesktop: () => platform.desktop }));

import {
  WebauthnClient,
  WebauthnCredentialExistsError,
  WebauthnUnsupportedError,
  WebauthnUserCancelledError,
} from "./webauthn-client";
import { HostPasskeyError } from "../platform/host-passkeys";

const B = "https://example.invalid";

function b64url(bytes: Uint8Array): string {
  return btoa(String.fromCharCode(...bytes)).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

const RAW_ID = new Uint8Array([1, 2, 3, 4, 250, 251]);
const PRF_A = new Uint8Array(32).fill(7);
const PRF_B = new Uint8Array(32).fill(9);
const SALT_VAULT = new Uint8Array(32).fill(1);
const SALT_SEAL = new Uint8Array(32).fill(2);

const CREATION = {
  rp: { id: "test.lakko.me", name: "Lakko" },
  user: { id: "dXNlcg", name: "anna", displayName: "anna" },
  challenge: "Y2hhbGxlbmdl",
  pubKeyCredParams: [{ type: "public-key", alg: -7 }],
  timeout: 60000,
  excludeCredentials: [{ type: "public-key", id: "ZXhjbA" }],
  authenticatorSelection: { residentKey: "required", requireResidentKey: true, userVerification: "required" },
  attestation: "none",
};

const REQUEST = {
  challenge: "Y2hhbGxlbmdl",
  timeout: 60000,
  rpId: "test.lakko.me",
  allowCredentials: [{ type: "public-key", id: "YWJj" }],
  userVerification: "required",
};

const REGISTER_CREDENTIAL = {
  id: b64url(RAW_ID),
  rawId: b64url(RAW_ID),
  type: "public-key",
  response: { clientDataJSON: "Y2Q", attestationObject: "YW8", transports: ["internal"] },
  extensions: { prf: { enabled: true }, credProps: { rk: true } },
};

const AUTH_CREDENTIAL = {
  id: b64url(RAW_ID),
  rawId: b64url(RAW_ID),
  type: "public-key",
  response: { clientDataJSON: "Y2Q", authenticatorData: "YWQ", signature: "c2ln", userHandle: null },
  extensions: {},
};

interface Call {
  readonly url: string;
  readonly body: Record<string, unknown> | null;
}

/** A fetch that answers the server and host routes, recording each call. */
function routes(answers: Record<string, () => Response>): { calls: Call[] } {
  const calls: Call[] = [];
  vi.stubGlobal(
    "fetch",
    vi.fn((input: RequestInfo | URL, init?: RequestInit) => {
      const url = typeof input === "string" ? input : input instanceof URL ? input.href : input.url;
      const raw = init?.body;
      calls.push({ url, body: typeof raw === "string" ? (JSON.parse(raw) as Record<string, unknown>) : null });
      const path = url.startsWith(B) ? url.slice(B.length) : url;
      const answer = answers[path];
      if (answer === undefined) return Promise.resolve(new Response("unexpected", { status: 599 }));
      return Promise.resolve(answer());
    }),
  );
  return { calls };
}

function json(value: unknown, status = 200): Response {
  return new Response(JSON.stringify(value), { status, headers: { "content-type": "application/json" } });
}

const navCreate = vi.fn(() => Promise.resolve(null));
const navGet = vi.fn(() => Promise.resolve(null));

beforeEach(() => {
  platform.desktop = true;
  vi.stubGlobal("__LAKKO_SYSTEM_PASSKEYS__", { platform: "touch-id", prf: true });
  navCreate.mockClear();
  navGet.mockClear();
  vi.stubGlobal("navigator", { ...globalThis.navigator, credentials: { create: navCreate, get: navGet } });
});
afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

function client(): WebauthnClient {
  const c = new WebauthnClient(B);
  c.setSessionToken("token");
  return c;
}

describe("a passkey made in the desktop app", () => {
  it("goes through the host with the server's options as they came, and the server gets the host's credential", async () => {
    const { calls } = routes({
      "/webauthn/register/start": () =>
        json({ state_id: "s1", nickname: "Mac", options: { publicKey: CREATION } }),
      "/__host/passkeys/create": () =>
        json({
          credential: REGISTER_CREDENTIAL,
          prf: { enabled: true, first: b64url(PRF_A), second: b64url(PRF_B) },
        }),
      "/webauthn/register/finish": () => json({ credential_id_b64: b64url(RAW_ID) }),
    });
    const out = await client().registerPasskey(
      { user_name: "anna", nickname: "Mac", fresh_grant: "g" },
      { prfSalt: SALT_VAULT, sealPrfSalt: SALT_SEAL },
    );

    expect(navCreate).not.toHaveBeenCalled();
    const host = calls.find((c) => c.url === "/__host/passkeys/create");
    expect(host?.body).toEqual({ publicKey: CREATION, prfFirst: b64url(SALT_VAULT), prfSecond: b64url(SALT_SEAL) });

    const finish = calls.find((c) => c.url.endsWith("/webauthn/register/finish"));
    // The PRF result never reaches the server, whatever the host put there.
    expect(finish?.body).toEqual({
      fresh_grant: "g",
      state_id: "s1",
      nickname: "Mac",
      credential: { ...REGISTER_CREDENTIAL, extensions: { credProps: { rk: true } } },
    });
    expect(JSON.stringify(calls.filter((c) => c.url.startsWith(B)))).not.toContain(b64url(PRF_A));

    expect(out.credential_id_b64).toBe(b64url(RAW_ID));
    expect(out.credentialId).toEqual(RAW_ID);
    expect(out.prfEnabled).toBe(true);
    expect(out.prfOutput).toEqual(PRF_A);
    expect(out.sealPrfOutput).toEqual(PRF_B);
  });

  it("is made without keys when the host cannot evaluate PRF", async () => {
    vi.stubGlobal("__LAKKO_SYSTEM_PASSKEYS__", { platform: "windows-hello", prf: false });
    const { calls } = routes({
      "/webauthn/register/start": () =>
        json({ state_id: "s1", nickname: "PC", options: { publicKey: CREATION } }),
      "/__host/passkeys/create": () =>
        json({ credential: REGISTER_CREDENTIAL, prf: { enabled: null, first: null, second: null } }),
      "/webauthn/register/finish": () => json({ credential_id_b64: b64url(RAW_ID) }),
    });
    const out = await client().registerPasskey(
      { user_name: "anna", nickname: "PC", fresh_grant: "g" },
      { prfSalt: SALT_VAULT },
    );
    expect(calls.find((c) => c.url === "/__host/passkeys/create")?.body).toEqual({ publicKey: CREATION });
    expect(out.prfOutput).toBeNull();
    expect(out.prfEnabled).toBeNull();
    expect(out.sealPrfOutput).toBeNull();
  });

  it("maps the host's refusals onto the browser's errors, and finishes nothing", async () => {
    const cases: [string, unknown][] = [
      ["cancelled", WebauthnUserCancelledError],
      ["excluded", WebauthnCredentialExistsError],
      ["unsupported", WebauthnUnsupportedError],
      ["refused-rp", HostPasskeyError],
      ["failed", HostPasskeyError],
      ["something-new", HostPasskeyError],
    ];
    for (const [code, type] of cases) {
      const { calls } = routes({
        "/webauthn/register/start": () =>
          json({ state_id: "s1", nickname: "Mac", options: { publicKey: CREATION } }),
        "/__host/passkeys/create": () => json({ error: code }, 400),
      });
      const err = await client()
        .registerPasskey({ user_name: "anna", nickname: "Mac", fresh_grant: "g" })
        .catch((e: unknown) => e);
      expect(err, code).toBeInstanceOf(type as new () => Error);
      expect(calls.some((c) => c.url.endsWith("/finish"))).toBe(false);
    }
  });

  it("a host that does not answer, or answers without a credential, is a failure", async () => {
    routes({
      "/webauthn/register/start": () =>
        json({ state_id: "s1", nickname: "Mac", options: { publicKey: CREATION } }),
      "/__host/passkeys/create": () => json({ credential: { id: "x" } }),
    });
    const err = await client()
      .registerPasskey({ user_name: "anna", nickname: "Mac", fresh_grant: "g" })
      .catch((e: unknown) => e);
    expect(err).toBeInstanceOf(HostPasskeyError);
    expect((err as HostPasskeyError).code).toBe("failed");
  });
});

describe("a passkey used in the desktop app", () => {
  it("signs in through the host; the server half is unchanged", async () => {
    const { calls } = routes({
      "/webauthn/auth/start": () => json({ state_id: "s2", discoverable: true, options: { publicKey: REQUEST } }),
      "/__host/passkeys/get": () =>
        json({ credential: AUTH_CREDENTIAL, prf: { enabled: null, first: b64url(PRF_A), second: null } }),
      "/webauthn/auth/finish": () =>
        json({
          account_id_b64: "AAAAAAAAAAAAAAAAAAAAAA",
          session_token: "t",
          session_expires_at_ms: 1,
          refresh_token: "r",
          refresh_expires_at_ms: 2,
          key_generation: 1,
        }),
    });
    const out = await client().loginWithPasskey({ prfSalt: SALT_VAULT, deviceIdB64: "ZGV2" });
    expect(navGet).not.toHaveBeenCalled();
    expect(calls.find((c) => c.url === "/__host/passkeys/get")?.body).toEqual({
      publicKey: REQUEST,
      prfFirst: b64url(SALT_VAULT),
    });
    expect(calls.find((c) => c.url.endsWith("/webauthn/auth/finish"))?.body).toEqual({
      state_id: "s2",
      credential: AUTH_CREDENTIAL,
      device_id_b64: "ZGV2",
    });
    expect(out.prfOutput).toEqual(PRF_A);
    expect(out.sealPrfOutput).toBeNull();
    expect(out.credentialId).toEqual(RAW_ID);
  });

  it("has no autofill: conditional mediation is unsupported before the server is asked", async () => {
    const { calls } = routes({});
    const err = await client()
      .loginWithPasskey({ mediation: "conditional" })
      .catch((e: unknown) => e);
    expect(err).toBeInstanceOf(WebauthnUnsupportedError);
    expect(calls).toHaveLength(0);
  });

  it("an action ceremony offers only the named passkey, and a seal-only salt is evaluated first", async () => {
    const { calls } = routes({
      "/auth/action/start": () => json({ state_id: "s3", options: { publicKey: REQUEST } }),
      "/__host/passkeys/get": () =>
        json({ credential: AUTH_CREDENTIAL, prf: { enabled: null, first: b64url(PRF_B), second: null } }),
      "/auth/action/finish": () =>
        json({
          account_id_b64: "a",
          action_hash_b64: "aGFzaA",
          credential_id_b64: b64url(RAW_ID),
          attestation_b64: "YXR0",
        }),
    });
    const out = await client().assertAction("aGFzaA", {
      sealPrfSalt: SALT_SEAL,
      onlyCredentialIdB64: b64url(RAW_ID),
    });
    expect(calls.find((c) => c.url === "/__host/passkeys/get")?.body).toEqual({
      publicKey: { ...REQUEST, allowCredentials: [{ type: "public-key", id: b64url(RAW_ID) }] },
      prfFirst: b64url(SALT_SEAL),
    });
    expect(calls.find((c) => c.url.endsWith("/auth/action/finish"))?.body).toEqual({
      state_id: "s3",
      action_hash_b64: "aGFzaA",
      credential: AUTH_CREDENTIAL,
    });
    expect(out.prfOutput).toBeNull();
    expect(out.sealPrfOutput).toEqual(PRF_B);
    expect(out.attestation_b64).toBe("YXR0");
  });

  it("a cancelled sheet is the person cancelling, and nothing is finished", async () => {
    const { calls } = routes({
      "/auth/action/start": () => json({ state_id: "s3", options: { publicKey: REQUEST } }),
      "/__host/passkeys/get": () => json({ error: "cancelled" }, 400),
    });
    const err = await client().assertAction("aGFzaA").catch((e: unknown) => e);
    expect(err).toBeInstanceOf(WebauthnUserCancelledError);
    expect(calls.some((c) => c.url.endsWith("/finish"))).toBe(false);
  });

  it("an excluded answer to a get is a failure, not an existing passkey", async () => {
    routes({
      "/auth/action/start": () => json({ state_id: "s3", options: { publicKey: REQUEST } }),
      "/__host/passkeys/get": () => json({ error: "excluded" }, 400),
    });
    const err = await client().assertAction("aGFzaA").catch((e: unknown) => e);
    expect(err).toBeInstanceOf(HostPasskeyError);
  });
});

describe("in a browser", () => {
  it("the host global changes nothing: the browser's WebAuthn is used", async () => {
    platform.desktop = false;
    const pkc = function PublicKeyCredential(): void {};
    vi.stubGlobal("PublicKeyCredential", pkc);
    vi.stubGlobal(
      "window",
      typeof window === "undefined" ? { PublicKeyCredential: pkc } : Object.assign(Object.create(window) as object, { PublicKeyCredential: pkc }),
    );
    const { calls } = routes({
      "/webauthn/auth/start": () => json({ state_id: "s2", discoverable: true, options: { publicKey: REQUEST } }),
    });
    const err = await client().loginWithPasskey().catch((e: unknown) => e);
    expect(err).toBeInstanceOf(WebauthnUserCancelledError); // the stub answers null
    expect(navGet).toHaveBeenCalledTimes(1);
    expect(calls.some((c) => c.url.startsWith("/__host"))).toBe(false);
  });
});
