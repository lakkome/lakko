// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * A call starting pauses every voice message, video note and audio file that
 * is playing, on whatever screen it plays, so no message plays into the
 * call. The players register here; the call
 * host calls {@link interruptPlayback} once, when the call takes the device's
 * audio ({@link callStartsPlaybackInterrupt}).
 *
 * Paused, not stopped: the person can resume the message after the call.
 * Auto-continue to the next voice message is dropped, so nothing starts on its
 * own during the call.
 */

const players = new Set<() => void>();

/** Register a pause for every call start. Returns the unregister. */
export function onPlaybackInterrupt(pause: () => void): () => void {
  players.add(pause);
  return () => {
    players.delete(pause);
  };
}

/** Pause everything registered. A failing player does not stop the rest. */
export function interruptPlayback(): void {
  for (const pause of [...players]) {
    try {
      pause();
    } catch (err) {
      console.warn("[media] could not pause for the call", err instanceof Error ? err.name : "unknown");
    }
  }
}

/**
 * Whether this change of "the call holds the device's audio" is the start of
 * a call: off (or unknown, the first reading) to on. Staying on, or a call
 * ending, interrupts nothing.
 */
export function callStartsPlaybackInterrupt(holds: boolean, before: boolean | undefined): boolean {
  return holds && before !== true;
}
