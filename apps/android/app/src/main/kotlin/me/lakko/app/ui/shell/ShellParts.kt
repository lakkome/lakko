// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The conversation open in the wide content column, as the conversation
 * list names its rows (a chat's group id, a channel's id), or `null`. The
 * list draws that row selected and keeps it in view (`navigation.md` 9.2,
 * 9.4). Always `null` in a narrow window.
 */
internal val LocalSelectedConversationId = compositionLocalOf<String?> { null }

/**
 * Section 9.2 — the wide Chats content column with nothing open: the hint
 * as a pill centred on the page surface, as on web (`.lk-hint-pill`).
 */
@Composable
internal fun SelectChatHint(text: String) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.Center,
    ) {
        val shape = RoundedCornerShape(percent = 50)
        Text(
            text = text,
            fontSize = 15.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .background(MaterialTheme.colorScheme.surface, shape)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)
                .padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}

/**
 * `docs/ux/navigation.md` 9.2 — Lakko's sheets, menus and dialogs keep their
 * phone form in a wide window, centred at most this wide (chosen).
 */
internal const val PHONE_FORM_MAX_WIDTH_DP: Int = 560

/**
 * The colours of a top bar that stands over a centred column in a wide
 * window (`docs/ux/navigation.md` 9.2: the Feed, the sign-up and protect
 * steps): the page colour, so the column and the page beside it are one
 * surface and no band of another colour floats over the column. In a narrow
 * window the Material default, unchanged.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun pageTopBarColors(): androidx.compose.material3.TopAppBarColors {
    val page = MaterialTheme.colorScheme.background
    return if (wideWindowNow()) {
        androidx.compose.material3.TopAppBarDefaults.topAppBarColors(
            containerColor = page,
            scrolledContainerColor = page,
        )
    } else {
        androidx.compose.material3.TopAppBarDefaults.topAppBarColors()
    }
}

/** Whether the window is wide now (the one value of section 9.1). */
@Composable
internal fun wideWindowNow(): Boolean {
    val wide by WindowLayout.wide.collectAsState()
    return wide
}

/** The widest a bottom sheet may be: [PHONE_FORM_MAX_WIDTH_DP] in a wide
 *  window (Material centres a narrower sheet), the Material default in a
 *  narrow one, which is unchanged. Every Lakko `ModalBottomSheet` passes it. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun lakkoSheetMaxWidth(): Dp =
    if (wideWindowNow()) PHONE_FORM_MAX_WIDTH_DP.dp else androidx.compose.material3.BottomSheetDefaults.SheetMaxWidth

/** A dialog surface's width cap: at most [PHONE_FORM_MAX_WIDTH_DP] in a wide
 *  window, nothing in a narrow one. */
@Composable
internal fun Modifier.phoneFormWidth(): Modifier =
    if (wideWindowNow()) this.widthIn(max = PHONE_FORM_MAX_WIDTH_DP.dp) else this

/**
 * The content of a full-screen Lakko dialog (a page drawn over the app: an
 * editor, a picker, a set-up screen). In a wide window it keeps its phone
 * form, centred at most [PHONE_FORM_MAX_WIDTH_DP] wide over the dimmed app;
 * in a narrow one it fills the window as before. Its own back icon is never
 * hidden by the wide content column rule (it covers what is under it).
 */
@Composable
internal fun PhoneFormDialogContent(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalContentColumnRootEntryId provides null) {
        // One structure at both widths, so a width change while the dialog
        // is open lays it out again without resetting it (section 9.4).
        val wide = wideWindowNow()
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box(
                modifier = if (wide) {
                    Modifier.widthIn(max = PHONE_FORM_MAX_WIDTH_DP.dp).fillMaxHeight()
                } else {
                    Modifier.fillMaxSize()
                },
            ) {
                content()
            }
        }
    }
}

/**
 * The back icon of a screen's top bar. Hidden when the screen is the first
 * item of the wide content column, where it covers nothing (section 9.2,
 * `conversation-info.md` 3.1); system back still works there.
 */
@Composable
internal fun LakkoBackButton(onClick: () -> Unit, contentDescription: String? = null) {
    if (!showsBackIcon()) return
    androidx.compose.material3.IconButton(onClick = onClick) {
        me.lakko.app.ui.components.LkIcon(
            me.lakko.app.R.drawable.ic_lk_chevron_back,
            contentDescription = contentDescription ?: me.lakko.app.l10n.t("common.back"),
        )
    }
}
