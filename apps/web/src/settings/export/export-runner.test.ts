// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * The archive end to end with the REAL core writer: every entry lands in a
 * ZIP whose central directory lists it, media only when ticked, a gone file
 * listed in the JSON and never written, cancel stops the run.
 */
import { beforeAll, describe, expect, it } from "vitest";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

import initWasm, * as wasm from "../../../wasm/lakko_ffi_wasm";
import type { PersistedMessage } from "../../chat/message-log-store";
import { DEFAULT_EXPORT_CHOICES, mergeSegmentMessages } from "./export-model";
import { ExportCancelled, runExport, type ExportSources } from "./export-runner";
import type { ExportSink } from "./export-sink";

beforeAll(async () => {
  const path = fileURLToPath(new URL("../../../wasm/lakko_ffi_wasm_bg.wasm", import.meta.url));
  await initWasm({ module_or_path: readFileSync(path) });
});

function memorySink(): ExportSink & { bytes(): Uint8Array } {
  const parts: Uint8Array[] = [];
  return {
    async write(b) {
      parts.push(b.slice());
    },
    async close() {},
    async abort() {
      parts.length = 0;
    },
    bytes() {
      const n = parts.reduce((s, p) => s + p.length, 0);
      const out = new Uint8Array(n);
      let at = 0;
      for (const p of parts) {
        out.set(p, at);
        at += p.length;
      }
      return out;
    },
  };
}

/** Names in the ZIP's central directory (signature 0x02014b50). */
function zipNames(z: Uint8Array): string[] {
  const dv = new DataView(z.buffer, z.byteOffset, z.byteLength);
  const names: string[] = [];
  for (let i = 0; i + 46 <= z.length; i += 1) {
    if (dv.getUint32(i, true) !== 0x02014b50) continue;
    const len = dv.getUint16(i + 28, true);
    names.push(new TextDecoder().decode(z.subarray(i + 46, i + 46 + len)));
  }
  return names;
}

const att = (name: string, blob: string) => ({
  blobIdB64: blob,
  keyB64: "k",
  nonceB64: "n",
  mime: "image/png",
  sizeStr: "4",
  name,
});

const messages: PersistedMessage[] = [
  { messageId: "1", direction: "incoming", text: "hi", attachments: [att("a.png", "A")], createdAt: "2026-12-01T10:00:00Z", authorKeyB64: "K" },
  { messageId: "2", direction: "outgoing", text: "", attachments: [att("b.png", "GONE")], createdAt: "2026-12-01T10:01:00Z" },
  { messageId: "3", direction: "incoming", text: "", attachments: [], createdAt: "2026-12-01T10:02:00Z", deleted: true },
];

const sources: ExportSources = {
  appVersion: "1.0.0",
  accountDetails: async () => ({ created_at: "2026-01-01" }),
  profile: { displayName: "Me", username: "me", photo: async () => new Uint8Array([1, 2, 3]) },
  contacts: [{ name: "Anna", username: "anna", account_key: "S0VZ" }],
  settings: {
    folders: [{ name: "Work", conversations: ["aa"], pinned: [] }],
    pinned: ["aa"],
    muted: [],
    archived: [],
    blocked: [],
    who_can_find_me: { mode: "some", contacts_of_contacts: true },
  },
  conversations: [{ id: "aa", kind: "group", title: "Book / club", messages, calls: [] }],
  nameOf: () => "Anna",
  ownName: "Me",
  membershipLine: () => null,
  download: async (a) => (a.blobIdB64 === "GONE" ? "gone" : new Uint8Array([9, 9, 9, 9])),
};

describe("the export archive", () => {
  it("holds every ticked part, no media folder when files are off", async () => {
    const sink = memorySink();
    await runExport({
      core: wasm,
      sources,
      choices: DEFAULT_EXPORT_CHOICES,
      sink,
      signal: new AbortController().signal,
      now: new Date("2026-12-02T00:00:00Z"),
      onProgress: () => undefined,
    });
    const names = zipNames(sink.bytes());
    expect(names).toContain("README.txt");
    expect(names).toContain("account.json");
    expect(names).toContain("profile.json");
    expect(names).toContain("profile/photo.jpg");
    expect(names).toContain("contacts.json");
    expect(names).toContain("settings.json");
    expect(names).toContain("chats/index.json");
    expect(names.filter((n) => n.startsWith("chats/1-")).length).toBe(2);
    expect(names.some((n) => n.startsWith("media/"))).toBe(false);
    const text = new TextDecoder().decode(sink.bytes());
    // The shapes all three clients write.
    expect(text).toContain('"contacts": [');
    expect(text).toContain('"chats": [');
    expect(text).toContain('"json": "chats/1-Book _ club.json"');
    expect(text).toContain('"contacts_of_contacts": true');
    expect(text).toContain('"n": 1');
  });

  it("writes the files that are still held, lists a gone one in the JSON", async () => {
    const sink = memorySink();
    await runExport({
      core: wasm,
      sources,
      choices: { ...DEFAULT_EXPORT_CHOICES, media: true },
      sink,
      signal: new AbortController().signal,
      now: new Date("2026-12-02T00:00:00Z"),
      onProgress: () => undefined,
    });
    const z = sink.bytes();
    const names = zipNames(z);
    expect(names).toEqual(expect.arrayContaining(["media/1/1-1-a.png"]));
    expect(names.filter((n) => n.startsWith("media/"))).toHaveLength(1);
    const text = new TextDecoder().decode(z);
    expect(text).toContain('"gone": true');
    // The deleted message is not in the file.
    expect(text).not.toContain('"id": "3"');
  });

  it("writes a conversation kept in several segments as one entry", async () => {
    const sink = memorySink();
    const segmented = {
      ...sources,
      conversations: [
        {
          id: "bb",
          kind: "one_to_one" as const,
          title: "Anna",
          messages: mergeSegmentMessages([
            { messages: [{ ...messages[0]!, messageId: "5", text: "later", createdAt: "2026-12-01T12:00:00Z" }] },
            { messages: [{ ...messages[0]!, messageId: "5", text: "earlier", createdAt: "2026-12-01T09:00:00Z" }] },
          ]),
          calls: [],
        },
      ],
    };
    await runExport({
      core: wasm,
      sources: segmented,
      choices: DEFAULT_EXPORT_CHOICES,
      sink,
      signal: new AbortController().signal,
      now: new Date("2026-12-02T00:00:00Z"),
      onProgress: () => undefined,
    });
    const names = zipNames(sink.bytes());
    expect(names.filter((n) => n.startsWith("chats/") && n !== "chats/index.json")).toEqual([
      "chats/1-Anna.json",
      "chats/1-Anna.html",
    ]);
    const text = new TextDecoder().decode(sink.bytes());
    expect(text.indexOf('"text": "earlier"')).toBeLessThan(text.indexOf('"text": "later"'));
    expect(text).toContain('"id": "bb"');
  });

  it("names an older segment's file by its history id", async () => {
    const sink = memorySink();
    await runExport({
      core: wasm,
      sources: {
        ...sources,
        conversations: [
          {
            id: "bb",
            kind: "group",
            title: "G",
            messages: mergeSegmentMessages([{ messages: [{ ...messages[0]!, messageId: "5" }] }, { messages: [] }]),
            calls: [],
          },
        ],
      },
      choices: { ...DEFAULT_EXPORT_CHOICES, media: true },
      sink,
      signal: new AbortController().signal,
      now: new Date("2026-12-02T00:00:00Z"),
      onProgress: () => undefined,
    });
    expect(zipNames(sink.bytes())).toContain(`media/1/${5 - 2 ** 40}-1-a.png`);
  });

  it("stops when cancelled", async () => {
    const c = new AbortController();
    c.abort();
    await expect(
      runExport({
        core: wasm,
        sources,
        choices: DEFAULT_EXPORT_CHOICES,
        sink: memorySink(),
        signal: c.signal,
        now: new Date(),
        onProgress: () => undefined,
      }),
    ).rejects.toBeInstanceOf(ExportCancelled);
  });
});
