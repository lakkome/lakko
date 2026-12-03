// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * The worklet graph of noise suppression (ADR-0088) owns one `AudioContext`.
 * An open context holds the tab's audio output, so a browser shows the tab as
 * playing sound: a build that cannot finish must give its context back, even
 * when what it waits for never answers.
 */
import { afterEach, describe, expect, it, vi } from "vitest";

vi.mock("./noise-assets", () => ({
  noiseWorkletUrl: "noise-worklet.js",
  noiseWasmUrl: "lakko_noise.wasm",
}));

import { LOAD_TIMEOUT_MS, createWorkletDenoiser } from "./noise-suppression";

class FakeContext {
  static made: FakeContext[] = [];
  static addModule: () => Promise<void> = () => Promise.resolve();
  readonly sampleRate = 48_000;
  state = "running";
  closes = 0;
  onstatechange: (() => void) | null = null;
  readonly audioWorklet = { addModule: (): Promise<void> => FakeContext.addModule() };
  constructor() {
    FakeContext.made.push(this);
  }
  close(): Promise<void> {
    this.closes += 1;
    this.state = "closed";
    return Promise.resolve();
  }
}

afterEach(() => {
  vi.unstubAllGlobals();
  vi.useRealTimers();
  FakeContext.made = [];
  FakeContext.addModule = () => Promise.resolve();
});

function stubBrowser(): void {
  vi.stubGlobal("AudioContext", FakeContext);
  vi.stubGlobal("AudioWorkletNode", class {});
  vi.stubGlobal(
    "fetch",
    vi.fn(() => Promise.resolve({ ok: true, status: 200, arrayBuffer: () => Promise.resolve(new ArrayBuffer(8)) })),
  );
}

const raw = {} as MediaStreamTrack;

describe("createWorkletDenoiser", () => {
  it("closes its context when the worklet module never loads", async () => {
    vi.useFakeTimers();
    stubBrowser();
    FakeContext.addModule = () => new Promise<void>(() => undefined);
    const build = createWorkletDenoiser(raw, () => undefined);
    const settled = build.then(
      () => "built",
      (err: unknown) => (err instanceof Error ? err.message : String(err)),
    );
    await vi.advanceTimersByTimeAsync(LOAD_TIMEOUT_MS + 1);
    expect(await settled).toBe("worklet module timed out");
    expect(FakeContext.made.length).toBe(1);
    expect(FakeContext.made[0]!.closes).toBe(1);
  });

  it("closes its context when a step of the build fails", async () => {
    stubBrowser();
    FakeContext.addModule = () => Promise.reject(new Error("module refused"));
    await expect(createWorkletDenoiser(raw, () => undefined)).rejects.toThrow("module refused");
    expect(FakeContext.made[0]!.closes).toBe(1);
  });
});
