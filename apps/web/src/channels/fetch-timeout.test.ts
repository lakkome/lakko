// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import { describe, expect, it } from "vitest";

import { fetchWithTimeout, withTimeout } from "./fetch-timeout";

/** A send that never answers until its signal aborts. */
const hangingSend = (_url: string, init?: RequestInit): Promise<Response> =>
  new Promise<Response>((_resolve, reject) => {
    init?.signal?.addEventListener("abort", () => reject(init.signal?.reason ?? new Error("aborted")));
  });

describe("channels fetch timeout (2026-11-29)", () => {
  it("a request that never answers is given up and fails as the network does", async () => {
    await expect(fetchWithTimeout(hangingSend, "/api/channels/v1/x", undefined, 20)).rejects.toBeInstanceOf(TypeError);
  });

  it("an answer before the bound comes through unchanged", async () => {
    const resp = await fetchWithTimeout(async () => new Response("ok", { status: 200 }), "/u", { method: "GET" }, 1000);
    expect(resp.status).toBe(200);
  });

  it("the caller's own abort comes through as it was, not as a timeout", async () => {
    const own = new AbortController();
    const p = fetchWithTimeout(hangingSend, "/u", { signal: own.signal }, 10_000);
    const reason = new Error("caller aborted");
    own.abort(reason);
    await expect(p).rejects.toBe(reason);
  });

  it("adds a signal without dropping the rest of the request", () => {
    const { init } = withTimeout({ method: "PUT", headers: { a: "b" } }, 1000);
    expect(init?.method).toBe("PUT");
    expect(init?.headers).toEqual({ a: "b" });
    expect(init?.signal).toBeInstanceOf(AbortSignal);
  });
});
