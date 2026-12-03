// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * A call starting pauses the voice message, video note or audio file that
 * plays, on every screen, and drops a pending auto-continue.
 */
import { describe, expect, it } from "vitest";

import { claimPlayback, releasePlayback } from "../attach/audio-exclusive";
import { createMediaHub } from "./media-hub";
import { callStartsPlaybackInterrupt, interruptPlayback, onPlaybackInterrupt } from "./playback-interrupt";

describe("callStartsPlaybackInterrupt", () => {
  it("fires only when the call starts holding the device's audio", () => {
    expect(callStartsPlaybackInterrupt(true, undefined)).toBe(true);
    expect(callStartsPlaybackInterrupt(true, false)).toBe(true);
    expect(callStartsPlaybackInterrupt(true, true)).toBe(false);
    expect(callStartsPlaybackInterrupt(false, true)).toBe(false);
    expect(callStartsPlaybackInterrupt(false, undefined)).toBe(false);
  });
});

describe("interruptPlayback", () => {
  it("pauses every registered player, past one that throws, and none unregistered", () => {
    const paused: string[] = [];
    const a = onPlaybackInterrupt(() => paused.push("a"));
    const bad = onPlaybackInterrupt(() => {
      throw new Error("gone");
    });
    const b = onPlaybackInterrupt(() => paused.push("b"));
    interruptPlayback();
    expect(paused).toEqual(["a", "b"]);
    a();
    bad();
    b();
    interruptPlayback();
    expect(paused).toEqual(["a", "b"]);
  });

  it("pauses the voice message a chat's hub is playing and drops auto-continue", () => {
    const hub = createMediaHub({
      voiceQueue: () => [
        { key: "v1", isVoice: true, senderKey: "s", played: false },
        { key: "v2", isVoice: true, senderKey: "s", played: false },
      ],
    });
    let pauses = 0;
    hub.claim("v1", () => {
      pauses += 1;
    });
    interruptPlayback();
    expect(pauses).toBe(1);
    // The claim stays, as on a person's own pause.
    expect(hub.activeKey()).toBe("v1");
    hub.voiceEnded("v1");
    expect(hub.requestedPlay()).toBe("v2");
    interruptPlayback();
    expect(hub.requestedPlay()).toBeNull();
    hub.dispose();
    hub.claim("v2", () => {
      pauses += 1;
    });
    interruptPlayback();
    // A disposed hub no longer listens.
    expect(pauses).toBe(1);
  });

  it("pauses the audio file that plays", () => {
    const el = {
      paused: false,
      pause(): void {
        this.paused = true;
      },
    };
    claimPlayback(el);
    interruptPlayback();
    expect(el.paused).toBe(true);
    releasePlayback(el);
  });
});
