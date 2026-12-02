// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.lakko.app.R
import me.lakko.app.chat.ChatMessage
import me.lakko.app.chat.Direction
import me.lakko.app.l10n.t
import me.lakko.app.ui.chat.Bubble
import me.lakko.app.ui.chat.OwnReadState
import me.lakko.app.ui.components.LkIcon
import me.lakko.app.ui.theme.ChatBackgroundChoice
import me.lakko.app.ui.theme.ChatBackgroundStore
import me.lakko.app.ui.theme.chatBackground
import me.lakko.app.ui.theme.isLakkoDark

/**
 * Settings > Appearance, the live chat preview (`docs/ux/settings.md`
 * section 7.1): the app's own message bubbles (the chat's [Bubble]) in the
 * theme, text size and chat background now chosen. It follows every change
 * at once: the app re-themes on a theme change and the bubbles read the
 * text size themselves.
 */
@Composable
internal fun AppearanceChatPreview(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val hub = remember { me.lakko.app.media.ChatMediaHub(context, scope) }
    DisposableEffect(hub) { onDispose { hub.dispose() } }
    val background by ChatBackgroundStore.state.collectAsStateWithLifecycle()
    val incomingText = t("settings.appearance.preview.incoming")
    val outgoingText = t("settings.appearance.preview.outgoing")
    val incoming = remember(incomingText) {
        ChatMessage(messageId = 0L, direction = Direction.Incoming, text = incomingText, createdAt = "")
    }
    val outgoing = remember(outgoingText) {
        ChatMessage(messageId = 0L, direction = Direction.Outgoing, text = outgoingText, createdAt = "")
    }
    val language = me.lakko.app.l10n.LocalStrings.current.language
    val use24h = remember { me.lakko.app.l10n.DeviceFormats.is24Hour(context) }
    fun clock(hour: Int, minute: Int): String = me.lakko.app.l10n.DeviceFormats.clockTime(
        java.time.ZonedDateTime.now().withHour(hour).withMinute(minute),
        use24h,
        java.util.Locale.forLanguageTag(language),
    )
    Column(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.background)
            .chatBackground(background.choice, background.photo, isLakkoDark())
            .padding(12.dp),
    ) {
        Column(horizontalAlignment = Alignment.Start) {
            me.lakko.app.ui.theme.ChatTextScale {
                Text(
                    text = t("settings.appearance.preview.author"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    modifier = Modifier.padding(start = 4.dp, bottom = 2.dp),
                )
            }
            PreviewBubble(incoming, clock(10, 42), hub, own = false)
        }
        Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
            PreviewBubble(outgoing, clock(10, 43), hub, own = true)
        }
    }
}

@Composable
private fun PreviewBubble(msg: ChatMessage, time: String, hub: me.lakko.app.media.ChatMediaHub, own: Boolean) {
    Bubble(
        msg = msg,
        time = time,
        maxBubbleWidth = 260.dp,
        mediaHub = hub,
        onOpenReactionPicker = {},
        ownIdentity = null,
        isOwn = own,
        actionsAvailable = false,
        readState = OwnReadState.None,
        background = if (own) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
        contentColor = if (own) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
        onPreview = {},
        onSave = {},
        onEdit = {},
        onDelete = {},
        onReact = {},
        onRetrySend = {},
    )
}

/**
 * Settings > Appearance > Chat background (`docs/ux/settings.md` section
 * 7.2): None, the six built-ins and the person's photo, as square tiles;
 * the selected tile has the accent border and check badge of the theme
 * cards. "Choose a photo" opens the system photo picker (the only way to
 * reach the person's photos); "Remove photo" goes back to None.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatBackgroundCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by ChatBackgroundStore.state.collectAsStateWithLifecycle()
    var failed by remember { mutableStateOf(false) }
    val dark = isLakkoDark()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch { failed = !ChatBackgroundStore.setPhoto(context.applicationContext, uri) }
    }
    val pick = {
        failed = false
        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(t("settings.appearance.background.title"), style = MaterialTheme.typography.bodyLarge)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.selectableGroup(),
        ) {
            for (choice in ChatBackgroundChoice.BUILT_IN) {
                BackgroundTile(
                    label = t(choice.labelKey),
                    selected = state.choice == choice,
                    onClick = {
                        failed = false
                        scope.launch { ChatBackgroundStore.choose(context.applicationContext, choice) }
                    },
                ) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                            .chatBackground(choice, null, dark),
                    )
                }
            }
            val photo = state.photo
            BackgroundTile(
                label = t("settings.appearance.background.photo"),
                selected = state.choice == ChatBackgroundChoice.PHOTO && photo != null,
                onClick = pick,
            ) {
                if (photo != null) {
                    Box(Modifier.fillMaxSize().chatBackground(ChatBackgroundChoice.PHOTO, photo, dark))
                } else {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant),
                    ) {
                        LkIcon(
                            R.drawable.ic_lk_photo,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            size = 20.dp,
                        )
                    }
                }
            }
        }
        Row {
            TextButton(onClick = pick) { Text(t("settings.appearance.background.choose_photo")) }
            if (state.photo != null) {
                TextButton(onClick = {
                    failed = false
                    scope.launch { ChatBackgroundStore.removePhoto(context.applicationContext) }
                }) { Text(t("settings.appearance.background.remove_photo")) }
            }
        }
        if (failed) {
            Text(
                t("settings.appearance.background.photo_error"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun BackgroundTile(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier = Modifier
            .size(72.dp)
            .clip(shape)
            .border(
                width = if (selected) 2.dp else 1.dp,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                shape = shape,
            )
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = label },
    ) {
        Box(Modifier.fillMaxSize().padding(if (selected) 2.dp else 1.dp).clip(RoundedCornerShape(10.dp))) { content() }
        if (selected) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .size(18.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary),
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
}
