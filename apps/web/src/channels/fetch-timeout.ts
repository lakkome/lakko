// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * A time bound on every channels-service request (2026-11-29).
 *
 * The publisher pass runs behind a `running` latch
 * (`ChannelPublisherLoops.tsx`): while one pass is awaited, a later tick only
 * asks for one more pass. A request that never settled (a connection the
 * browser kept open with no answer) held the latch for the rest of the page,
 * and no later pass ran. Every channels request now gives up after
 * {@link CHANNELS_FETCH_TIMEOUT_MS} and fails as the network fails (a
 * `TypeError`), which every caller already treats as "try again later".
 */

/** How long one channels request may take before it is given up (chosen,
 *  not measured: long enough for a stage chunk of 5000 envelopes on a slow
 *  link, short enough that a hung request does not stop the passes for
 *  long). */
export const CHANNELS_FETCH_TIMEOUT_MS = 60_000;

type AbortSignalStatics = {
  timeout?: (ms: number) => AbortSignal;
  any?: (signals: AbortSignal[]) => AbortSignal;
};

/** `init` with a signal that aborts after `ms`, combined with the caller's
 *  own signal when the platform can combine them. Where the platform has no
 *  `AbortSignal.timeout`, `init` is returned as it came. Pure apart from the
 *  signal it creates. */
export function withTimeout(init: RequestInit | undefined, ms: number = CHANNELS_FETCH_TIMEOUT_MS): {
  readonly init: RequestInit | undefined;
  readonly timeoutSignal: AbortSignal | null;
} {
  const statics = (globalThis as { AbortSignal?: AbortSignalStatics }).AbortSignal;
  if (statics === undefined || typeof statics.timeout !== "function") return { init, timeoutSignal: null };
  const timeoutSignal = statics.timeout(ms);
  const own = init?.signal ?? null;
  if (own === null) return { init: { ...init, signal: timeoutSignal }, timeoutSignal };
  // A caller's own signal is kept; the bound is added only where the two can
  // be combined.
  if (typeof statics.any !== "function") return { init, timeoutSignal: null };
  return { init: { ...init, signal: statics.any([own, timeoutSignal]) }, timeoutSignal };
}

/** Send `url` with the time bound. A request the bound gave up on rejects
 *  with a `TypeError`, as an unreachable network does; any other rejection
 *  (the caller's own abort, the network) comes through as it was. */
export async function fetchWithTimeout(
  send: (input: string, init?: RequestInit) => Promise<Response>,
  url: string,
  init?: RequestInit,
  ms: number = CHANNELS_FETCH_TIMEOUT_MS,
): Promise<Response> {
  const bounded = withTimeout(init, ms);
  try {
    return await send(url, bounded.init);
  } catch (err) {
    if (bounded.timeoutSignal?.aborted === true) {
      throw new TypeError("the channels request timed out");
    }
    throw err;
  }
}
