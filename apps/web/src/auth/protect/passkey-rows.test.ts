// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import { describe, expect, it } from "vitest";

import { t } from "../../l10n";
import {
  askPlatformAuthenticator,
  browserPasskeyRows,
  desktopPasskeyFacts,
  PASSKEY_ROW,
  passkeyOs,
  type PasskeyDeviceFacts,
  type PasskeyOs,
  type PasskeyRowKind,
} from "./passkey-rows";

const facts = (over: Partial<PasskeyDeviceFacts> = {}): PasskeyDeviceFacts => ({
  desktopApp: false,
  webauthn: true,
  platformAuthenticator: true,
  os: "other",
  ...over,
});

describe("the passkey rows a browser shows (UX 19.1a, rows replaced 2026-11-30)", () => {
  it("is Touch ID then Passkey on a Mac that makes a passkey on the computer", () => {
    expect(browserPasskeyRows(facts({ os: "mac" }))).toEqual(["touch_id", "manager"]);
  });

  it("is Windows Hello then Passkey on Windows that makes a passkey on the computer", () => {
    expect(browserPasskeyRows(facts({ os: "windows" }))).toEqual(["windows_hello", "manager"]);
  });

  it("is Passkey alone where the browser does not say what the device has", () => {
    expect(browserPasskeyRows(facts({ os: "other" }))).toEqual(["manager"]);
    for (const os of ["mac", "windows", "other"] as PasskeyOs[]) {
      expect(browserPasskeyRows(facts({ os, platformAuthenticator: false }))).toEqual(["manager"]);
      expect(browserPasskeyRows(facts({ os, platformAuthenticator: null }))).toEqual(["manager"]);
    }
  });

  it("has no row without WebAuthn, nor in a desktop app without host passkeys", () => {
    for (const os of ["mac", "windows", "other"] as PasskeyOs[]) {
      for (const platformAuthenticator of [true, false, null]) {
        expect(browserPasskeyRows(facts({ os, platformAuthenticator, webauthn: false }))).toEqual([]);
        expect(
          browserPasskeyRows(facts({ os, platformAuthenticator, webauthn: false, desktopApp: true })),
        ).toEqual([]);
      }
      expect(browserPasskeyRows(desktopPasskeyFacts(null, os))).toEqual([]);
    }
  });

  it("in the desktop app, names the sensor the host reports (ADR-0085, 2026-12-01)", () => {
    for (const os of ["mac", "windows", "other"] as PasskeyOs[]) {
      expect(browserPasskeyRows(desktopPasskeyFacts({ platform: "touch-id", prf: true }, os))).toEqual([
        "touch_id",
        "manager",
      ]);
      expect(browserPasskeyRows(desktopPasskeyFacts({ platform: "windows-hello", prf: false }, os))).toEqual([
        "windows_hello",
        "manager",
      ]);
      expect(browserPasskeyRows(desktopPasskeyFacts({ platform: null, prf: true }, os))).toEqual(["manager"]);
    }
  });

  it("always ends with Passkey when it shows anything, and never shows the removed rows", () => {
    for (const os of ["mac", "windows", "other"] as PasskeyOs[])
      for (const platformAuthenticator of [true, false, null]) {
        const rows = browserPasskeyRows(facts({ os, platformAuthenticator }));
        expect(rows[rows.length - 1]).toBe("manager");
        expect(rows.some((r) => ["face_id", "fingerprint", "face_unlock"].includes(r))).toBe(false);
      }
  });

  it("has a catalog title, line and password line for every row, with the spec's English text", () => {
    const want: Record<PasskeyRowKind, [string, string, string]> = {
      face_id: ["Face ID", "Get back in by looking at the screen.", "Enter your password to turn on Face ID."],
      touch_id: ["Touch ID", "Get back in with your fingerprint.", "Enter your password to turn on Touch ID."],
      fingerprint: [
        "Fingerprint",
        "Get back in with your fingerprint.",
        "Enter your password to turn on fingerprint.",
      ],
      face_unlock: [
        "Face unlock",
        "Get back in by looking at the screen.",
        "Enter your password to turn on face unlock.",
      ],
      windows_hello: [
        "Windows Hello",
        "Get back in with your face, fingerprint or PIN.",
        "Enter your password to turn on Windows Hello.",
      ],
      manager: [
        "Passkey",
        "Keep a key in your password manager.",
        "Enter your password to add a passkey to your password manager.",
      ],
    };
    for (const kind of Object.keys(want) as PasskeyRowKind[]) {
      expect(t(PASSKEY_ROW[kind].titleKey)).toBe(want[kind][0]);
      expect(t(PASSKEY_ROW[kind].bodyKey)).toBe(want[kind][1]);
      expect(t(PASSKEY_ROW[kind].passwordKey)).toBe(want[kind][2]);
    }
    expect(PASSKEY_ROW.manager.icon).toBe("key");
  });
});

describe("the operating system", () => {
  it("is read from the client hint first", () => {
    expect(passkeyOs("Windows", "Macintosh", 0)).toBe("windows");
    expect(passkeyOs("macOS", undefined, 0)).toBe("mac");
    expect(passkeyOs("Linux", "Windows", 0)).toBe("other");
    expect(passkeyOs("Android", undefined, 5)).toBe("other");
  });

  it("then from the user agent, and an iPad posing as a Mac is not a Mac", () => {
    expect(passkeyOs(undefined, "Mozilla/5.0 (Windows NT 10.0; Win64; x64)", 0)).toBe("windows");
    expect(passkeyOs("", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)", 0)).toBe("mac");
    expect(passkeyOs(undefined, "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)", 5)).toBe("other");
    expect(passkeyOs(undefined, "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X)", 5)).toBe("other");
    expect(passkeyOs(undefined, "Mozilla/5.0 (X11; Linux x86_64)", 0)).toBe("other");
    expect(passkeyOs(undefined, undefined, undefined)).toBe("other");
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
