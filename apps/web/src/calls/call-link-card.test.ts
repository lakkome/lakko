// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * `docs/ux/call-links.md` section 3.1 — the card's three states through the
 * REAL shared rule (`lakko_ui_rules::call_link_card`), the time it prints,
 * who tells the chats, and which chats hold a card of a link.
 */
import { beforeAll, describe, expect, it } from "vitest";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

import init, { callLinkCard, callLinkLifetimeMs } from "../../wasm/lakko_ffi_wasm";
import {
  callEndedTime,
  callLinkCardView,
  cardSlugsOf,
  chatsWithCallCard,
  postsCallEnded,
} from "./call-link-card";

beforeAll(async () => {
  const path = fileURLToPath(new URL("../../wasm/lakko_ffi_wasm_bg.wasm", import.meta.url));
  await init({ module_or_path: readFileSync(path) });
});

const ORIGIN = "https://lakko.example";
const rule = (sent: number, end: number | undefined, now: number) => callLinkCard(sent, end, now);
const NOW = new Date(2026, 11, 1, 15, 0).getTime();
const iso = (ms: number): string => new Date(ms).toISOString();

describe("callLinkCardView", () => {
  it("a fresh card with no end is live", () => {
    expect(
      callLinkCardView({ cardCreatedAt: iso(NOW - 60_000), endedAt: undefined, nowMs: NOW, rule, locale: "en-GB" }),
    ).toEqual({ state: "live" });
  });

  it("an end makes it ended with the end's time, whatever the card's age", () => {
    const end = new Date(2026, 11, 1, 14, 32).getTime();
    expect(
      callLinkCardView({ cardCreatedAt: iso(NOW - 60 * 60_000), endedAt: iso(end), nowMs: NOW, rule, locale: "en-GB" }),
    ).toEqual({ state: "ended", endedAt: "14:32" });
    const old = NOW - 3 * callLinkLifetimeMs();
    expect(
      callLinkCardView({ cardCreatedAt: iso(old), endedAt: iso(old + 60_000), nowMs: NOW, rule, locale: "en-GB" }).state,
    ).toBe("ended");
  });

  it("a card as old as the link's lifetime with no end is expired", () => {
    const sent = NOW - callLinkLifetimeMs();
    expect(callLinkCardView({ cardCreatedAt: iso(sent), endedAt: undefined, nowMs: NOW, rule })).toEqual({
      state: "expired",
    });
    expect(
      callLinkCardView({ cardCreatedAt: iso(sent + 60_000), endedAt: undefined, nowMs: NOW, rule }).state,
    ).toBe("live");
  });

  it("an own card not acknowledged yet counts as sent now", () => {
    expect(callLinkCardView({ cardCreatedAt: undefined, endedAt: undefined, nowMs: NOW, rule }).state).toBe("live");
  });

  it("a rule that throws leaves the card live", () => {
    const broken = (): never => {
      throw new Error("no core");
    };
    expect(callLinkCardView({ cardCreatedAt: iso(NOW), endedAt: iso(NOW), nowMs: NOW, rule: broken }).state).toBe(
      "live",
    );
  });
});

describe("callEndedTime", () => {
  const now = new Date(2026, 11, 1, 15, 0);
  it("the time alone today, a short date and the time on another day", () => {
    expect(callEndedTime(new Date(2026, 11, 1, 14, 32).toISOString(), now, "en-GB")).toBe("14:32");
    expect(callEndedTime(new Date(2026, 10, 28, 14, 32).toISOString(), now, "en-GB")).toBe("28 Nov, 14:32");
    expect(callEndedTime(new Date(2025, 10, 28, 14, 32).toISOString(), now, "en-GB")).toBe("28 Nov 2025, 14:32");
    expect(callEndedTime("nope", now, "en-GB")).toBe("");
  });
});

describe("postsCallEnded", () => {
  it("the last one out tells the chats; anyone else does not", () => {
    expect(postsCallEnded({ wasLive: true, how: "left", othersInRoom: 0 })).toBe(true);
    expect(postsCallEnded({ wasLive: true, how: "left", othersInRoom: 1 })).toBe(false);
  });

  it("ending for everyone always tells; never having been in the call never does", () => {
    expect(postsCallEnded({ wasLive: true, how: "ended-for-everyone", othersInRoom: 3 })).toBe(true);
    expect(postsCallEnded({ wasLive: false, how: "ended-for-everyone", othersInRoom: 0 })).toBe(false);
    expect(postsCallEnded({ wasLive: false, how: "left", othersInRoom: 0 })).toBe(false);
  });
});

describe("chatsWithCallCard / cardSlugsOf", () => {
  const card = (slug: string): { text: string } => ({ text: `${ORIGIN}/c/${slug}#secretSECRET12` });

  it("lists the chats holding a card of the link, each once", () => {
    const held = {
      a: { messages: [card("AbCd_12-"), card("AbCd_12-")] },
      b: { messages: [{ text: "hello" }, card("Other123")] },
      c: { messages: [{ text: `look at ${ORIGIN}/c/AbCd_12-#x` }] },
      d: { messages: [{ text: `https://elsewhere.example/c/AbCd_12-#x` }] },
    };
    expect(chatsWithCallCard(held, new Set(["AbCd_12-"]), ORIGIN)).toEqual(["a"]);
    expect(chatsWithCallCard(held, new Set(), ORIGIN)).toEqual([]);
  });

  it("reads the slugs of the cards a chat shows", () => {
    expect([...cardSlugsOf([card("AbCd_12-").text, "hi", card("Other123").text], ORIGIN)].sort()).toEqual([
      "AbCd_12-",
      "Other123",
    ]);
  });
});
