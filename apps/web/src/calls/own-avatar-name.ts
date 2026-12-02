// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * What the avatar on this device's own call tile takes its initials from.
 *
 * The own tile is LABELLED with the name typed for the call, else the profile
 * name, and `You` only when neither is set (`docs/ux/group-call-grid.md`
 * section 5.3). `You` is a label, not a name: its initials ("YO") named
 * nobody, while the rail and every other device drew the person's own
 * initials from their username. So the avatar follows the label while the
 * label is a name, and otherwise takes what the rail takes: the profile name,
 * else the username (`profile/member-label.ts` `ownAvatarLabel`).
 *
 * The call screen has no auth or profile context of its own (its tests render
 * it bare), so the call host publishes the own avatar name here.
 */
import { createSignal } from "solid-js";

const [ownName, setOwnName] = createSignal("");

/** The own avatar name the call host last published: the profile name, else
 *  the username, `""` when neither is known. */
export const ownCallAvatarName = ownName;

/** Called by the call host whenever the profile name or the username changes. */
export function setOwnCallAvatarName(displayName: string | null | undefined, username: string): void {
  const name = displayName?.trim() ?? "";
  setOwnName(name.length > 0 ? name : username.trim());
}

/**
 * The name the own tile's initials come from: the tile's own name when it has
 * one (the name typed for the call, or the profile name), else `ownName`.
 * `""` when neither is known: the caller draws its placeholder.
 */
export function ownTileAvatarLabel(tileDisplayName: string, ownAvatarName: string): string {
  const name = tileDisplayName.trim();
  return name.length > 0 ? name : ownAvatarName.trim();
}
