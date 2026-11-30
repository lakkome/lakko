// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * Which passkey rows the "Protect your account" step shows in a browser
 * (docs/ux/identity-recovery.md 19.1a, "The passkey row is named by what
 * unlocks this device", 2026-11-30). Every row runs the same passkey
 * creation; only its title, line and icon say how this device will confirm
 * the person. Pure: the facts are read by {@link readPasskeyDeviceFacts}.
 *
 *   - A browser never names the sensor: on a Mac, an iPhone or Android it
 *     cannot tell Face ID from Touch ID or a fingerprint from a face, so a
 *     device that can make a passkey itself gets `Screen lock`, and Windows
 *     gets `Windows Hello`.
 *   - A browser that can use passkeys but cannot make one on this device
 *     gets `Your phone` (the browser offers a code to scan with a phone).
 *   - No WebAuthn at all: no row.
 *   - The desktop app: no row. Its page is served from the app's own scheme
 *     (`lakkoapp://localhost`, `http://lakkoapp.localhost`), and WebAuthn
 *     refuses a relying-party id (`lakko.me`) that is not the page's own
 *     domain, so every row would fail.
 */
import type { IconName } from "../../ui/icons";

/** One passkey row of the step, named by what confirms the person. */
export type PasskeyRowKind =
  | "face_id"
  | "touch_id"
  | "fingerprint"
  | "face_unlock"
  | "windows_hello"
  | "screen_lock"
  | "phone";

/** What a browser can tell about making a passkey here. */
export interface PasskeyDeviceFacts {
  /** This page runs in the desktop app. */
  readonly desktopApp: boolean;
  /** `PublicKeyCredential` and `navigator.credentials` exist. */
  readonly webauthn: boolean;
  /**
   * `isUserVerifyingPlatformAuthenticatorAvailable()`: `true` this device
   * makes a passkey itself, `false` it cannot, `null` the browser did not
   * answer (rejected, or not within {@link PLATFORM_ANSWER_WAIT_MS}).
   */
  readonly platformAuthenticator: boolean | null;
  /** The browser runs on Windows. */
  readonly windows: boolean;
}

/**
 * The passkey rows, in the spec's order. A browser that did not answer is
 * one that "does not say which": `Screen lock`, since a passkey can still be
 * made through the browser's own sheet.
 */
export function browserPasskeyRows(f: PasskeyDeviceFacts): PasskeyRowKind[] {
  if (f.desktopApp || !f.webauthn) return [];
  if (f.platformAuthenticator === false) return ["phone"];
  if (f.platformAuthenticator === true && f.windows) return ["windows_hello"];
  return ["screen_lock"];
}

/** Title, line, icon and password-screen line of each row (catalog keys of
 *  2026-11-30). */
export const PASSKEY_ROW: Record<
  PasskeyRowKind,
  { icon: IconName; titleKey: string; bodyKey: string; passwordKey: string }
> = {
  face_id: {
    icon: "face-id",
    titleKey: "protect.passkey.face_id.title",
    bodyKey: "protect.passkey.face_id.body",
    passwordKey: "protect.passkey.face_id.password",
  },
  touch_id: {
    icon: "fingerprint",
    titleKey: "protect.passkey.touch_id.title",
    bodyKey: "protect.passkey.touch_id.body",
    passwordKey: "protect.passkey.touch_id.password",
  },
  fingerprint: {
    icon: "fingerprint",
    titleKey: "protect.passkey.fingerprint.title",
    bodyKey: "protect.passkey.fingerprint.body",
    passwordKey: "protect.passkey.fingerprint.password",
  },
  face_unlock: {
    icon: "face-id",
    titleKey: "protect.passkey.face_unlock.title",
    bodyKey: "protect.passkey.face_unlock.body",
    passwordKey: "protect.passkey.face_unlock.password",
  },
  windows_hello: {
    icon: "lock",
    titleKey: "protect.passkey.windows_hello.title",
    bodyKey: "protect.passkey.windows_hello.body",
    passwordKey: "protect.passkey.windows_hello.password",
  },
  screen_lock: {
    icon: "lock",
    titleKey: "protect.passkey.screen_lock.title",
    bodyKey: "protect.passkey.screen_lock.body",
    passwordKey: "protect.passkey.screen_lock.password",
  },
  phone: {
    icon: "smartphone-arrow",
    titleKey: "protect.passkey.phone.title",
    bodyKey: "protect.passkey.phone.body",
    passwordKey: "protect.passkey.phone.password",
  },
};

/** Whether a platform string or user agent names Windows. */
export function isWindowsPlatform(
  uaDataPlatform: string | undefined,
  userAgent: string | undefined,
): boolean {
  if (typeof uaDataPlatform === "string" && uaDataPlatform.length > 0)
    return uaDataPlatform === "Windows";
  return typeof userAgent === "string" && /\bWindows\b/.test(userAgent);
}

/**
 * How long the step waits for the browser to say whether it can make a
 * passkey itself. Chosen, not measured: the call answers at once in the
 * browsers tried; an embedding that never answers gets `Screen lock`.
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
    const answer = await Promise.race([ask().then((v) => v === true), timeout]);
    return answer;
  } catch {
    return null;
  } finally {
    if (timer !== undefined) clearTimeout(timer);
  }
}

/** Read {@link PasskeyDeviceFacts} from this page. */
export async function readPasskeyDeviceFacts(
  desktopApp: boolean,
  webauthn: boolean,
): Promise<PasskeyDeviceFacts> {
  const nav:
    (Navigator & { userAgentData?: { platform?: string } }) | undefined =
    typeof navigator === "undefined" ? undefined : navigator;
  const windows = isWindowsPlatform(
    nav?.userAgentData?.platform,
    nav?.userAgent,
  );
  if (desktopApp || !webauthn)
    return { desktopApp, webauthn, platformAuthenticator: null, windows };
  const pkc = (
    globalThis as {
      PublicKeyCredential?: {
        isUserVerifyingPlatformAuthenticatorAvailable?: () => Promise<boolean>;
      };
    }
  ).PublicKeyCredential;
  const fn = pkc?.isUserVerifyingPlatformAuthenticatorAvailable;
  const platformAuthenticator = await askPlatformAuthenticator(
    typeof fn === "function" ? () => fn.call(pkc) : undefined,
  );
  return { desktopApp, webauthn, platformAuthenticator, windows };
}
