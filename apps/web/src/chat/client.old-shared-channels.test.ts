// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * Channel sharing was removed (docs/ux/settings.md section 8). An old peer
 * may still post its ADR-0059 shared-channels list; the bytes start with
 * `lakko/`, the core classifies them as a service envelope, and the
 * foreground receive loop drops them: never a bubble. The REAL wasm core
 * parses; the list is built by hand since the core no longer composes it.
 */
import { beforeAll, describe, expect, it, vi } from "vitest";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

import initWasm, * as wasmNs from "../../wasm/lakko_ffi_wasm";
import { ChatClient, type IncomingChatEvent } from "./client";
import type { DsClient } from "../ds/client";
import type { Group as WasmGroup, Identity as WasmIdentity } from "../../wasm/lakko_ffi_wasm";

const IDENTITY_TOKEN = {} as unknown as WasmIdentity;
let wasm: typeof wasmNs;

beforeAll(async () => {
  const path = fileURLToPath(new URL("../../wasm/lakko_ffi_wasm_bg.wasm", import.meta.url));
  await initWasm({ module_or_path: readFileSync(path) });
  wasm = wasmNs;
});

const SENDER_KEY = new Uint8Array(32).fill(0x7e);
const OTHER_KEY = new Uint8Array(32).fill(0x11);

function group(groupId: Uint8Array, senderLeaf = 3): WasmGroup {
  return {
    get groupId(): Uint8Array {
      return groupId;
    },
    members: () => [
      { leafIndex: 0, signaturePublicKey: OTHER_KEY },
      { leafIndex: 3, signaturePublicKey: SENDER_KEY },
    ],
    processIncomingVerifyingRoles: vi.fn((_id: unknown, payload: Uint8Array) => ({
      kind: "Application",
      applicationData: payload,
      senderLeaf,
    })),
  } as unknown as WasmGroup;
}

function dsWith(...payloads: Uint8Array[]): DsClient {
  return {
    fetchGroup: vi.fn(async () => ({
      messages: payloads.map((payload, i) => ({ id: i + 1, payload, createdAt: "2026-09-26T00:00:00Z" })),
      hasMore: false,
    })),
  } as unknown as DsClient;
}

let nextGid = 0;
function freshGid(): Uint8Array {
  nextGid += 1;
  return new Uint8Array([0xd5, nextGid]);
}

async function classify(senderLeaf: number, ...payloads: Uint8Array[]): Promise<IncomingChatEvent[]> {
  const chat = new ChatClient(dsWith(...payloads), { identityProvider: () => IDENTITY_TOKEN });
  return (await chat.pollMessages(null, group(freshGid(), senderLeaf), 0)).events;
}

/** An old peer's list: the retired domain, a version byte and some body. */
const oldList = (): Uint8Array => {
  const domain = new TextEncoder().encode("lakko/shared-channels/v1\0");
  const out = new Uint8Array(domain.length + 12);
  out.set(domain, 0);
  out[domain.length] = 1;
  out.fill(0x41, domain.length + 1);
  return out;
};

describe("an old peer's shared-channels list is dropped in the foreground loop", () => {
  it("the core classifies it as a service envelope", () => {
    const parsed = wasm.parseBodyEnvelope(oldList());
    expect(parsed.kind).toBe("service-envelope");
    expect(parsed.text).toBe("");
  });

  it("never becomes a timeline row; a chat message beside it is untouched", async () => {
    const chat = new TextEncoder().encode(JSON.stringify({ v: 1, text: "hello", attachments: [] }));
    const events = await classify(3, oldList(), chat);
    expect(events.map((e) => e.kind)).toEqual(["application"]);
  });
});
