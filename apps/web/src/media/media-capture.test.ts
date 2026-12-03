// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * The level meter of a take owns one `AudioContext`. An open context holds the
 * tab's audio output, so a browser shows the tab as playing sound; whatever
 * happens, the meter's context is closed once the take is gone, including
 * when the meter itself could not be built.
 */
import { afterEach, describe, expect, it, vi } from "vitest";

import { MediaTake } from "./media-capture";

class FakeAnalyser {
  fftSize = 0;
  getFloatTimeDomainData(a: Float32Array): void {
    a.fill(0);
  }
}

class FakeAudioContext {
  static made: FakeAudioContext[] = [];
  static failSource = false;
  state = "running";
  closes = 0;
  constructor() {
    FakeAudioContext.made.push(this);
  }
  createMediaStreamSource(): { connect(): void } {
    if (FakeAudioContext.failSource) throw new Error("no source");
    return { connect: (): void => undefined };
  }
  createAnalyser(): FakeAnalyser {
    return new FakeAnalyser();
  }
  close(): Promise<void> {
    this.closes += 1;
    this.state = "closed";
    return Promise.resolve();
  }
}

class FakeMediaStream {
  constructor(readonly tracks: unknown[] = []) {}
}

function fakeStream(): MediaStream {
  const track = { kind: "audio", stop: vi.fn(), addEventListener: vi.fn() };
  return {
    getAudioTracks: () => [track],
    getVideoTracks: () => [],
    getTracks: () => [track],
  } as unknown as MediaStream;
}

/** The meter without the recorder: what `start` runs for the level. */
function startMeter(take: MediaTake): void {
  (take as unknown as { startLevelSampling(): void }).startLevelSampling();
}

afterEach(() => {
  vi.unstubAllGlobals();
  vi.useRealTimers();
  FakeAudioContext.made = [];
  FakeAudioContext.failSource = false;
});

describe("MediaTake level meter", () => {
  it("closes the meter's context when the take is thrown away", () => {
    vi.useFakeTimers();
    vi.stubGlobal("AudioContext", FakeAudioContext);
    vi.stubGlobal("MediaStream", FakeMediaStream);
    const take = new MediaTake("voice", fakeStream());
    startMeter(take);
    expect(FakeAudioContext.made.length).toBe(1);
    expect(FakeAudioContext.made[0]!.closes).toBe(0);
    take.discard();
    expect(FakeAudioContext.made[0]!.closes).toBe(1);
  });

  it("closes a context it made when the meter cannot be built", () => {
    vi.useFakeTimers();
    vi.stubGlobal("AudioContext", FakeAudioContext);
    vi.stubGlobal("MediaStream", FakeMediaStream);
    FakeAudioContext.failSource = true;
    const take = new MediaTake("voice", fakeStream());
    startMeter(take);
    expect(FakeAudioContext.made.length).toBe(1);
    expect(FakeAudioContext.made[0]!.closes).toBe(1);
    // Nothing measured, and the take still tears down without a second close.
    expect(take.measuredLevel()).toBeNull();
    take.discard();
    expect(FakeAudioContext.made[0]!.closes).toBe(1);
  });
});
