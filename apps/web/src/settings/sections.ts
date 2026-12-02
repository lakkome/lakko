// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * The sections of Settings, their order, and the pages under them
 * (`docs/ux/settings.md` sections 1 and 7). Pure, so the list and the
 * routing of an old URL are tested without a DOM.
 */

export type SettingsSection =
  | "profile"
  | "privacy"
  | "security"
  | "devices"
  | "notifications"
  | "folders"
  | "appearance"
  | "language"
  | "media"
  | "about";

/** A page opened from a section, never listed itself. */
export type SettingsSubPage =
  | "privacy-groups"
  | "privacy-contacts"
  | "privacy-blocked"
  | "privacy-reports"
  | "export"
  | "translation"
  | "text-size"
  | "supporters";

export type SettingsPage = SettingsSection | SettingsSubPage;

/** The sections, in the order every client shows them. */
export const SETTINGS_SECTIONS: readonly SettingsSection[] = [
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
];

/** The section each page belongs to: its back control and the highlighted
 *  entry of the section list. */
export const PAGE_SECTION: Readonly<Record<SettingsSubPage, SettingsSection>> = {
  "privacy-groups": "privacy",
  "privacy-contacts": "privacy",
  "privacy-blocked": "privacy",
  "privacy-reports": "privacy",
  export: "privacy",
  translation: "language",
  "text-size": "appearance",
  supporters: "about",
};

function isSubPage(s: string): s is SettingsSubPage {
  return Object.prototype.hasOwnProperty.call(PAGE_SECTION, s);
}

/** The section a page sits in (a section is its own). */
export function sectionOf(page: SettingsPage): SettingsSection {
  return isSubPage(page) ? PAGE_SECTION[page] : page;
}

/** Whether `page` is opened from a section (it shows a back control naming
 *  that section at every width). */
export function isPageUnderSection(page: SettingsPage): page is SettingsSubPage {
  return isSubPage(page);
}

/**
 * The page a `/settings/<segment>` URL opens, or `null` for none (the list
 * alone on a narrow screen). The removed Account section and the older
 * Data section open Profile, the removed Recovery page opens Security; `/settings/devices` is the device list.
 * `hasPage` drops a page this build does not have (Supporters without a
 * pinned release key).
 */
export function settingsPageOf(
  segment: string | undefined,
  sections: readonly string[],
  hasPage: (page: SettingsSubPage) => boolean = () => true,
): SettingsPage | null {
  if (segment === undefined) return null;
  if (segment === "account" || segment === "data") return "profile";
  // The Recovery page is gone; what it held is in Security.
  if (segment === "recovery") return "security";
  if (isSubPage(segment)) return hasPage(segment) ? segment : null;
  return sections.includes(segment) ? (segment as SettingsSection) : null;
}
