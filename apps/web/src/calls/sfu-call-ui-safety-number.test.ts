// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * The call safety number follows a mid-call rekey (ADR-0029) in the in-chat
 * SFU adapter {@link createSfuCallUi}.
 *
 * The number is `callSafetyNumber(seed)` of the per-call seed. When the chat
 * group's epoch advances during a call the seed changes; before this test the
 * adapter kept publishing the number derived at start, so the people in the
 * call from the start read an old number (vouching for a key no longer in use)
 * while a later joiner read the new one.
 *
 * Same harness as `sfu-call-ui-join-race.test.ts`: the session is mocked and
 * its consumer callbacks are driven against the real adapter and the real
 * `callActions` store; the numbers come from the real wasm core.
 */
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from "vitest";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

import init, { callSafetyNumber } from "../../wasm/lakko_ffi_wasm";

const hooks = vi.hoisted(() => ({
  state: "idle" as string,
  rekeyed: [] as Uint8Array[],
  captured: null as {
    onStateChange?: (state: string) => void;
  } | null,
}));

vi.mock("./sfu-call-session", () => ({
  SfuCallSession: class {
    constructor(_config: unknown, callbacks: unknown) {
      hooks.captured = callbacks as typeof hooks.captured;
    }
    async connect(): Promise<void> {}
    hangUp(): void {}
    rekey(seed: Uint8Array): void {
      hooks.rekeyed.push(seed);
    }
    getState(): string {
      return hooks.state;
    }
    loadedWasm(): null {
      return null;
    }
    setMicrophoneEnabled(): void {}
    setCameraEnabled(): void {}
    setOwnCallName(): void {}
    async publishVideo(): Promise<void> {}
    async switchAudioInput(): Promise<void> {}
    async switchVideoInput(): Promise<void> {}
  },
}));

import { createSfuCallUi, type SfuCallUiHandle } from "./sfu-call-ui";
import { callActions, callState } from "../state/call-state";

const SEED_A = new Uint8Array(32).fill(0xa1);
const SEED_B = new Uint8Array(32).fill(0xb2);
const SEED_C = new Uint8Array(32).fill(0xc3);

beforeAll(async () => {
  const wasmPath = fileURLToPath(new URL("../../wasm/lakko_ffi_wasm_bg.wasm", import.meta.url));
  await init({ module_or_path: readFileSync(wasmPath) });
});

let handle: SfuCallUiHandle | null = null;

function start(withDeriver = true): SfuCallUiHandle {
  handle = createSfuCallUi(
    {
      sfuBaseUrl: "wss://sfu.test",
      jwt: "jwt",
      seed: SEED_A,
      localLeaf: 0,
      media: { audio: true, video: false },
    },
    {
      safetyNumber: callSafetyNumber(SEED_A),
      ...(withDeriver ? { safetyNumberFor: (seed: Uint8Array) => callSafetyNumber(seed) } : {}),
    },
  );
  return handle;
}

function connect(): void {
  hooks.state = "connected";
  hooks.captured?.onStateChange?.("connected");
}

beforeEach(() => {
  hooks.state = "idle";
  hooks.rekeyed = [];
  hooks.captured = null;
  callActions.reset();
});

afterEach(() => {
  handle?.hangUp();
  handle = null;
});

describe("createSfuCallUi: the safety number follows the call key", () => {
  it("shows the number of the starting seed once connected", () => {
    start();
    connect();
    expect(callState.e2ee()).toEqual({ active: true, shortFingerprint: callSafetyNumber(SEED_A) });
  });

  it("a rekey while connected publishes the number of the new seed at once", () => {
    const h = start();
    connect();
    h.rekey(SEED_B);
    expect(hooks.rekeyed).toEqual([SEED_B]);
    expect(callSafetyNumber(SEED_B)).not.toBe(callSafetyNumber(SEED_A));
    expect(callState.e2ee()).toEqual({ active: true, shortFingerprint: callSafetyNumber(SEED_B) });
    h.rekey(SEED_C);
    expect(callState.e2ee().shortFingerprint).toBe(callSafetyNumber(SEED_C));
  });

  it("a rekey before connected is what the chip shows when the call connects", () => {
    const h = start();
    h.rekey(SEED_B);
    // Not armed yet: nothing published before the call connects.
    expect(callState.e2ee().active).toBe(false);
    connect();
    expect(callState.e2ee().shortFingerprint).toBe(callSafetyNumber(SEED_B));
  });

  it("a rekey to the same seed keeps the number", () => {
    const h = start();
    connect();
    h.rekey(new Uint8Array(SEED_A));
    expect(callState.e2ee().shortFingerprint).toBe(callSafetyNumber(SEED_A));
  });

  it("without a way to derive the new number, the old one is dropped, never kept", () => {
    const h = start(false);
    connect();
    h.rekey(SEED_B);
    expect(callState.e2ee()).toEqual({ active: true, shortFingerprint: null });
  });
});
