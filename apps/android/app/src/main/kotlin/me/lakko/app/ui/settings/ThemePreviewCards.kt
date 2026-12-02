// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.ui.settings

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.lakko.app.R
import me.lakko.app.l10n.t
import me.lakko.app.ui.components.LkIcon
import me.lakko.app.ui.components.LkIconSize
import me.lakko.app.ui.theme.LakkoDark
import me.lakko.app.ui.theme.LakkoLight
import me.lakko.app.ui.theme.LakkoTokens
import me.lakko.app.ui.theme.ThemeMode

/**
 * Settings > Appearance > Theme (`docs/ux/settings.md` section 7.1): three
 * cards side by side, each a miniature chat drawn in that theme's own tokens
 * (System: light on the start half, dark on the end half), the icon and
 * label under it. The selected card has a 2 dp accent border and a check
 * badge; each card is one radio button named by its label.
 */
@Composable
public fun ThemePreviewCards(
    selected: ThemeMode,
    onSelect: (ThemeMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier
            .fillMaxWidth()
            .selectableGroup(),
    ) {
        ThemeMode.entries.forEach { mode ->
            ThemeCard(
                mode = mode,
                selected = mode == selected,
                onClick = { onSelect(mode) },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun ThemeCard(mode: ThemeMode, selected: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val accent = MaterialTheme.colorScheme.primary
    val shape = RoundedCornerShape(12.dp)
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .clip(shape)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(4.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .border(
                    width = if (selected) 2.dp else 1.dp,
                    color = if (selected) accent else MaterialTheme.colorScheme.outlineVariant,
                    shape = shape,
                )
                .padding(if (selected) 2.dp else 1.dp)
                .clip(RoundedCornerShape(10.dp))
                .clearAndSetSemantics { },
        ) {
            when (mode) {
                ThemeMode.Light -> MiniChat(LakkoLight)
                ThemeMode.Dark -> MiniChat(LakkoDark)
                ThemeMode.System -> {
                    MiniChat(LakkoLight)
                    Box(Modifier.fillMaxSize().clip(EndHalf)) { MiniChat(LakkoDark) }
                    Box(
                        Modifier
                            .align(Alignment.Center)
                            .width(1.dp)
                            .fillMaxHeight()
                            .background(LakkoDark.border),
                    )
                }
            }
            if (selected) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(4.dp)
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(accent),
                ) {
                    LkIcon(
                        R.drawable.ic_lk_checkmark,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimary,
                        size = 12.dp,
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        // The icon over the label, on every card at every width: in the
        // wide layout's Settings list column (navigation.md 9.2, 240 to
        // 280 dp) a label beside its icon was cut, and stacking only the
        // card that did not fit made the cards differ in height.
        LkIcon(
            themeIcon(mode),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            size = LkIconSize.Mark,
        )
        Spacer(Modifier.height(2.dp))
        // Label size: in the narrowest list column (240 dp) a card is about
        // 55 dp inside, and "Системная" (ru) is the longest label; a label
        // that does not fit shrinks (down to 9 sp) instead of being cut.
        val label = t(themeLabelKey(mode))
        val baseSize = MaterialTheme.typography.labelMedium.fontSize
        var labelSize by remember(label, baseSize) { mutableStateOf(baseSize) }
        Text(
            label,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = labelSize),
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Clip,
            onTextLayout = { result ->
                if (result.hasVisualOverflow && labelSize.value > 9f) {
                    labelSize = (labelSize.value * 0.9f).sp
                }
            },
        )
    }
}

/** The end half of the box, by layout direction (the start half stays light). */
private val EndHalf: Shape = object : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val half = size.width / 2f
        return if (layoutDirection == LayoutDirection.Ltr) {
            Outline.Rectangle(Rect(half, 0f, size.width, size.height))
        } else {
            Outline.Rectangle(Rect(0f, 0f, half, size.height))
        }
    }
}

/** A miniature chat in [tokens]: header with avatar and name bar, one
 *  incoming bubble, one outgoing bubble in the accent, a composer strip.
 *  Text is drawn as rounded bars, never letters. */
@Composable
private fun MiniChat(tokens: LakkoTokens) {
    val bar = RoundedCornerShape(2.dp)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.background),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .height(16.dp)
                .background(tokens.surface)
                .padding(horizontal = 6.dp),
        ) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(tokens.accentSoft))
            Spacer(Modifier.width(4.dp))
            Box(Modifier.width(22.dp).height(4.dp).clip(bar).background(tokens.text))
        }
        Column(
            verticalArrangement = Arrangement.spacedBy(5.dp),
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 6.dp),
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(3.dp),
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(tokens.surface)
                    .padding(5.dp),
            ) {
                Box(Modifier.width(30.dp).height(3.dp).clip(bar).background(tokens.textMuted))
                Box(Modifier.width(20.dp).height(3.dp).clip(bar).background(tokens.textMuted))
            }
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(tokens.accent)
                        .padding(5.dp),
                ) {
                    Box(Modifier.width(24.dp).height(3.dp).clip(bar).background(tokens.accentFg))
                }
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(12.dp)
                .background(tokens.surface)
                .padding(horizontal = 6.dp, vertical = 3.dp),
        ) {
            Box(Modifier.fillMaxSize().clip(RoundedCornerShape(3.dp)).background(tokens.sunken))
        }
    }
}

@DrawableRes
private fun themeIcon(mode: ThemeMode): Int = when (mode) {
    ThemeMode.System -> R.drawable.ic_lk_display
    ThemeMode.Light -> R.drawable.ic_lk_sun
    ThemeMode.Dark -> R.drawable.ic_lk_moon
}

private fun themeLabelKey(mode: ThemeMode): String = when (mode) {
    ThemeMode.System -> "settings.appearance.theme.system"
    ThemeMode.Light -> "settings.appearance.theme.light"
    ThemeMode.Dark -> "settings.appearance.theme.dark"
}
