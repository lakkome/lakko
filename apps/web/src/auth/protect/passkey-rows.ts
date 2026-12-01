// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * Which passkey rows the "Protect your account" step shows in a browser
 * (docs/ux/identity-recovery.md 19.1a, "Rows replaced the same day",
 * 2026-11-30, maintainer): the biometric row this computer has, then always
 * `Passkey` ("Keep a key in your password manager."). Every row opens the
 * same system sheet, where the person picks the password manager and
 * confirms; only the title, line and icon differ. Pure: the facts are read
 * by {@link readPasskeyDeviceFacts}.
 *
 *   - A Mac that can make a passkey on the computer: `Touch ID`, `Passkey`.
 *   - Windows that can: `Windows Hello`, `Passkey`.
 *   - Any other browser (an iPhone, iPad, Android or Linux browser, or one
 *     that cannot or does not say): `Passkey` alone. A browser never names a
 *     sensor it cannot see.
 *   - No WebAuthn at all: no row.
 *   - The desktop app (ADR-0085 amendment of 2026-12-01): the host makes
 *     the passkey through the operating system and says what this computer
 *     has (`__LAKKO_SYSTEM_PASSKEYS__`, {@link desktopPasskeyFacts}):
 *     `touch-id` gives `Touch ID`, `Passkey`; `windows-hello` gives
 *     `Windows Hello`, `Passkey`; none named gives `Passkey` alone. Without
 *     the global (Linux, a Mac build without the associated-domains
 *     entitlement) there is no row: the webview's own WebAuthn refuses the
 *     relying party, since the page is served from the app's own scheme.
 *
 * `Screen lock` and `Your phone` (the first version of the same day) are
 * gone.
 */
import type { IconName } from "../../ui/icons";
import { hostSystemPasskeys, type SystemPasskeys } from "../../platform/host-passkeys";

/** One passkey row of the step. `manager` is the `Passkey` row. */
export type PasskeyRowKind =
  | "face_id"
  | "touch_id"
  | "fingerprint"
  | "face_unlock"
  | "windows_hello"
  | "manager";

/** The operating system a browser runs on, as far as the step cares. */
export type PasskeyOs = "mac" | "windows" | "other";

/** What a browser can tell about making a passkey here. */
export interface PasskeyDeviceFacts {
  /** This page runs in the desktop app. */
  readonly desktopApp: boolean;
  /** Passkeys can be made here: in a browser, `PublicKeyCredential` and
   *  `navigator.credentials` exist; in the desktop app, the host set its
   *  passkey global. */
  readonly webauthn: boolean;
  /**
   * `isUserVerifyingPlatformAuthenticatorAvailable()`: `true` this computer
   * makes a passkey itself, `false` it cannot, `null` the browser did not
   * answer (rejected, or not within {@link PLATFORM_ANSWER_WAIT_MS}).
   */
  readonly platformAuthenticator: boolean | null;
  readonly os: PasskeyOs;
}

/** The passkey rows, in the spec's order. */
export function browserPasskeyRows(f: PasskeyDeviceFacts): PasskeyRowKind[] {
  if (!f.webauthn) return [];
  if (f.platformAuthenticator === true && f.os === "mac") return ["touch_id", "manager"];
  if (f.platformAuthenticator === true && f.os === "windows") return ["windows_hello", "manager"];
  return ["manager"];
}

type RowLook = { icon: IconName; titleKey: string; bodyKey: string; passwordKey: string };

function look(kind: string, icon: IconName): RowLook {
  return {
    icon,
    titleKey: `protect.passkey.${kind}.title`,
    bodyKey: `protect.passkey.${kind}.body`,
    passwordKey: `protect.passkey.${kind}.password`,
  };
}

/** Title, line, icon and password-screen line of each row (catalog keys of
 *  2026-11-30). */
export const PASSKEY_ROW: Record<PasskeyRowKind, RowLook> = {
  face_id: look("face_id", "face-id"),
  touch_id: look("touch_id", "fingerprint"),
  fingerprint: look("fingerprint", "fingerprint"),
  face_unlock: look("face_unlock", "face-id"),
  windows_hello: look("windows_hello", "lock"),
  manager: look("manager", "key"),
};

/**
 * The operating system from the client hint, else the user agent. An iPad
 * whose Safari reports a Mac user agent has touch points; a Mac has none,
 * so it is `other` (a browser never guesses an iPad's sensor).
 */
export function passkeyOs(
  uaDataPlatform: string | undefined,
  userAgent: string | undefined,
  maxTouchPoints: number | undefined,
): PasskeyOs {
  if (typeof uaDataPlatform === "string" && uaDataPlatform.length > 0) {
    if (uaDataPlatform === "Windows") return "windows";
    if (uaDataPlatform === "macOS") return "mac";
    return "other";
  }
  if (typeof userAgent !== "string") return "other";
  if (/\bWindows\b/.test(userAgent)) return "windows";
  if (/\bMacintosh\b/.test(userAgent) && (maxTouchPoints ?? 0) <= 1) return "mac";
  return "other";
}

/**
 * How long the step waits for the browser to say whether it can make a
 * passkey itself. Chosen, not measured: the call answers at once in the
 * browsers tried; an embedding that never answers gets `Passkey` alone.
 */
export const PLATFORM_ANSWER_WAIT_MS = 3_000;

/** Ask the browser, bounded; a rejection or no answer is `null`. */
export async function askPlatformAuthenticator(
  ask: (() => Promise<boolean>) | undefined,
  waitMs: number = PLATFORM_ANSWER_WAIT_MS,
): Promise<boolean | null> {
  if (ask === undefined) return null;
  let timer: ReturnType<typeof setTimeout> | undefined;
  const timeout = new Promise<null>((resolve) => {
    timer = setTimeout(() => resolve(null), waitMs);
  });
  try {
    return await Promise.race([ask().then((v) => v === true), timeout]);
  } catch {
    return null;
  } finally {
    if (timer !== undefined) clearTimeout(timer);
  }
}

/**
 * The facts in the desktop app, from what the host reported: no global, no
 * passkeys; otherwise the computer's own authenticator decides the first
 * row, and its operating system comes from the host rather than the user
 * agent, so a named sensor always matches the computer.
 */
export function desktopPasskeyFacts(system: SystemPasskeys | null, uaOs: PasskeyOs): PasskeyDeviceFacts {
  if (system === null) return { desktopApp: true, webauthn: false, platformAuthenticator: null, os: uaOs };
  if (system.platform === "touch-id") return { desktopApp: true, webauthn: true, platformAuthenticator: true, os: "mac" };
  if (system.platform === "windows-hello") {
    return { desktopApp: true, webauthn: true, platformAuthenticator: true, os: "windows" };
  }
  return { desktopApp: true, webauthn: true, platformAuthenticator: false, os: uaOs };
}

/** Read {@link PasskeyDeviceFacts} from this page. */
export async function readPasskeyDeviceFacts(
  desktopApp: boolean,
  webauthn: boolean,
): Promise<PasskeyDeviceFacts> {
  const nav: (Navigator & { userAgentData?: { platform?: string } }) | undefined =
    typeof navigator === "undefined" ? undefined : navigator;
  const os = passkeyOs(nav?.userAgentData?.platform, nav?.userAgent, nav?.maxTouchPoints);
  if (desktopApp) return desktopPasskeyFacts(webauthn ? hostSystemPasskeys() : null, os);
  if (!webauthn) return { desktopApp, webauthn, platformAuthenticator: null, os };
  const pkc = (
    globalThis as {
      PublicKeyCredential?: { isUserVerifyingPlatformAuthenticatorAvailable?: () => Promise<boolean> };
    }
  ).PublicKeyCredential;
  const fn = pkc?.isUserVerifyingPlatformAuthenticatorAvailable;
  const platformAuthenticator = await askPlatformAuthenticator(
    typeof fn === "function" ? () => fn.call(pkc) : undefined,
  );
  return { desktopApp, webauthn, platformAuthenticator, os };
}
