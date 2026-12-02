// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.ui.auth

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import me.lakko.app.R
import me.lakko.app.l10n.UiText
import me.lakko.app.l10n.t
import me.lakko.app.l10n.text
import me.lakko.app.ui.components.LkIcon
import me.lakko.app.ui.components.LkIconSize

/**
 * Shared chrome for the signed-out screens (docs/ux/client-redesign.md
 * section 5.6): a top app bar with the system back arrow, a scrolling column
 * with the 16 dp page padding, and the small building blocks every form
 * repeats. Insets: the roots outside the tabbed shell already pad the safe
 * drawing area (which includes the keyboard), so the scaffold sees none.
 *
 * In a wide window (`docs/ux/navigation.md` 9.2) the screen keeps its phone
 * form: the bar and the column are one centred column at most
 * [SIGNED_OUT_MAX_WIDTH_DP] wide on one page surface, the bar in the page
 * colour so no band of another colour stands over the column. A narrow
 * window draws exactly as before. One structure at both widths, so a width
 * change lays the screen out again without resetting it (section 9.4).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
public fun AuthScaffold(
    title: String,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    /** Show the language button in the top bar (sign-in and sign-up, ADR-0061). */
    showLanguageButton: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val wide = me.lakko.app.ui.shell.wideWindowNow()
    val page = MaterialTheme.colorScheme.background
    val column = if (wide) Modifier.widthIn(max = SIGNED_OUT_MAX_WIDTH_DP.dp) else Modifier
    Scaffold(
        modifier = modifier,
        containerColor = page,
        topBar = {
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                TopAppBar(
                    title = { Text(title) },
                    navigationIcon = {
                        if (onBack != null) {
                            IconButton(onClick = onBack) {
                                LkIcon(R.drawable.ic_lk_chevron_back, contentDescription = t("common.back"))
                            }
                        }
                    },
                    actions = {
                        if (showLanguageButton) me.lakko.app.ui.settings.AuthLanguageButton()
                    },
                    colors = me.lakko.app.ui.shell.pageTopBarColors(),
                    modifier = column,
                )
            }
        },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState()),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = column
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                content = content,
            )
        }
    }
}

/**
 * `docs/ux/navigation.md` 9.2 — the signed-out screens and the sign-up /
 * protect steps keep their phone layout in a wide window, centred at most
 * this wide (chosen).
 */
internal const val SIGNED_OUT_MAX_WIDTH_DP: Int = 480

/** The logo tile, used once on the auth screens (design system section 1). */
@Composable
public fun BrandMark(size: Dp = 88.dp, modifier: Modifier = Modifier) {
    Image(
        painter = painterResource(R.drawable.lakko_brand_mark),
        contentDescription = "Lakko",
        modifier = modifier
            .size(size)
            .clip(MaterialTheme.shapes.large),
    )
}

/** A password field with a show / hide toggle. */
@Composable
public fun PasswordField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    imeAction: ImeAction = ImeAction.Next,
    onDone: (() -> Unit)? = null,
    supportingText: String? = null,
) {
    var visible by rememberSaveable { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = imeAction),
        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { onDone?.invoke() }),
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        supportingText = supportingText?.let { { Text(it) } },
        trailingIcon = {
            IconButton(onClick = { visible = !visible }) {
                LkIcon(
                    if (visible) R.drawable.ic_lk_eye_slash else R.drawable.ic_lk_eye,
                    contentDescription = if (visible) t("auth.password.hide") else t("auth.password.show"),
                    size = LkIconSize.Row,
                )
            }
        },
        modifier = modifier.fillMaxWidth(),
    )
}

/** A full-width primary button that shows a spinner and [busyLabel] while busy. */
@Composable
public fun BusyButton(
    label: String,
    busy: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    busyLabel: String = t("common.loading"),
) {
    Button(
        onClick = onClick,
        enabled = enabled && !busy,
        modifier = modifier.fillMaxWidth(),
    ) {
        if (busy) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onPrimary,
            )
            Spacer(Modifier.width(8.dp))
            Text(busyLabel)
        } else {
            Text(label)
        }
    }
}

/** One error sentence under a form, rendered from its catalog key (ADR-0061). */
@Composable
public fun FormError(message: UiText?, modifier: Modifier = Modifier) {
    FormError(message?.text(), modifier)
}

/** One error sentence under a form, in the danger colour. */
@Composable
public fun FormError(message: String?, modifier: Modifier = Modifier) {
    if (message == null) return
    Text(
        text = message,
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium,
        modifier = modifier.padding(top = 8.dp),
    )
}

/**
 * A checkbox with its sentence beside it, the whole row one control (the web
 * `.lk-check`): the row is toggleable with the checkbox role, so TalkBack
 * reads the sentence as the box's label and its state as checked or not.
 */
@Composable
public fun AuthCheckRow(
    text: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Row(
        verticalAlignment = Alignment.Top,
        modifier = modifier
            .fillMaxWidth()
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Checkbox,
                onValueChange = onCheckedChange,
            )
            .padding(vertical = 4.dp),
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Spacer(Modifier.width(8.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

/** A muted lead-in sentence under a screen title. */
@Composable
public fun Lead(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}

/** "Prompt  Action" footer line, the action as a text button. */
@Composable
public fun FooterLink(prompt: String, action: String, onClick: () -> Unit, enabled: Boolean = true) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = prompt,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(onClick = onClick, enabled = enabled) { Text(action) }
    }
}

/**
 * The plain-language "How Lakko protects your password" sheet the log-in
 * screen links to. No protocol names: what the user gets, not how it is built.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
public fun PasswordExplainerSheet(onDismiss: () -> Unit) {
    ModalBottomSheet(sheetMaxWidth = me.lakko.app.ui.shell.lakkoSheetMaxWidth(), onDismissRequest = onDismiss) {
        Column(modifier = Modifier.padding(horizontal = 24.dp).padding(bottom = 32.dp)) {
            Text(t("auth.explainer.title"), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(12.dp))
            Text(t("auth.explainer.never_leaves"), style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(12.dp))
            Text(t("auth.explainer.same_answer"), style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(12.dp))
            Text(t("auth.explainer.ways_back"), style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(16.dp))
            TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) { Text(t("common.close")) }
        }
    }
}

/** A tappable method row: icon, title, one-line subtitle (the Recover list). */
@Composable
public fun MethodRow(
    @androidx.annotation.DrawableRes icon: Int,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    // A row of the protect step that is turned on: a green check and this
    // word at the trailing edge in place of the chevron (UX
    // identity-recovery 19.1a, maintainer 2026-12-02).
    doneLabel: String? = null,
) {
    androidx.compose.material3.ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(subtitle) },
        leadingContent = {
            LkIcon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, size = LkIconSize.Row)
        },
        trailingContent = {
            if (doneLabel != null) {
                val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
                val success = if (dark) me.lakko.app.ui.theme.LakkoDark.success else me.lakko.app.ui.theme.LakkoLight.success
                androidx.compose.foundation.layout.Row(
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                ) {
                    LkIcon(
                        R.drawable.ic_lk_checkmark_circle_fill,
                        contentDescription = null,
                        tint = success,
                        size = LkIconSize.Mark,
                    )
                    androidx.compose.foundation.layout.Spacer(Modifier.width(4.dp))
                    Text(
                        doneLabel,
                        color = success,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            } else {
                LkIcon(
                    R.drawable.ic_lk_chevron_forward,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    size = LkIconSize.Mark,
                )
            }
        },
        colors = androidx.compose.material3.ListItemDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(MaterialTheme.shapes.medium)
            .clickable(enabled = enabled, onClick = onClick),
    )
}
