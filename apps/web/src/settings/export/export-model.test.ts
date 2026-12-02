// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import { describe, expect, it } from "vitest";

import type { PersistedMessage } from "../../chat/message-log-store";
import {
  anyChosen,
  DEFAULT_EXPORT_CHOICES,
  exportFileName,
  exportMessageOf,
  flagLists,
  inSentOrder,
  mediaFileName,
  mergeSegmentMessages,
  type MessageContext,
} from "./export-model";

const att = { blobIdB64: "b", keyB64: "k", nonceB64: "n", mime: "image/jpeg", sizeStr: "1200", name: "cat.jpg" };

const msg = (over: Partial<PersistedMessage>): PersistedMessage => ({
  messageId: "7",
  direction: "incoming",
  text: "hello",
  attachments: [],
  createdAt: "2026-12-01T10:00:00Z",
  authorKeyB64: "KEY",
  ...over,
});

const ctx: MessageContext = {
  nameOf: (k) => (k === "KEY" ? "Anna" : "Someone"),
  ownName: "Me",
  attachment: () => null,
  membershipLine: () => null,
};

describe("export choices", () => {
  it("leaves photos, videos and files off by default", () => {
    expect(DEFAULT_EXPORT_CHOICES).toEqual({ profile: true, contacts: true, chats: true, media: false, settings: true });
    expect(anyChosen(DEFAULT_EXPORT_CHOICES)).toBe(true);
    expect(anyChosen({ profile: false, contacts: false, chats: false, media: false, settings: false })).toBe(false);
  });

  it("names the file lakko-export-<username>-<yyyy-mm-dd>.zip in ASCII", () => {
    const d = new Date("2026-12-02T23:30:00Z");
    expect(exportFileName("anna_k", d)).toBe("lakko-export-anna_k-2026-12-02.zip");
    expect(exportFileName("", d)).toBe("lakko-export-2026-12-02.zip");
    expect(exportFileName("Anné", d)).toBe("lakko-export-ann-2026-12-02.zip");
  });
});

describe("a message in the conversation JSON", () => {
  it("carries the field names the HTML renderer and the other clients use", () => {
    const out = exportMessageOf(
      msg({
        edited: true,
        reply: { target: "3" },
        forward: { author: "Bob" },
        reactions: [
          { reactorKeyB64: "a", emoji: "x" },
          { reactorKeyB64: "b", emoji: "x" },
        ],
      }),
      ctx,
    );
    expect(out).toEqual({
      id: "7",
      sent_at: "2026-12-01T10:00:00.000Z",
      author: "Anna",
      author_is_me: false,
      text: "hello",
      reply_to: "3",
      forwarded_from: "Bob",
      edited: true,
      reactions: { x: 2 },
      attachments: [],
    });
  });

  it("names this device's own messages with its own name", () => {
    expect(exportMessageOf(msg({ direction: "outgoing" }), ctx)).toMatchObject({ author: "Me", author_is_me: true });
  });

  it("leaves a deleted message out", () => {
    expect(exportMessageOf(msg({ deleted: true, text: "" }), ctx)).toBeNull();
  });

  it("lists an attachment the server deleted as gone, a written one by its file", () => {
    const out = exportMessageOf(msg({ attachments: [att, { ...att, name: "b.jpg" }] }), {
      ...ctx,
      attachment: (_m, i) => (i === 0 ? { file: "7-1-cat.jpg" } : { gone: true }),
    });
    expect(out?.attachments).toEqual([
      { file: "7-1-cat.jpg", mime: "image/jpeg", size: 1200 },
      { mime: "image/jpeg", size: 1200, gone: true },
    ]);
  });

  it("lists an attachment with no file when files are not exported", () => {
    expect(exportMessageOf(msg({ attachments: [att] }), ctx)?.attachments).toEqual([{ mime: "image/jpeg", size: 1200 }]);
  });

  it("writes a membership row as a service row with its line, and drops an empty system row", () => {
    const join = msg({ direction: "system", text: "", membership: { joinedKeysB64: ["KEY"], leftKeysB64: [] } });
    expect(exportMessageOf(join, { ...ctx, membershipLine: () => "Anna joined" })).toMatchObject({
      kind: "membership",
      line: "Anna joined",
      author: "",
    });
    expect(exportMessageOf(msg({ direction: "system", text: "" }), ctx)).toBeNull();
  });
});

describe("media file names", () => {
  it("prefixes the position and falls back to an extension from the type", () => {
    const safe = (s: string): string => s.replace(/[/\\]/g, "_");
    expect(mediaFileName(0, "a/b.jpg", "image/jpeg", safe)).toBe("1-a_b.jpg");
    expect(mediaFileName(2, null, "video/mp4", safe)).toBe("3-file.mp4");
    expect(mediaFileName(1, "  ", null, safe)).toBe("2-file");
  });
});

describe("settings.json flags", () => {
  it("lists pinned, muted and archived conversations by id", () => {
    const f = { pinned: false, muted: false, archived: false };
    expect(flagLists({ bb: { ...f, pinned: true, muted: true }, aa: { ...f, archived: true }, cc: f })).toEqual({
      pinned: ["bb"],
      muted: ["bb"],
      archived: ["aa"],
    });
  });
});

describe("a conversation kept in several segments", () => {
  it("is one list in time order, older segments under history ids, the older first on a tie", () => {
    const old = [
      msg({ messageId: "1", text: "a", createdAt: "2026-12-01T10:00:00Z" }),
      msg({ messageId: "2", text: "tie-old", createdAt: "2026-12-01T12:00:00Z", reply: { target: "1" } }),
    ];
    const head = [
      msg({ messageId: "1", text: "b", createdAt: "2026-12-01T11:00:00Z" }),
      msg({ messageId: "2", text: "tie-head", createdAt: "2026-12-01T12:00:00Z", reply: { target: "1" } }),
    ];
    const merged = mergeSegmentMessages([{ messages: old }, { messages: head }]);
    const out = inSentOrder(merged.map((m) => exportMessageOf(m, ctx)!));
    expect(out.map((m) => m.text)).toEqual(["a", "b", "tie-old", "tie-head"]);
    const span = 2 ** 40;
    expect(out.map((m) => m.id)).toEqual([String(1 - span), "1", String(2 - span), "2"]);
    // A reply inside the older segment points at the older message's new id;
    // the head's keeps its own.
    expect(out[2]?.reply_to).toBe(String(1 - span));
    expect(out[3]?.reply_to).toBe("1");
  });

  it("takes the distance from the head for each older segment", () => {
    const one = msg({ messageId: "5", createdAt: "2026-12-01T10:00:00Z" });
    const merged = mergeSegmentMessages([{ messages: [one] }, { messages: [one] }, { messages: [one] }]);
    const span = 2 ** 40;
    expect(merged.map((m) => m.messageId)).toEqual([String(5 - 2 * span), String(5 - span), "5"]);
  });
});
