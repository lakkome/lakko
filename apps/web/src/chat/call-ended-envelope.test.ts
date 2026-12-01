// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * `docs/ux/call-links.md` section 3.1 — the `call ended` message through the
 * REAL wasm core: it parses to its own kind with the link id, never to an
 * empty chat bubble.
 */
import { beforeAll, describe, expect, it } from "vitest";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

import init, { composeCallEndedEnvelope, isCallLinkId } from "../../wasm/lakko_ffi_wasm";
import { parseBodyEnvelope } from "./attachments";

beforeAll(async () => {
  const wasmPath = fileURLToPath(new URL("../../wasm/lakko_ffi_wasm_bg.wasm", import.meta.url));
  await init({ module_or_path: readFileSync(wasmPath) });
});

describe("the call ended message", () => {
  it("parses to call-ended with the link id", async () => {
    const body = await parseBodyEnvelope(composeCallEndedEnvelope("AbCd_12-"));
    expect(body).toEqual({ kind: "call-ended", linkId: "AbCd_12-" });
  });

  it("the composer refuses anything but an 8-character link id", () => {
    expect(isCallLinkId("AbCd_12-")).toBe(true);
    expect(isCallLinkId("AbCd_12")).toBe(false);
    expect(() => composeCallEndedEnvelope("AbCd_12-#secret")).toThrow();
  });
});
