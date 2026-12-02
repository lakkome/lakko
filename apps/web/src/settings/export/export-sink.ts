// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * Where the export archive goes (`docs/ux/settings.md` section 9.2): the one
 * place a system save dialog is used.
 *
 * - The desktop app: the host's save-stream routes (`__host/save-stream/`):
 *   the system save dialog, then the file written piece by piece.
 * - A browser with the File System Access API: its save picker and a
 *   writable stream to the chosen file.
 * - Any other browser with a service worker in control (`public/sw.js`): the
 *   archive is streamed to the worker over a `MessagePort`, and a hidden frame
 *   opens `/__export-download/<id>`, which the worker answers with a streamed
 *   `attachment` response. The browser's download starts when Export is
 *   pressed (that is its save step) and the archive is never held whole.
 * - No service worker either: the pieces are held as a `Blob` and handed to
 *   the download at the end; only for an export without photos, videos and
 *   files ({@link ExportTooLargeForBrowser} otherwise).
 *
 * `abort` deletes the partial file where the platform allows: the desktop
 * host deletes it, the File System Access handle is removed where the
 * browser supports `remove()`, a streamed download is failed (the browser
 * drops its partial file), and a held download is simply dropped.
 */

import { isDesktop } from "../../platform";

export interface ExportSink {
  write(bytes: Uint8Array): Promise<void>;
  /** Finish the file; resolves once it is on disk (or handed to the
   *  browser's download). */
  close(): Promise<void>;
  /** Stop and delete what was written where possible. Never throws. */
  abort(): Promise<void>;
}

/** Writes are batched to this size before reaching the host (chosen). */
const HOST_BATCH_BYTES = 1024 * 1024;

const HOST_PREFIX = "/__host/save-stream/";

/** Thrown when the host or the browser refuses a write. */
export class ExportSinkError extends Error {
  override name = "ExportSinkError";
}

/** This browser can only hold the archive in memory, and the export carries
 *  photos, videos and files, which can be gigabytes. */
export class ExportTooLargeForBrowser extends Error {
  override name = "ExportTooLargeForBrowser";
}

/** `parts` joined into one array of `bytes` bytes. */
function concat(parts: readonly Uint8Array[], bytes: number): Uint8Array<ArrayBuffer> {
  const out = new Uint8Array(bytes);
  let at = 0;
  for (const p of parts) {
    out.set(p, at);
    at += p.length;
  }
  return out;
}

/** The worker side, structurally (`ServiceWorker` in a browser). */
export interface WorkerLike {
  postMessage(message: unknown, transfer: Transferable[]): void;
}

/** How long the worker has to answer a ping or to start the download. */
const WORKER_ANSWER_MS = 1500;
const DOWNLOAD_START_MS = 15_000;

/** Whether the controlling worker streams exports (an older one does not
 *  answer the ping). */
export async function workerStreamsExports(worker: WorkerLike, timeoutMs = WORKER_ANSWER_MS): Promise<boolean> {
  const chan = new MessageChannel();
  const answered = new Promise<boolean>((resolve) => {
    const timer = setTimeout(() => resolve(false), timeoutMs);
    chan.port1.onmessage = (e: MessageEvent) => {
      clearTimeout(timer);
      resolve((e.data as { type?: unknown } | null)?.type === "pong");
    };
  });
  worker.postMessage({ type: "EXPORT_STREAM_PING" }, [chan.port2]);
  const ok = await answered;
  chan.port1.close();
  return ok;
}

/**
 * Stream to the worker. `startDownload` points a hidden frame at the
 * one-off URL (injected for tests). Resolves once the worker has answered the
 * frame's request, i.e. the browser's download has begun.
 */
export async function openWorkerSink(
  worker: WorkerLike,
  name: string,
  startDownload: (url: string) => () => void,
  startTimeoutMs = DOWNLOAD_START_MS,
): Promise<ExportSink> {
  const idBytes = crypto.getRandomValues(new Uint8Array(16));
  const id = Array.from(idBytes, (b) => b.toString(16).padStart(2, "0")).join("");
  const chan = new MessageChannel();
  const port = chan.port1;
  let credits = 0;
  let wake: (() => void) | null = null;
  let cancelled = false;
  let onStarted: (() => void) | null = null;
  port.onmessage = (e: MessageEvent) => {
    const type = (e.data as { type?: unknown } | null)?.type;
    if (type === "pull") credits += 1;
    else if (type === "started") onStarted?.();
    else if (type === "cancelled") cancelled = true;
    const w = wake;
    wake = null;
    w?.();
  };
  const started = new Promise<void>((resolve, reject) => {
    const timer = setTimeout(() => reject(new ExportSinkError("download did not start")), startTimeoutMs);
    onStarted = () => {
      clearTimeout(timer);
      resolve();
    };
  });
  worker.postMessage({ type: "EXPORT_STREAM_OPEN", id, name }, [chan.port2]);
  const removeFrame = startDownload(`/__export-download/${id}`);
  try {
    await started;
  } catch (err) {
    port.postMessage({ type: "abort" });
    port.close();
    removeFrame();
    throw err;
  }

  let pending: Uint8Array[] = [];
  let pendingBytes = 0;
  const send = async (bytes: Uint8Array): Promise<void> => {
    while (credits === 0) {
      if (cancelled) throw new ExportSinkError("download cancelled");
      await new Promise<void>((resolve) => {
        wake = resolve;
      });
    }
    if (cancelled) throw new ExportSinkError("download cancelled");
    credits -= 1;
    port.postMessage({ type: "chunk", bytes }, [bytes.buffer]);
  };
  const flush = async (): Promise<void> => {
    if (pendingBytes === 0) return;
    const body = concat(pending, pendingBytes);
    pending = [];
    pendingBytes = 0;
    await send(body);
  };
  return {
    async write(bytes) {
      if (bytes.length === 0) return;
      if (cancelled) throw new ExportSinkError("download cancelled");
      pending.push(bytes.slice());
      pendingBytes += bytes.length;
      if (pendingBytes >= HOST_BATCH_BYTES) await flush();
    },
    async close() {
      await flush();
      port.postMessage({ type: "close" });
      port.close();
      // The frame stays a while: removing it at once can stop the download.
      setTimeout(removeFrame, 60_000);
    },
    async abort() {
      pending = [];
      pendingBytes = 0;
      port.postMessage({ type: "abort" });
      port.close();
      removeFrame();
    },
  };
}

/** A hidden frame opening `url`; returns its removal. */
function hiddenFrameDownload(url: string): () => void {
  const frame = document.createElement("iframe");
  frame.style.display = "none";
  frame.setAttribute("aria-hidden", "true");
  frame.src = url;
  document.body.appendChild(frame);
  return () => frame.remove();
}

async function openHostSink(name: string): Promise<ExportSink | null> {
  const res = await fetch(`${HOST_PREFIX}open?name=${encodeURIComponent(name)}`, { method: "POST" });
  if (res.status === 204) return null;
  if (!res.ok) throw new ExportSinkError(`open ${res.status}`);
  const token = (await res.text()).trim();
  if (!/^[0-9a-f]{32}$/.test(token)) throw new ExportSinkError("token");
  let pending: Uint8Array[] = [];
  let pendingBytes = 0;
  const flush = async (): Promise<void> => {
    if (pendingBytes === 0) return;
    const body = concat(pending, pendingBytes);
    pending = [];
    pendingBytes = 0;
    const r = await fetch(`${HOST_PREFIX}${token}/append`, { method: "POST", body });
    if (!r.ok) throw new ExportSinkError(`append ${r.status}`);
  };
  return {
    async write(bytes) {
      if (bytes.length === 0) return;
      pending.push(bytes.slice());
      pendingBytes += bytes.length;
      if (pendingBytes >= HOST_BATCH_BYTES) await flush();
    },
    async close() {
      await flush();
      const r = await fetch(`${HOST_PREFIX}${token}/finish`, { method: "POST" });
      if (!r.ok) throw new ExportSinkError(`finish ${r.status}`);
    },
    async abort() {
      pending = [];
      pendingBytes = 0;
      try {
        await fetch(`${HOST_PREFIX}${token}/abort`, { method: "POST" });
      } catch {
        /* the host is gone with the file's handle */
      }
    },
  };
}

interface WritableLike {
  write(data: Uint8Array): Promise<void>;
  close(): Promise<void>;
  abort(): Promise<void>;
}

interface FileHandleLike {
  createWritable(): Promise<WritableLike>;
  remove?(): Promise<void>;
}

type SavePicker = (options: {
  suggestedName: string;
  types: { description: string; accept: Record<string, string[]> }[];
}) => Promise<FileHandleLike>;

/** The File System Access save picker, where the browser has one. */
function savePicker(): SavePicker | null {
  const w = globalThis as unknown as { showSaveFilePicker?: SavePicker };
  return typeof w.showSaveFilePicker === "function" ? w.showSaveFilePicker.bind(globalThis) : null;
}

async function openPickerSink(picker: SavePicker, name: string): Promise<ExportSink | null> {
  let handle: FileHandleLike;
  try {
    handle = await picker({ suggestedName: name, types: [{ description: "ZIP", accept: { "application/zip": [".zip"] } }] });
  } catch (err) {
    if (err instanceof DOMException && err.name === "AbortError") return null;
    throw err;
  }
  const writable = await handle.createWritable();
  return {
    write: (bytes) => writable.write(bytes.slice()),
    close: () => writable.close(),
    async abort() {
      try {
        await writable.abort();
      } catch {
        /* already closed */
      }
      try {
        await handle.remove?.();
      } catch {
        /* not supported or refused: the empty file stays */
      }
    },
  };
}

function downloadSink(name: string): ExportSink {
  let parts: BlobPart[] = [];
  return {
    async write(bytes) {
      parts.push(bytes.slice());
    },
    async close() {
      const blob = new Blob(parts, { type: "application/zip" });
      parts = [];
      const url = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = url;
      a.download = name;
      a.style.display = "none";
      document.body.appendChild(a);
      a.click();
      document.body.removeChild(a);
      setTimeout(() => URL.revokeObjectURL(url), 60_000);
    },
    async abort() {
      parts = [];
    },
  };
}

/**
 * Open the archive's destination, asking where to save it. `null` when the
 * person cancelled the dialog. Must be called straight from the press (the
 * browser's picker needs the user gesture). `withMedia`: photos, videos and
 * files are in the export; a browser that can only hold the archive in memory
 * then refuses with {@link ExportTooLargeForBrowser}.
 */
export async function openExportSink(name: string, withMedia: boolean): Promise<ExportSink | null> {
  if (isDesktop()) return openHostSink(name);
  const picker = savePicker();
  if (picker !== null) return openPickerSink(picker, name);
  const worker = typeof navigator === "undefined" ? null : (navigator.serviceWorker?.controller ?? null);
  if (worker !== null && (await workerStreamsExports(worker))) {
    return openWorkerSink(worker, name, hiddenFrameDownload);
  }
  if (withMedia) throw new ExportTooLargeForBrowser();
  return downloadSink(name);
}
