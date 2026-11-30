// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import { describe, expect, it } from "vitest";

import { t } from "../../l10n";
import {
  askPlatformAuthenticator,
  browserPasskeyRows,
  isWindowsPlatform,
  PASSKEY_ROW,
  type PasskeyDeviceFacts,
  type PasskeyRowKind,
} from "./passkey-rows";

const facts = (over: Partial<PasskeyDeviceFacts> = {}): PasskeyDeviceFacts => ({
  desktopApp: false,
  webauthn: true,
  platformAuthenticator: true,
  windows: false,
  ...over,
});

describe("the passkey rows a browser shows (UX 19.1a, 2026-11-30)", () => {
  it("is Screen lock where this device makes the passkey itself and is not Windows", () => {
    expect(browserPasskeyRows(facts())).toEqual(["screen_lock"]);
  });

  it("is Windows Hello on Windows when this computer makes the passkey itself", () => {
    expect(browserPasskeyRows(facts({ windows: true }))).toEqual(["windows_hello"]);
  });

  it("is Your phone where WebAuthn exists but this device cannot make a passkey, on Windows too", () => {
    expect(browserPasskeyRows(facts({ platformAuthenticator: false }))).toEqual(["phone"]);
    expect(browserPasskeyRows(facts({ platformAuthenticator: false, windows: true }))).toEqual(["phone"]);
  });

  it("is Screen lock when the browser did not answer, never a guessed sensor", () => {
    expect(browserPasskeyRows(facts({ platformAuthenticator: null }))).toEqual(["screen_lock"]);
    expect(browserPasskeyRows(facts({ platformAuthenticator: null, windows: true }))).toEqual(["screen_lock"]);
  });

  it("has no row without WebAuthn", () => {
    expect(browserPasskeyRows(facts({ webauthn: false }))).toEqual([]);
    expect(browserPasskeyRows(facts({ webauthn: false, platformAuthenticator: false }))).toEqual([]);
  });

  it("has no row in the desktop app, whatever the webview says", () => {
    for (const platformAuthenticator of [true, false, null]) {
      for (const windows of [true, false]) {
        expect(browserPasskeyRows(facts({ desktopApp: true, platformAuthenticator, windows }))).toEqual([]);
      }
    }
  });

  it("never names a sensor in a browser", () => {
    const sensors: PasskeyRowKind[] = ["face_id", "touch_id", "fingerprint", "face_unlock"];
    for (const desktopApp of [true, false])
      for (const webauthn of [true, false])
        for (const platformAuthenticator of [true, false, null])
          for (const windows of [true, false]) {
            const rows = browserPasskeyRows({ desktopApp, webauthn, platformAuthenticator, windows });
            expect(rows.some((r) => sensors.includes(r))).toBe(false);
            expect(rows.length).toBeLessThanOrEqual(1);
          }
  });

  it("has a catalog title and line for every row, with the spec's English text", () => {
    const want: Record<PasskeyRowKind, [string, string]> = {
      face_id: ["Face ID", "Get back in by looking at the screen."],
      touch_id: ["Touch ID", "Get back in with your fingerprint."],
      fingerprint: ["Fingerprint", "Get back in with your fingerprint."],
      face_unlock: ["Face unlock", "Get back in by looking at the screen."],
      windows_hello: ["Windows Hello", "Get back in with your face, fingerprint or PIN."],
      screen_lock: ["Screen lock", "Get back in the same way you unlock this device."],
      phone: ["Your phone", "Scan a code with your phone and keep the key there."],
    };
    for (const kind of Object.keys(want) as PasskeyRowKind[]) {
      expect(t(PASSKEY_ROW[kind].titleKey)).toBe(want[kind][0]);
      expect(t(PASSKEY_ROW[kind].bodyKey)).toBe(want[kind][1]);
    }
  });
});

describe("Windows", () => {
  it("is read from the client hint first, then the user agent", () => {
    expect(isWindowsPlatform("Windows", undefined)).toBe(true);
    expect(isWindowsPlatform("macOS", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")).toBe(false);
    expect(isWindowsPlatform(undefined, "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")).toBe(true);
    expect(isWindowsPlatform("", "Mozilla/5.0 (Windows NT 10.0)")).toBe(true);
    expect(isWindowsPlatform(undefined, "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)")).toBe(false);
    expect(isWindowsPlatform(undefined, undefined)).toBe(false);
  });
});

describe("asking the browser", () => {
  it("passes the answer through", async () => {
    expect(await askPlatformAuthenticator(() => Promise.resolve(true))).toBe(true);
    expect(await askPlatformAuthenticator(() => Promise.resolve(false))).toBe(false);
  });

  it("is unknown when there is nothing to ask, the call rejects or throws", async () => {
    expect(await askPlatformAuthenticator(undefined)).toBeNull();
    expect(await askPlatformAuthenticator(() => Promise.reject(new Error("no")))).toBeNull();
    expect(
      await askPlatformAuthenticator(() => {
        throw new Error("no");
      }),
    ).toBeNull();
  });

  it("is unknown when the browser never answers", async () => {
    expect(await askPlatformAuthenticator(() => new Promise<boolean>(() => {}), 10)).toBeNull();
  });
});
