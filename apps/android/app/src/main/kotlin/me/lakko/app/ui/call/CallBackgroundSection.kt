// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.ui.call

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.lakko.app.calls.BackgroundPhotoStore
import me.lakko.app.calls.BackgroundPresets
import me.lakko.app.calls.BackgroundSelection
import me.lakko.app.calls.BackgroundStatus
import me.lakko.app.calls.CameraBackground
import me.lakko.app.calls.CameraBackgroundSetting
import me.lakko.app.calls.NativeBackgroundChoiceCodec
import me.lakko.app.calls.backgroundPicturesAllowed
import me.lakko.app.calls.WebRtcPeerConnection
import me.lakko.app.R
import me.lakko.app.l10n.LocalStrings
import me.lakko.app.l10n.t
import me.lakko.app.ui.components.LkIcon
import me.lakko.app.ui.theme.LakkoDark
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import uniffi.lakko_ffi_uniffi.BackgroundTile
import uniffi.lakko_ffi_uniffi.BackgroundTileKind

/**
 * `Background` in the call's Settings sheet (`docs/ux/call-backgrounds.md`
 * section 2): a 16:9 preview of the camera as the others see it (not
 * mirrored), a grid of choices six to a row that opens collapsed to its
 * first row with `More` / `Less` under it, and the hint. In a narrow window
 * the grid is the one row `None`, `Blur`, `Strong blur` (no pictures,
 * maintainer decision 2026-12-01; the switch is [backgroundPicturesAllowed]).
 *
 * A tap applies at once; there is no Save. With the camera off the camera
 * runs for the preview only while the section is on screen (nothing is
 * sent, the camera button stays off). Own photos come from the platform
 * photo picker, the one the profile photo uses; a long-press on one offers
 * `Remove`.
 *
 * [cameraOn] is the camera button's state; [onTurnCameraOnWithout] runs
 * the failure button: no background, then the camera on.
 */
@Composable
internal fun CallBackgroundSection(
    cameraOn: Boolean,
    preferredCamera: String?,
    onTurnCameraOnWithout: () -> Unit,
) {
    val context = LocalContext.current
    remember(context) { CameraBackgroundSetting.attach(context) }
    val selection by CameraBackgroundSetting.holder.selection.collectAsState()
    // docs/ux/call-backgrounds.md 2.4 — the window's one wide value
    // (navigation.md 9.1). A fold or a resize lays the section out again: the
    // picture tiles leave or come back, and a stored picture reads as `Blur`
    // while narrow (the ring follows), without touching what is stored.
    val wideWindow by me.lakko.app.ui.shell.WindowLayout.wide.collectAsState()
    val picturesAllowed = backgroundPicturesAllowed(wideWindow)
    LaunchedEffect(picturesAllowed) { CameraBackgroundSetting.holder.refresh() }
    if (!CameraBackground.available) {
        // This device cannot run a background: no picker (UX section 3).
        // A choice stored anyway (an older build) keeps the camera from
        // being sent; the one way out is offered.
        if (selection.isBackground) {
            Text(t("call.background.failed"), color = LakkoDark.text, fontSize = 13.sp)
            Button(
                onClick = onTurnCameraOnWithout,
                colors = ButtonDefaults.buttonColors(
                    containerColor = LakkoDark.accent,
                    contentColor = LakkoDark.accentFg,
                ),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(t("call.background.failed_action"))
            }
        }
        return
    }
    val status by CameraBackground.status.collectAsState()
    val account = me.lakko.app.contacts.AcceptedContactsStore.boundAccountB64
    val store = remember(context) { BackgroundPhotoStore.onDevice(context) }
    var photosVersion by remember { mutableIntStateOf(0) }
    val photos by produceState(emptyList<String>(), account, photosVersion, picturesAllowed) {
        value = if (account == null || !picturesAllowed) {
            emptyList()
        } else {
            withContext(Dispatchers.IO) { store.list(account) }
        }
    }
    var unusable by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // The preview camera, only while the call's camera is off and none runs.
    DisposableEffect(cameraOn) {
        if (!cameraOn && !CameraBackground.cameraRunning()) {
            CameraBackground.startPreviewCamera(context, preferredCamera)
        }
        onDispose { CameraBackground.stopPreviewCamera() }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val acct = account ?: return@rememberLauncherForActivityResult
        scope.launch {
            val id = withContext(Dispatchers.IO) { addPickedPhoto(context, store, acct, uri, selection) }
            if (id == null) {
                unusable = true
            } else {
                unusable = false
                photosVersion++
                CameraBackground.select(context, BackgroundSelection.Photo(id))
            }
        }
    }

    Text(
        t("call.settings.background"),
        color = LakkoDark.textMuted,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier
            .padding(top = 10.dp)
            .semantics { heading() },
    )
    BackgroundPreview(
        cameraOn = cameraOn,
        status = status,
        selected = selection.isBackground,
        onTurnCameraOnWithout = {
            CameraBackground.stopPreviewCamera()
            onTurnCameraOnWithout()
        },
    )
    val strings = LocalStrings.current
    // The grid's order is the core's (`backgroundPickerTiles`) for the
    // choice stored when the sheet opened: that picture comes fourth, and a
    // pick inside the open sheet moves only the selection ring
    // ([openSheetTiles]). Always opens collapsed to its first row. On a
    // narrow window ([backgroundPicturesAllowed]) only `None`, `Blur` and `Strong
    // blur`: no pictures, no `+`, no `More`.
    val openedWith = remember { selection }
    val tiles = remember(openedWith, photos, picturesAllowed) {
        openSheetTiles(openedWith, photos, picturesAllowed)
    }
    val rowLen = remember { pickerRowLen() }
    var expanded by remember { mutableStateOf(false) }
    val shown = if (expanded) tiles else tiles.take(rowLen)
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
    ) {
        // Six to a row at every width, 8 dp apart, at most 96 dp each, the
        // row starting at the leading edge (UX section 2.1).
        val tileSize = ((maxWidth - TILE_GAP * (rowLen - 1)) / rowLen).coerceAtMost(TILE_MAX)
        // The outer column is as wide as the grid, so `More` / `Less` below
        // it lines up with the grid's trailing edge; it sits closer to the
        // last row than one row sits to the next (the text's own line
        // spacing makes up the rest).
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Column(
                modifier = Modifier.selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(TILE_GAP),
            ) {
                for (row in shown.chunked(rowLen)) {
                    val named = row.any { it.kind in NAMED_TILES }
                    Row(horizontalArrangement = Arrangement.spacedBy(TILE_GAP)) {
                        for (tile in row) {
                            key(tile.kind, tile.id) {
                                PickerTile(
                                    tile = tile,
                                    size = tileSize,
                                    reserveLabel = named,
                                    selection = selection,
                                    strings = strings,
                                    onSelect = { CameraBackground.select(context, it) },
                                    onAdd = {
                                        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                    },
                                    onRemove = { id ->
                                        val acct = account
                                        if (acct != null) {
                                            scope.launch {
                                                withContext(Dispatchers.IO) { store.remove(acct, id) }
                                                if (selection == BackgroundSelection.Photo(id)) {
                                                    CameraBackground.select(context, BackgroundSelection.None)
                                                }
                                                photosVersion++
                                            }
                                        }
                                    },
                                    store = store,
                                    account = account,
                                )
                            }
                        }
                    }
                }
            }
            if (tiles.size > rowLen) {
                // `More` / `Less` directly under the grid at its trailing edge
                // (`End` is left in a right-to-left language); the touch
                // target extends downward so it never covers a tile. The
                // chevron is decorative (UX 2.1).
                val moreLabel = if (expanded) t("call.background.less") else t("call.background.more")
                Box(
                    contentAlignment = Alignment.TopCenter,
                    modifier = Modifier
                        .align(Alignment.End)
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button) { expanded = !expanded }
                        .semantics {
                            // One disclosure button: TalkBack reads it as
                            // expanded or collapsed from the action it offers.
                            if (expanded) {
                                collapse { expanded = false; true }
                            } else {
                                expand { expanded = true; true }
                            }
                        }
                        .padding(horizontal = 4.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(moreLabel, color = LakkoDark.accent, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        LkIcon(
                            icon = if (expanded) R.drawable.ic_lk_chevron_up else R.drawable.ic_lk_chevron_down,
                            contentDescription = null,
                            size = 16.dp,
                            tint = LakkoDark.accent,
                        )
                    }
                }
            }
        }
    }
    if (unusable) {
        Text(
            t("call.background.photo_unusable"),
            color = LakkoDark.danger,
            fontSize = 13.sp,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    Text(t("call.settings.background_hint"), color = LakkoDark.textMuted, fontSize = 13.sp)
}

/** The preview: what the others receive, 16:9, never mirrored. */
@Composable
private fun BackgroundPreview(
    cameraOn: Boolean,
    status: BackgroundStatus,
    selected: Boolean,
    onTurnCameraOnWithout: () -> Unit,
) {
    val label = t("call.background.preview_label")
    val egl = remember { WebRtcPeerConnection.sharedEglContext() }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(12.dp))
            .background(LakkoDark.sunken)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        if (egl != null) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    SurfaceViewRenderer(ctx).also { view ->
                        view.init(egl, null)
                        view.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                        view.setMirror(false)
                        CameraBackground.addPreviewSink(view)
                    }
                },
                onRelease = { view ->
                    CameraBackground.removePreviewSink(view)
                    view.release()
                },
            )
        }
        val failed = selected && status == BackgroundStatus.FAILED
        val starting = selected && status == BackgroundStatus.STARTING && !failed
        when {
            failed -> PreviewNote {
                Text(
                    t("call.background.failed"),
                    color = LakkoDark.text,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                Button(
                    onClick = onTurnCameraOnWithout,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = LakkoDark.accent,
                        contentColor = LakkoDark.accentFg,
                    ),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(t("call.background.failed_action"))
                }
            }
            starting -> PreviewNote {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    color = LakkoDark.textMuted,
                    strokeWidth = 2.dp,
                )
                Text(t("call.background.preparing"), color = LakkoDark.text, fontSize = 13.sp)
            }
            !cameraOn -> Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                Text(
                    t("call.background.preview_camera_off"),
                    color = Color.White,
                    fontSize = 12.sp,
                    modifier = Modifier
                        .padding(8.dp)
                        .background(Color(0x99000000), RoundedCornerShape(6.dp))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun PreviewNote(content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(LakkoDark.sunken),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(16.dp),
        ) { content() }
    }
}

/** One tile of the grid, drawn by its kind. */
@Composable
private fun PickerTile(
    tile: BackgroundTile,
    size: Dp,
    reserveLabel: Boolean,
    selection: BackgroundSelection,
    strings: me.lakko.app.l10n.Strings,
    onSelect: (BackgroundSelection) -> Unit,
    onAdd: () -> Unit,
    onRemove: (id: String) -> Unit,
    store: BackgroundPhotoStore,
    account: String?,
) {
    when (tile.kind) {
        BackgroundTileKind.NONE -> Thumb(
            label = strings["call.background.none"],
            spoken = strings["call.background.none"],
            selected = selection == BackgroundSelection.None,
            showLabel = true,
            size = size,
            reserveLabel = reserveLabel,
            onClick = { onSelect(BackgroundSelection.None) },
        ) { NoneGlyph() }
        BackgroundTileKind.BLUR -> Thumb(
            label = strings["call.background.blur"],
            spoken = strings["call.background.blur"],
            selected = selection == BackgroundSelection.Blur(strong = false),
            showLabel = true,
            size = size,
            reserveLabel = reserveLabel,
            onClick = { onSelect(BackgroundSelection.Blur(strong = false)) },
        ) { BlurSwatch(strong = false) }
        BackgroundTileKind.STRONG_BLUR -> Thumb(
            label = strings["call.background.strong_blur"],
            spoken = strings["call.background.strong_blur"],
            selected = selection == BackgroundSelection.Blur(strong = true),
            showLabel = true,
            size = size,
            reserveLabel = reserveLabel,
            onClick = { onSelect(BackgroundSelection.Blur(strong = true)) },
        ) { BlurSwatch(strong = true) }
        BackgroundTileKind.PRESET -> {
            val name = strings["call.background.name.${tile.id}"]
            Thumb(
                label = name,
                spoken = strings.format("call.background.builtin_label", mapOf("name" to name)),
                selected = selection == BackgroundSelection.Preset(tile.id),
                showLabel = false,
                size = size,
                reserveLabel = reserveLabel,
                onClick = { onSelect(BackgroundSelection.Preset(tile.id)) },
            ) { PresetThumb(tile.id) }
        }
        BackgroundTileKind.PHOTO -> {
            val id = tile.id
            val removeLabel = strings["call.background.remove"]
            var menuOpen by remember { mutableStateOf(false) }
            val remove = {
                menuOpen = false
                onRemove(id)
            }
            Box {
                Thumb(
                    label = strings["call.background.your_photo"],
                    spoken = strings["call.background.your_photo"],
                    selected = selection == BackgroundSelection.Photo(id),
                    showLabel = false,
                    size = size,
                    reserveLabel = reserveLabel,
                    onClick = { onSelect(BackgroundSelection.Photo(id)) },
                    onLongClick = { menuOpen = true },
                    actions = listOf(CustomAccessibilityAction(removeLabel) { remove(); true }),
                ) { PhotoThumb(store, account, id) }
                if (menuOpen) {
                    // The call surfaces stay dark whatever the app theme.
                    me.lakko.app.ui.theme.LakkoTheme(dark = true) {
                        me.lakko.app.ui.components.LakkoMenu(
                            rows = listOf(
                                me.lakko.app.ui.components.LakkoMenuRow(removeLabel, icon = null) { remove() },
                            ),
                            onDismissRequest = { menuOpen = false },
                            separators = false,
                        )
                    }
                }
            }
        }
        BackgroundTileKind.ADD_PHOTO -> Thumb(
            label = strings["call.background.add_photo"],
            spoken = strings["call.background.add_photo"],
            selected = null,
            showLabel = false,
            size = size,
            reserveLabel = reserveLabel,
            onClick = onAdd,
        ) {
            Text("+", color = LakkoDark.text, fontSize = 26.sp, fontWeight = FontWeight.Light)
        }
    }
}

/** One thumbnail: a button with a spoken name and, when [selected] is not
 *  `null`, a selected state (UX section 7). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Thumb(
    label: String,
    spoken: String,
    selected: Boolean?,
    showLabel: Boolean,
    size: Dp,
    reserveLabel: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    actions: List<CustomAccessibilityAction> = emptyList(),
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.width(size),
    ) {
        Box(
            modifier = Modifier
                .size(size)
                .clip(shape)
                .background(LakkoDark.sunken)
                .border(
                    width = if (selected == true) 2.dp else 1.dp,
                    color = if (selected == true) LakkoDark.accent else LakkoDark.border,
                    shape = shape,
                )
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
                .semantics {
                    contentDescription = spoken
                    role = Role.Button
                    if (selected != null) this.selected = selected
                    if (actions.isNotEmpty()) customActions = actions
                },
            contentAlignment = Alignment.Center,
        ) { content() }
        // Every tile of a row with names keeps the name lines' height,
        // labelled or not, so the tiles of the row line up. Only the first
        // row has names (`None`, `Blur`, `Strong blur` are always first).
        if (reserveLabel) {
            Box(modifier = Modifier.height(LABEL_HEIGHT), contentAlignment = Alignment.TopCenter) {
                if (showLabel) {
                    Text(
                        label,
                        color = LakkoDark.textMuted,
                        fontSize = 11.sp,
                        lineHeight = 13.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                        // The button above already speaks the name.
                        modifier = Modifier.clearAndSetSemantics { },
                    )
                }
            }
        }
    }
}

private val LABEL_HEIGHT = 28.dp

/** The gap between tiles and between rows (UX section 2.1). */
private val TILE_GAP = 8.dp

/** The largest tile, on a wide sheet (UX section 2.1, chosen). */
private val TILE_MAX = 96.dp

/** The tiles drawn with their name under them (UX section 2.1). */
private val NAMED_TILES = setOf(BackgroundTileKind.NONE, BackgroundTileKind.BLUR, BackgroundTileKind.STRONG_BLUR)

/** Tiles per row when the core cannot be asked; the core says 6. */
private const val PICKER_ROW_LEN = 6

@Composable
private fun NoneGlyph() {
    Box(
        modifier = Modifier
            .size(28.dp)
            .border(2.dp, LakkoDark.textMuted, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .rotate(45f)
                .size(width = 2.dp, height = 30.dp)
                .background(LakkoDark.textMuted),
        )
    }
}

@Composable
private fun BlurSwatch(strong: Boolean) {
    val colours = if (strong) {
        listOf(Color(0xFF7A86B8), Color(0xFF9AA4C8), Color(0xFF8C97C0))
    } else {
        listOf(Color(0xFF6C7BB5), Color(0xFFB9C1DC), Color(0xFF5A6AA8))
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.radialGradient(colours)),
    )
}

@Composable
private fun PresetThumb(id: String) {
    val context = LocalContext.current
    val bitmap by produceState<Bitmap?>(null, id) {
        value = withContext(Dispatchers.IO) { BackgroundPresets.thumbnail(context, id) }
    }
    bitmap?.let {
        Image(
            bitmap = it.asImageBitmap(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
private fun PhotoThumb(store: BackgroundPhotoStore, account: String?, id: String) {
    val bitmap by produceState<Bitmap?>(null, account, id) {
        value = withContext(Dispatchers.IO) {
            val acct = account ?: return@withContext null
            store.read(acct, id)?.let { BackgroundPhotoStore.decodeThumbnail(it, THUMB_PIXELS) }
        }
    }
    bitmap?.let {
        Image(
            bitmap = it.asImageBitmap(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

private const val THUMB_PIXELS = 160

/**
 * The picker's tiles in the core's order (`backgroundPickerTiles`, UX
 * section 2.1). Without the core only the three fixed tiles show: this
 * client does not re-derive the order.
 */
private fun pickerTiles(selection: BackgroundSelection, photos: List<String>): List<BackgroundTile> = try {
    uniffi.lakko_ffi_uniffi.backgroundPickerTiles(NativeBackgroundChoiceCodec.write(selection), photos)
} catch (_: Throwable) {
    listOf(
        BackgroundTile(BackgroundTileKind.NONE, ""),
        BackgroundTile(BackgroundTileKind.BLUR, ""),
        BackgroundTile(BackgroundTileKind.STRONG_BLUR, ""),
    )
}

/**
 * The grid's tiles for one open Settings sheet (maintainer, 2026-12-01):
 * ordered by [openedWith], the choice stored when the sheet opened, never by
 * a selection made inside it, so a pick only moves the selection ring and the
 * picked picture comes fourth the next time the sheet opens. The own [photos]
 * (newest first) still follow the store while it is open: a removed photo
 * leaves its place and the rest close up, a newly added one appears where the
 * core puts the newest photo, right after the presets (behind a picture
 * selected when the sheet opened, which stays fourth). Without pictures (a
 * phone) the three fixed tiles only.
 */
internal fun openSheetTiles(
    openedWith: BackgroundSelection,
    photos: List<String>,
    picturesAllowed: Boolean,
    rule: (BackgroundSelection, List<String>) -> List<BackgroundTile> = ::pickerTiles,
): List<BackgroundTile> = if (picturesAllowed) {
    rule(openedWith, photos)
} else {
    rule(BackgroundSelection.None, emptyList()).filter { it.kind in NAMED_TILES }
}

/** Tiles per row, and in the collapsed grid (`backgroundPickerRowLen`). */
private fun pickerRowLen(): Int = try {
    uniffi.lakko_ffi_uniffi.backgroundPickerRowLen().toInt().coerceAtLeast(1)
} catch (_: Throwable) {
    PICKER_ROW_LEN
}

/** Reads the picked [uri], encodes it and stores it; the new id, or `null`
 *  when it is not a picture this device can use. */
private fun addPickedPhoto(
    context: Context,
    store: BackgroundPhotoStore,
    account: String,
    uri: Uri,
    selection: BackgroundSelection,
): String? {
    val tmp = File(context.cacheDir, "lakko-background-pick-${System.nanoTime()}.img")
    return try {
        context.contentResolver.openInputStream(uri)?.use { input ->
            tmp.outputStream().use { input.copyTo(it) }
        } ?: return null
        val jpeg = BackgroundPhotoStore.encodePicked(tmp) ?: return null
        store.add(account, jpeg, (selection as? BackgroundSelection.Photo)?.id)
    } catch (_: Throwable) {
        null
    } finally {
        tmp.delete()
    }
}

/**
 * The self-view while a background is getting ready (UX section 3): the
 * person's own avatar with a small spinner, since no picture is sent yet.
 */
@Composable
internal fun BackgroundStartingCover(modifier: Modifier = Modifier, avatarSize: androidx.compose.ui.unit.Dp = 56.dp) {
    val you = t("call.participant.you")
    val name = me.lakko.app.ui.components.rememberOwnAvatarName(you)
    Box(
        modifier = modifier.background(LakkoDark.sunken),
        contentAlignment = Alignment.Center,
    ) {
        me.lakko.app.ui.components.LakkoAvatar(
            name = name,
            size = avatarSize,
            avatar = me.lakko.app.ui.components.rememberOwnAvatar(),
        )
        CircularProgressIndicator(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(8.dp)
                .size(16.dp),
            color = LakkoDark.textMuted,
            strokeWidth = 2.dp,
        )
    }
}

/** Whether the own camera tile shows [BackgroundStartingCover] now. */
@Composable
internal fun backgroundStarting(): Boolean {
    val status by CameraBackground.status.collectAsState()
    val selection by CameraBackgroundSetting.holder.selection.collectAsState()
    return selection.isBackground && status == BackgroundStatus.STARTING
}

/** The call screen's failure line (UX section 3), for a few seconds after
 *  a failure; turns the camera off through [onCameraOff] when it is on. */
@Composable
internal fun BackgroundFailureLine(
    cameraOn: Boolean,
    onCameraOff: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentCameraOn by androidx.compose.runtime.rememberUpdatedState(cameraOn)
    val currentOff by androidx.compose.runtime.rememberUpdatedState(onCameraOff)
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        CameraBackground.failures.collect {
            if (currentCameraOn) currentOff()
            shown = true
        }
    }
    LaunchedEffect(shown) {
        if (shown) {
            kotlinx.coroutines.delay(FAILURE_LINE_MS)
            shown = false
        }
    }
    // The camera coming on again gives a failed background another chance;
    // only a change from off to on, not the screen being drawn again.
    var wasOn by remember { mutableStateOf(cameraOn) }
    LaunchedEffect(cameraOn) {
        if (cameraOn && !wasOn) CameraBackground.cameraTurnedOn()
        wasOn = cameraOn
    }
    // With the camera off no frame is processed unless the preview is open
    // (the stage's pause); back to on outside the call screen.
    DisposableEffect(cameraOn) {
        CameraBackground.cameraOn = cameraOn
        onDispose { CameraBackground.cameraOn = true }
    }
    if (shown) {
        Text(
            t("call.background.failed"),
            color = LakkoDark.text,
            fontSize = 14.sp,
            textAlign = TextAlign.Center,
            modifier = modifier
                .padding(horizontal = 24.dp)
                .background(LakkoDark.surface, RoundedCornerShape(10.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp)
                .semantics { liveRegion = LiveRegionMode.Assertive },
        )
    }
}

/** How long the failure line stays on the call screen. Chosen, not measured. */
private const val FAILURE_LINE_MS = 6_000L
