// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * Passkeys in the desktop app, made and used by the operating system through
 * the host (ADR-0085 amendment "Passkeys through the operating system",
 * 2026-12-01).
 *
 * The desktop app's page is served from the app's own scheme, so the
 * webview's WebAuthn refuses Lakko's relying party. Where the build can, the
 * host runs the ceremony itself (macOS AuthenticationServices, Windows
 * webauthn.dll), attached to the main Lakko window, and answers with the
 * same credential JSON the browser path sends to `services/auth`. The host
 * says what it can do through a read-only global set before any page script
 * runs; without it the desktop app has no passkeys (Linux, a Mac build
 * without the associated-domains entitlement).
 *
 * The PRF outputs come back beside the credential and stay in this page:
 * the caller never forwards them (`webauthn-client.ts`).
 */

import { isDesktop } from "./index";

/** Path prefix of the host's passkey routes (`passkeys.rs`). */
export const HOST_PASSKEYS_PATH = "/__host/passkeys";

/** The global the host sets when this build can make and use passkeys. */
export const SYSTEM_PASSKEYS_GLOBAL = "__LAKKO_SYSTEM_PASSKEYS__";

/** What unlocks a passkey made on this computer, as the host reports it. */
export type SystemPasskeyPlatform = "touch-id" | "windows-hello";

/** What the host's passkeys can do. */
export interface SystemPasskeys {
  /** The computer's own authenticator, `null` when it has none the host
   *  can name (passkeys then come from a password manager or a key). */
  readonly platform: SystemPasskeyPlatform | null;
  /** Whether the host can evaluate PRF (keys restored with a passkey). */
  readonly prf: boolean;
}

/**
 * Read the host's global. Absent, or anything that is not an object, is no
 * passkeys at all; an unknown `platform` is no platform authenticator; a
 * `prf` that is not `true` is no PRF.
 */
export function systemPasskeysOf(value: unknown): SystemPasskeys | null {
  if (typeof value !== "object" || value === null) return null;
  const o = value as Record<string, unknown>;
  const platform: SystemPasskeyPlatform | null =
    o.platform === "touch-id" || o.platform === "windows-hello" ? o.platform : null;
  return { platform, prf: o.prf === true };
}

/** This page's host passkeys; `null` outside the desktop app or without
 *  the global. */
export function hostSystemPasskeys(): SystemPasskeys | null {
  if (!isDesktop()) return null;
  return systemPasskeysOf((globalThis as Record<string, unknown>)[SYSTEM_PASSKEYS_GLOBAL]);
}

/** The host's refusal codes (`{ "error": code }`). `refused-rp`: the options
 *  named a relying party other than this deployment's. */
export type HostPasskeyErrorCode = "cancelled" | "excluded" | "unsupported" | "refused-rp" | "failed";

const ERROR_CODES: readonly HostPasskeyErrorCode[] = [
  "cancelled",
  "excluded",
  "unsupported",
  "refused-rp",
  "failed",
];

/** A host ceremony that did not produce a credential. */
export class HostPasskeyError extends Error {
  override name = "HostPasskeyError";
  constructor(public readonly code: HostPasskeyErrorCode) {
    super(`host passkey ceremony: ${code}`);
  }
}

/** The PRF block of a host answer, decoded. Each output is 32 bytes or
 *  `null`. A secret: never sent to a server, never logged. */
export interface HostPrfResult {
  readonly enabled: boolean | null;
  readonly first: Uint8Array | null;
  readonly second: Uint8Array | null;
}

/** What one host ceremony answers. `credential` is the JSON
 *  `services/auth` takes, unread here beyond its shape. */
export interface HostCeremonyAnswer {
  readonly credential: Record<string, unknown>;
  readonly prf: HostPrfResult;
}

type Fetch = (input: string, init?: RequestInit) => Promise<Response>;

function b64urlToBytes(s: string): Uint8Array | null {
  if (!/^[A-Za-z0-9_-]*$/.test(s)) return null;
  const padded = s + "===".slice((s.length + 3) % 4);
  try {
    const binary = atob(padded.replace(/-/g, "+").replace(/_/g, "/"));
    const out = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i += 1) out[i] = binary.charCodeAt(i);
    return out;
  } catch {
    return null;
  }
}

/** URL-safe base64 without padding, the form the host takes. */
export function bytesToB64url(bytes: Uint8Array): string {
  let binary = "";
  for (let i = 0; i < bytes.length; i += 1) binary += String.fromCharCode(bytes[i] as number);
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function prfOutput(v: unknown): Uint8Array | null {
  if (typeof v !== "string") return null;
  const bytes = b64urlToBytes(v);
  return bytes !== null && bytes.length === 32 ? bytes : null;
}

/** Decode a host answer; anything without a credential object is `null`. */
export function parseHostCeremonyAnswer(value: unknown): HostCeremonyAnswer | null {
  if (typeof value !== "object" || value === null) return null;
  const o = value as Record<string, unknown>;
  const cred = o.credential;
  if (typeof cred !== "object" || cred === null) return null;
  const c = cred as Record<string, unknown>;
  if (
    typeof c.id !== "string" ||
    typeof c.rawId !== "string" ||
    c.type !== "public-key" ||
    typeof c.response !== "object" ||
    c.response === null
  ) {
    return null;
  }
  const p = (typeof o.prf === "object" && o.prf !== null ? o.prf : {}) as Record<string, unknown>;
  return {
    credential: c,
    prf: {
      enabled: typeof p.enabled === "boolean" ? p.enabled : null,
      first: prfOutput(p.first),
      second: prfOutput(p.second),
    },
  };
}

/** The refusal code of an error body; anything unrecognised is `failed`. */
export function hostPasskeyErrorCodeOf(value: unknown): HostPasskeyErrorCode {
  const o = (typeof value === "object" && value !== null ? value : {}) as Record<string, unknown>;
  return ERROR_CODES.find((c) => c === o.error) ?? "failed";
}

/**
 * Run one ceremony in the host. `publicKey` is the server's options JSON as
 * `/webauthn/register/start`, `/webauthn/auth/start` or `/auth/action/start`
 * returned it; the salts are the PRF inputs in the order the browser path
 * gives them (`first`, then `second`). Throws {@link HostPasskeyError} on a
 * refusal, a host that cannot be reached or an answer of the wrong shape.
 */
export async function hostPasskeyCeremony(
  op: "create" | "get",
  publicKey: unknown,
  prf: { readonly first?: Uint8Array | undefined; readonly second?: Uint8Array | undefined } = {},
  fetchImpl: Fetch = (input, init) => fetch(input, init),
): Promise<HostCeremonyAnswer> {
  const body: Record<string, unknown> = { publicKey };
  if (prf.first !== undefined) body.prfFirst = bytesToB64url(prf.first);
  if (prf.second !== undefined) body.prfSecond = bytesToB64url(prf.second);
  let res: Response;
  try {
    res = await fetchImpl(`${HOST_PASSKEYS_PATH}/${op}`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify(body),
    });
  } catch {
    throw new HostPasskeyError("failed");
  }
  let parsed: unknown;
  try {
    parsed = await res.json();
  } catch {
    parsed = null;
  }
  if (!res.ok) throw new HostPasskeyError(hostPasskeyErrorCodeOf(parsed));
  const answer = parseHostCeremonyAnswer(parsed);
  if (answer === null) throw new HostPasskeyError("failed");
  return answer;
}
