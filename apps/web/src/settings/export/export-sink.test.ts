// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * The streamed download of a browser with no save picker: the page side
 * (`openWorkerSink`) against the REAL worker code, cut out of
 * `public/sw.js` (it may run as a classic script, so it cannot be imported;
 * `navigation-cache.test.ts` does the same).
 */
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

import { describe, expect, it } from "vitest";

import { ExportSinkError, openWorkerSink, workerStreamsExports, type WorkerLike } from "./export-sink";

const SW = readFileSync(join(dirname(fileURLToPath(import.meta.url)), "../../../public/sw.js"), "utf8");

function slice(name: string): string {
  const start = SW.indexOf(`function ${name}(`);
  if (start < 0) throw new Error(`${name} not found in sw.js`);
  const end = SW.indexOf("\n}\n", start);
  return SW.slice(start, end + 2);
}

const ORIGIN = "https://lakko.test";

interface WorkerSide {
  readonly worker: WorkerLike;
  respond(url: string): Response | null;
}

/** The worker's message arms and fetch answer, over the real functions. */
function fakeWorker(): WorkerSide {
  const prefix = SW.match(/const EXPORT_DOWNLOAD_PREFIX = "([^"]+)";/)?.[1] ?? "";
  const make = new Function(
    "self",
    "EXPORT_DOWNLOAD_PREFIX",
    `${slice("exportDownloadName")}\n${slice("openExportStream")}\n${slice("exportDownloadResponse")}\nreturn { openExportStream, exportDownloadResponse };`,
  ) as (self: unknown, prefix: string) => {
    openExportStream: (m: Map<string, unknown>, id: string, name: string, port: MessagePort) => void;
    exportDownloadResponse: (m: Map<string, unknown>, req: Request) => Response | null;
  };
  const fns = make({ location: { origin: ORIGIN } }, prefix);
  const entries = new Map<string, unknown>();
  const worker: WorkerLike = {
    postMessage(message, transfer) {
      const m = message as { type: string; id?: string; name?: string };
      const port = transfer[0] as MessagePort;
      if (m.type === "EXPORT_STREAM_PING") port.postMessage({ type: "pong" });
      if (m.type === "EXPORT_STREAM_OPEN") fns.openExportStream(entries, m.id ?? "", m.name ?? "", port);
    },
  };
  return { worker, respond: (url) => fns.exportDownloadResponse(entries, new Request(`${ORIGIN}${url}`)) };
}

async function readAll(res: Response): Promise<Uint8Array> {
  return new Uint8Array(await res.arrayBuffer());
}

describe("the streamed export download", () => {
  it("answers the ping of a worker that streams exports", async () => {
    expect(await workerStreamsExports(fakeWorker().worker)).toBe(true);
    const silent: WorkerLike = { postMessage: () => undefined };
    expect(await workerStreamsExports(silent, 50)).toBe(false);
  });

  it("delivers every byte in order as an attachment, then ends", async () => {
    const side = fakeWorker();
    let response: Response | null = null;
    const sink = await openWorkerSink(side.worker, "lakko-export-anna-2026-12-02.zip", (url) => {
      response = side.respond(url);
      return () => undefined;
    });
    expect(response).not.toBeNull();
    const res = response as unknown as Response;
    expect(res.headers.get("content-disposition")).toBe('attachment; filename="lakko-export-anna-2026-12-02.zip"');
    const body = readAll(res);
    const big = new Uint8Array(3 * 1024 * 1024).map((_, i) => i % 251);
    await sink.write(new Uint8Array([1, 2, 3]));
    await sink.write(big);
    await sink.write(new Uint8Array([4]));
    await sink.close();
    const got = await body;
    expect(got.length).toBe(3 + big.length + 1);
    expect(Array.from(got.subarray(0, 3))).toEqual([1, 2, 3]);
    expect(got[3 + 1000]).toBe(1000 % 251);
    expect(got[got.length - 1]).toBe(4);
    // The one-off URL answers once.
    expect(side.respond(`/__export-download/${"0".repeat(32)}`)?.status).toBe(404);
  });

  it("fails the download on abort", async () => {
    const side = fakeWorker();
    let response: Response | null = null;
    const sink = await openWorkerSink(side.worker, "x.zip", (url) => {
      response = side.respond(url);
      return () => undefined;
    });
    const body = readAll(response as unknown as Response);
    await sink.write(new Uint8Array([1]));
    await sink.abort();
    await expect(body).rejects.toBeTruthy();
  });

  it("stops writing when the person cancels the download in the browser", async () => {
    const side = fakeWorker();
    let response: Response | null = null;
    const sink = await openWorkerSink(side.worker, "x.zip", (url) => {
      response = side.respond(url);
      return () => undefined;
    });
    await (response as unknown as Response).body?.cancel();
    await new Promise((r) => setTimeout(r, 10));
    await expect(sink.write(new Uint8Array(2 * 1024 * 1024))).rejects.toBeInstanceOf(ExportSinkError);
  });

  it("gives up when the download never starts", async () => {
    const side = fakeWorker();
    await expect(openWorkerSink(side.worker, "x.zip", () => () => undefined, 50)).rejects.toBeInstanceOf(
      ExportSinkError,
    );
  });
});
