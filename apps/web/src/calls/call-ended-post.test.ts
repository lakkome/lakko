// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * `docs/ux/call-links.md` section 3.1 — one `call ended` message into every
 * chat this device holds with a card of the link, nowhere else, once.
 */
import { describe, expect, it } from "vitest";

import { postCallEnded, type CallEndedPostDeps } from "./call-ended-post";

const ORIGIN = "https://lakko.example";
const card = (slug: string): { text: string } => ({ text: `${ORIGIN}/c/${slug}#secretSECRET12` });

function deps(over: Partial<CallEndedPostDeps<string>> = {}): {
  deps: CallEndedPostDeps<string>;
  published: string[];
  recorded: string[];
} {
  const published: string[] = [];
  const recorded: string[] = [];
  let id = 100;
  return {
    published,
    recorded,
    deps: {
      callIdHex: "ab",
      slugs: new Set(["AbCd_12-"]),
      origin: ORIGIN,
      targets: () => [
        { groupIdB64: "A", groupIdHex: "0a", group: "group-a" },
        { groupIdB64: "B", groupIdHex: "0b", group: "group-b" },
      ],
      loadMessages: async () => ({
        "0a": { messages: [{ text: "hi" }, card("AbCd_12-")] },
        "0b": { messages: [{ text: "no card here" }] },
        // A chat in the log this device is no longer in.
        "0c": { messages: [card("AbCd_12-")] },
      }),
      compose: (slug) => new TextEncoder().encode(slug),
      publish: async (group) => {
        published.push(group);
        id += 1;
        return { messageId: id, createdAt: "2026-12-01T10:00:00Z" };
      },
      record: async (groupIdB64, slug, end) => {
        recorded.push(`${groupIdB64}:${slug}:${end.messageId}`);
      },
      sent: new Set(),
      ...over,
    },
  };
}

describe("postCallEnded", () => {
  it("sends into each held chat with a card of the link and files its own", async () => {
    const t = deps();
    expect(await postCallEnded(t.deps)).toBe(1);
    expect(t.published).toEqual(["group-a"]);
    expect(t.recorded).toEqual(["A:AbCd_12-:101"]);
  });

  it("sends at most once per call and chat", async () => {
    const t = deps();
    await postCallEnded(t.deps);
    expect(await postCallEnded(t.deps)).toBe(0);
    expect(t.published).toEqual(["group-a"]);
  });

  it("sends nothing without a known link id", async () => {
    const t = deps({ slugs: new Set() });
    expect(await postCallEnded(t.deps)).toBe(0);
    expect(t.published).toEqual([]);
  });

  it("a failed send into one chat leaves the others theirs", async () => {
    const t = deps({
      loadMessages: async () => ({
        "0a": { messages: [card("AbCd_12-")] },
        "0b": { messages: [card("AbCd_12-")] },
      }),
    });
    const publish = t.deps.publish;
    const d: CallEndedPostDeps<string> = {
      ...t.deps,
      publish: async (group, bytes) => {
        if (group === "group-a") throw new Error("down");
        return publish(group, bytes);
      },
    };
    expect(await postCallEnded(d)).toBe(1);
    expect(t.recorded).toEqual(["B:AbCd_12-:101"]);
  });
});
