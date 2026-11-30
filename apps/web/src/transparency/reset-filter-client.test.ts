// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/** ADR-0078 section 7 - `TransparencyClient.fetchResetFilters`: the two
 *  routes, the body and the not-yet answer. */
import { afterEach, describe, expect, it, vi } from "vitest";

import { TransparencyClient, TransparencyHttpError } from "./client";

function stubFetch(answer: () => Response): ReturnType<typeof vi.fn> {
  const f = vi.fn(async (_url: string, _init?: RequestInit) => answer());
  vi.stubGlobal("fetch", f);
  return f;
}

afterEach(() => {
  vi.unstubAllGlobals();
});

describe("TransparencyClient.fetchResetFilters", () => {
  const body = (): Response =>
    new Response(JSON.stringify({ batch_b64: btoa("batch"), from_period: 1, to_period: 2, head_period: 2 }), { status: 200 });

  it("asks /latest with no head and /since/{period} with one, and decodes the batch", async () => {
    const f = stubFetch(body);
    const client = new TransparencyClient("https://log.example");
    expect((await client.fetchResetFilters(null))?.batch).toEqual(new TextEncoder().encode("batch"));
    await client.fetchResetFilters(29_000_123n);
    expect(f.mock.calls.map((c) => c[0])).toEqual([
      "https://log.example/transparency/reset-filters/latest",
      "https://log.example/transparency/reset-filters/since/29000123",
    ]);
  });

  it("a 503 (no period closed yet) is null; another failure throws", async () => {
    stubFetch(() => new Response("no reset-filter period closed yet", { status: 503 }));
    expect(await new TransparencyClient("https://log.example").fetchResetFilters(null)).toBeNull();
    stubFetch(() => new Response("x", { status: 500 }));
    await expect(new TransparencyClient("https://log.example").fetchResetFilters(null)).rejects.toBeInstanceOf(
      TransparencyHttpError,
    );
  });
});
