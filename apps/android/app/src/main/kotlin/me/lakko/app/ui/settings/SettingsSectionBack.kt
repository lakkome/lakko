// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import me.lakko.app.R
import me.lakko.app.l10n.t
import me.lakko.app.ui.components.LkIcon

/**
 * The name the "‹ Section" control above a Settings page shows, while a
 * part of the page that goes back somewhere else is open (a list inside
 * Who can find me goes back to that page, not to Privacy). `null` outside
 * the control.
 */
internal val LocalSettingsBackTitle = compositionLocalOf<MutableState<String?>?> { null }

/** While composed, the "‹ Section" control above this page names [title]
 *  instead (and its press is the system back, which this part handles). */
@Composable
internal fun SettingsBackTitleOverride(title: String) {
    val holder = LocalSettingsBackTitle.current ?: return
    DisposableEffect(holder, title) {
        holder.value = title
        onDispose { if (holder.value == title) holder.value = null }
    }
}

/**
 * `docs/ux/settings.md` section 7 — a page opened from a Settings section,
 * in a wide window where the section list is beside it: a text button
 * "‹ Section" above the page's title, in place of the page's own back icon.
 * [onBack] runs on a press (the caller sends it through the system back, so
 * a page's own leave guard still asks).
 */
@Composable
public fun SettingsSectionBack(
    sectionTitle: String,
    onBack: () -> Unit,
    content: @Composable () -> Unit,
) {
    val override = remember { mutableStateOf<String?>(null) }
    val shown = override.value ?: sectionTitle
    val spoken = t("settings.back_to_section", mapOf("section" to shown))
    Column(modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars)) {
        TextButton(
            onClick = onBack,
            modifier = Modifier
                .padding(start = 4.dp, top = 4.dp)
                .semantics { contentDescription = spoken },
        ) {
            LkIcon(
                R.drawable.ic_lk_chevron_back,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                size = 20.dp,
            )
            Spacer(Modifier.width(4.dp))
            Text(shown, maxLines = 1)
        }
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            CompositionLocalProvider(
                me.lakko.app.ui.shell.LocalScreenBackReplaced provides true,
                LocalSettingsBackTitle provides override,
            ) {
                content()
            }
        }
    }
}
