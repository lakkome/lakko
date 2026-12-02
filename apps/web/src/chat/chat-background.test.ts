// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import { describe, expect, it } from "vitest";

import {
  BACKGROUNDS,
  BUILT_IN_BACKGROUNDS,
  chatBackgroundStyle,
  PHOTO_DARK_SCRIM,
  PHOTO_LIGHT_SCRIM,
} from "./chat-background";
import { chatBackgroundPhotoSize, parseChatBackgroundChoice } from "./chat-background-store";

describe("chat backgrounds (docs/ux/settings.md 7.2)", () => {
  it("has the six built-ins in the screen's order", () => {
    expect(BUILT_IN_BACKGROUNDS).toEqual(["dots", "waves", "grid", "dawn", "dusk", "sea"]);
  });

  it("draws nothing for None, so the theme's plain colour shows", () => {
    expect(chatBackgroundStyle("none", false)).toEqual({});
    expect(chatBackgroundStyle("none", true)).toEqual({});
  });

  it("draws each built-in in a light and a dark variant", () => {
    for (const id of BUILT_IN_BACKGROUNDS) {
      const light = chatBackgroundStyle(id, false);
      const dark = chatBackgroundStyle(id, true);
      expect(light["background-image"]).toBeTruthy();
      expect(dark["background-image"]).not.toBe(light["background-image"]);
    }
    const dawn = BACKGROUNDS.dawn;
    if (dawn.kind !== "gradient") throw new Error("dawn is a gradient");
    expect(chatBackgroundStyle("dawn", true)["background-image"]).toContain(dawn.dark[0]!.color);
    expect(chatBackgroundStyle("dots", true)["background-color"]).toBe("#0f1220");
  });

  it("puts a light scrim over a photo in light mode and a dark one in dark mode", () => {
    expect(chatBackgroundStyle("photo", false, "blob:x")["background-image"]).toBe(
      `linear-gradient(${PHOTO_LIGHT_SCRIM}, ${PHOTO_LIGHT_SCRIM}), url("blob:x")`,
    );
    expect(chatBackgroundStyle("photo", true, "blob:x")["background-image"]).toContain(PHOTO_DARK_SCRIM);
    expect(chatBackgroundStyle("photo", true, null)).toEqual({});
  });

  it("reads an unknown stored choice as None", () => {
    expect(parseChatBackgroundChoice("sea")).toBe("sea");
    expect(parseChatBackgroundChoice("photo")).toBe("photo");
    expect(parseChatBackgroundChoice("plaid")).toBe("none");
    expect(parseChatBackgroundChoice(null)).toBe("none");
  });

  it("scales a photo to at most 2048 px on its longer side, never up", () => {
    expect(chatBackgroundPhotoSize(4096, 3072)).toEqual({ width: 2048, height: 1536 });
    expect(chatBackgroundPhotoSize(800, 600)).toEqual({ width: 800, height: 600 });
  });
});
