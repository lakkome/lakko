// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.calls

/**
 * The name a call tile's avatar takes its initials from.
 *
 * Someone else's tile: its [label]. This device's own tile: its name while it
 * has one (the name typed for the call, or the profile name), else
 * [ownAvatarName], the profile name or the username, as the rail's avatar has
 * it (`rememberOwnAvatarName`). Never the label `You`
 * (`docs/ux/group-call-grid.md` section 5.3): a label is not a name, and its
 * initials ("YO") named nobody. Empty when nothing is known; the tile then
 * draws the person glyph.
 */
public fun callTileAvatarName(
    displayName: String,
    isLocal: Boolean,
    ownAvatarName: String,
    label: String,
): String {
    if (!isLocal) return label
    return displayName.trim().ifEmpty { ownAvatarName.trim() }
}
