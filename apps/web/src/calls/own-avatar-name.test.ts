// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import { describe, expect, it } from "vitest";

import { ownCallAvatarName, ownTileAvatarLabel, setOwnCallAvatarName } from "./own-avatar-name";

describe("own call tile avatar name", () => {
  it("uses the tile's own name when it has one", () => {
    expect(ownTileAvatarLabel("Carl Walk", "callwalkc")).toBe("Carl Walk");
    expect(ownTileAvatarLabel("  Typed for call ", "callwalkc")).toBe("Typed for call");
  });

  it("falls back to the own avatar name, never to the label You", () => {
    expect(ownTileAvatarLabel("", "ipadwalk12020914")).toBe("ipadwalk12020914");
    expect(ownTileAvatarLabel("   ", "")).toBe("");
  });

  it("publishes the profile name, else the username", () => {
    setOwnCallAvatarName("Boris Walk", "boris");
    expect(ownCallAvatarName()).toBe("Boris Walk");
    setOwnCallAvatarName("  ", "ipadwalk12020914");
    expect(ownCallAvatarName()).toBe("ipadwalk12020914");
    setOwnCallAvatarName(null, "");
    expect(ownCallAvatarName()).toBe("");
  });
});
