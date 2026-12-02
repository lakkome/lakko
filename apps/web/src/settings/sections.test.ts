// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import { describe, expect, it } from "vitest";

import { isPageUnderSection, SETTINGS_SECTIONS, sectionOf, settingsPageOf } from "./sections";

describe("Settings sections (docs/ux/settings.md section 1)", () => {
  it("lists the ten sections in order, with no Account", () => {
    expect(SETTINGS_SECTIONS).toEqual([
      "profile",
      "privacy",
      "security",
      "devices",
      "notifications",
      "folders",
      "appearance",
      "language",
      "media",
      "about",
    ]);
  });

  it("opens Profile for the old Account and Data URLs", () => {
    expect(settingsPageOf("account", SETTINGS_SECTIONS)).toBe("profile");
    expect(settingsPageOf("data", SETTINGS_SECTIONS)).toBe("profile");
    expect(settingsPageOf("recovery", SETTINGS_SECTIONS)).toBe("security");
  });

  it("opens the device list as a section", () => {
    expect(settingsPageOf("devices", SETTINGS_SECTIONS)).toBe("devices");
    expect(isPageUnderSection("devices")).toBe(false);
  });

  it("puts each page under its section, the export under Privacy", () => {
    expect(sectionOf("export")).toBe("privacy");
    expect(sectionOf("translation")).toBe("language");
    expect(sectionOf("text-size")).toBe("appearance");
    expect(sectionOf("supporters")).toBe("about");
    expect(sectionOf("privacy-blocked")).toBe("privacy");
    expect(sectionOf("privacy-reports")).toBe("privacy");
    expect(sectionOf("privacy-groups")).toBe("privacy");
    expect(sectionOf("privacy-contacts")).toBe("privacy");
    expect(isPageUnderSection("export")).toBe(true);
  });

  it("drops an unknown segment and a page the build lacks", () => {
    expect(settingsPageOf(undefined, SETTINGS_SECTIONS)).toBeNull();
    expect(settingsPageOf("nope", SETTINGS_SECTIONS)).toBeNull();
    expect(settingsPageOf("supporters", SETTINGS_SECTIONS, () => false)).toBeNull();
    expect(settingsPageOf("notifications", ["profile"])).toBeNull();
  });
});
