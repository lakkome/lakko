// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.ui.shell

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** One destination of the rail, drawn the way the tab bar draws it. */
internal data class RailDestination(
    val route: String,
    val label: String,
    /** The spoken name (the label, plus the attention note when there is one). */
    val spokenName: String,
    @androidx.annotation.DrawableRes val icon: Int,
    @androidx.annotation.DrawableRes val selectedIcon: Int,
    /** The badge, or `null` for none (the same badges the tab bar carries). */
    val badge: (@Composable () -> Unit)?,
)

/**
 * `docs/ux/navigation.md` section 9.2 and the design system's "Nav rail":
 * 72 wide, the Lakko logo at the top, the five destinations as an icon with
 * an 11-point label, the selected one an accent icon on the accent-soft pill
 * (the Material indicator, themed from the tokens as the tab bar is), the
 * person's own avatar at the bottom opening Settings > Profile. Runs the
 * full height inside the safe area.
 */
@Composable
internal fun LakkoNavRail(
    destinations: List<RailDestination>,
    selectedRoute: String?,
    onSelect: (String) -> Unit,
    ownAvatar: @Composable () -> Unit,
    ownAvatarLabel: String,
    onOwnAvatar: () -> Unit,
    railA11yLabel: String,
    modifier: Modifier = Modifier,
) {
    NavigationRail(
        modifier = modifier
            .width(splitRailWidthDp().dp)
            .semantics { paneTitle = railA11yLabel },
        containerColor = MaterialTheme.colorScheme.background,
        header = {
            me.lakko.app.ui.auth.BrandMark(size = 40.dp, modifier = Modifier.padding(top = 8.dp, bottom = 8.dp))
        },
    ) {
        for (dest in destinations) {
            val selected = dest.route == selectedRoute
            NavigationRailItem(
                selected = selected,
                onClick = { onSelect(dest.route) },
                icon = {
                    androidx.compose.material3.BadgedBox(
                        badge = { dest.badge?.invoke() },
                        modifier = Modifier.semantics(mergeDescendants = true) {
                            contentDescription = dest.spokenName
                        },
                    ) {
                        me.lakko.app.ui.components.LkIcon(
                            icon = if (selected) dest.selectedIcon else dest.icon,
                            contentDescription = null,
                        )
                    }
                },
                label = {
                    Text(
                        dest.label,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
            )
        }
        Spacer(Modifier.weight(1f))
        Box(
            modifier = Modifier
                .padding(bottom = 12.dp)
                .size(48.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClickLabel = ownAvatarLabel, onClick = onOwnAvatar)
                .semantics { contentDescription = ownAvatarLabel },
            contentAlignment = Alignment.Center,
        ) {
            ownAvatar()
        }
    }
}
