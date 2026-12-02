// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * A desktop app whose host has no passkeys (no `__LAKKO_SYSTEM_PASSKEYS__`:
 * Linux, a Mac build without the associated-domains entitlement;
 * docs/ux/desktop.md 9.1) makes and uses none: its page origin is not the
 * relying-party domain, so the webview's WebAuthn would fail. One answer,
 * `isWebauthnAvailable()`, hides every control; an action that needs a
 * passkey says where to do it; and an account with no passkey still gets
 * its `404` answer without WebAuthn. The host path itself is
 * `desktop-host-passkeys.test.ts`.
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

const platform = { desktop: true };
vi.mock("../platform", () => ({ isDesktop: () => platform.desktop }));

import { screenText } from "./auth-error-copy";
import { passkeyErrorKey } from "./passkey-error-key";
import { recoverMethodGroups } from "./recover/methods";
import { WebauthnClient, WebauthnHttpError, WebauthnUnsupportedError } from "./webauthn-client";

/** A browser that has WebAuthn. */
function installWebauthn(): void {
  const pkc = function PublicKeyCredential(): void {};
  vi.stubGlobal("PublicKeyCredential", pkc);
  if (typeof window === "undefined") vi.stubGlobal("window", { PublicKeyCredential: pkc });
  else vi.stubGlobal("window", Object.assign(Object.create(window) as object, { PublicKeyCredential: pkc }));
  vi.stubGlobal("navigator", {
    ...globalThis.navigator,
    credentials: { create: () => Promise.resolve(null), get: () => Promise.resolve(null) },
  });
}

beforeEach(() => {
  platform.desktop = true;
  installWebauthn();
});
afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

describe("in a desktop app without host passkeys", () => {
  it("passkeys are not available, even where the webview has WebAuthn", () => {
    expect(WebauthnClient.isWebauthnAvailable()).toBe(false);
    platform.desktop = false;
    expect(WebauthnClient.isWebauthnAvailable()).toBe(true);
  });

  it("passkeys are available exactly when the host set its global", () => {
    vi.stubGlobal("__LAKKO_SYSTEM_PASSKEYS__", { platform: null, prf: false });
    expect(WebauthnClient.isWebauthnAvailable()).toBe(true);
    vi.stubGlobal("__LAKKO_SYSTEM_PASSKEYS__", "yes");
    expect(WebauthnClient.isWebauthnAvailable()).toBe(false);
  });

  it("an action that needs a passkey says where to do it", () => {
    const err = new WebauthnUnsupportedError();
    expect(screenText(err)).toBe(
      "This needs your passkey, and passkeys don't work in the Lakko app on this computer. Do it in Lakko on your phone or on the Lakko website.",
    );
    expect(passkeyErrorKey(err)).toBe("desktop.passkey.needed");
    platform.desktop = false;
    expect(screenText(err)).toBeNull();
    expect(passkeyErrorKey(err)).toBe("settings.passkeys.error.unsupported");
  });

  it("the recovery screen has no passkey row", () => {
    const ids = recoverMethodGroups({ threeWords: false, passkeys: false }).flatMap((g) =>
      g.methods.map((m) => m.id),
    );
    expect(ids).toEqual(["device", "phrase", "totp", "email"]);
  });

  it("an account with no passkey still gets the server's 404 for an action, without WebAuthn", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn(() => Promise.resolve(new Response("no passkey", { status: 404 }))),
    );
    const c = new WebauthnClient("https://example.invalid");
    c.setSessionToken("token");
    const err = await c.assertAction("aGFzaA").catch((e: unknown) => e);
    expect(err).toBeInstanceOf(WebauthnHttpError);
    expect((err as WebauthnHttpError).status).toBe(404);
  });

  it("an account with a passkey gets the desktop line, not a ceremony", async () => {
    const get = vi.fn(() => Promise.resolve(null));
    vi.stubGlobal("navigator", { ...globalThis.navigator, credentials: { create: get, get } });
    vi.stubGlobal(
      "fetch",
      vi.fn(() =>
        Promise.resolve(
          new Response(JSON.stringify({ options: { publicKey: { challenge: "AA", allowCredentials: [] } } }), {
            status: 200,
            headers: { "content-type": "application/json" },
          }),
        ),
      ),
    );
    const c = new WebauthnClient("https://example.invalid");
    c.setSessionToken("token");
    const err = await c.assertAction("aGFzaA").catch((e: unknown) => e);
    expect(err).toBeInstanceOf(WebauthnUnsupportedError);
    expect(get).not.toHaveBeenCalled();
  });
});
