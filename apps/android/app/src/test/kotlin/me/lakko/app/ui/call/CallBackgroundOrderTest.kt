// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.ui.call

import me.lakko.app.calls.BackgroundSelection
import org.junit.Assert.assertEquals
import org.junit.Test
import uniffi.lakko_ffi_uniffi.BackgroundTile
import uniffi.lakko_ffi_uniffi.BackgroundTileKind

/**
 * The `Background` grid keeps its order while the Settings sheet is open
 * (docs/ux/call-backgrounds.md section 2.1, maintainer 2026-12-01). The host
 * JVM has no native core, so the core's order is stood in for by [coreLike]:
 * the three fixed tiles, the presets, the own photos, `+`, with a selected
 * picture moved to the fourth tile, as `backgroundPickerTiles` does.
 */
class CallBackgroundOrderTest {
    private val presets = listOf("dawn", "lake", "night")

    private fun coreLike(selected: BackgroundSelection, photos: List<String>): List<BackgroundTile> {
        val pictures = (presets.map { BackgroundTile(BackgroundTileKind.PRESET, it) } +
            photos.map { BackgroundTile(BackgroundTileKind.PHOTO, it) }).toMutableList()
        val first = when (selected) {
            is BackgroundSelection.Preset -> BackgroundTile(BackgroundTileKind.PRESET, selected.id)
            is BackgroundSelection.Photo -> BackgroundTile(BackgroundTileKind.PHOTO, selected.id)
            else -> null
        }
        if (first != null && pictures.remove(first)) pictures.add(0, first)
        return listOf(
            BackgroundTile(BackgroundTileKind.NONE, ""),
            BackgroundTile(BackgroundTileKind.BLUR, ""),
            BackgroundTile(BackgroundTileKind.STRONG_BLUR, ""),
        ) + pictures + BackgroundTile(BackgroundTileKind.ADD_PHOTO, "")
    }

    private fun open(openedWith: BackgroundSelection, photos: List<String>) =
        openSheetTiles(openedWith, photos, picturesAllowed = true, rule = ::coreLike)

    @Test
    fun pickingInTheOpenSheetDoesNotReorder() {
        val photos = listOf("p2", "p1")
        val before = open(BackgroundSelection.None, photos)
        // The sheet keeps passing its opening choice whatever is picked.
        assertEquals(before, open(BackgroundSelection.None, photos))
        // The next time it opens, the stored picture comes fourth.
        assertEquals(BackgroundTile(BackgroundTileKind.PHOTO, "p1"), open(BackgroundSelection.Photo("p1"), photos)[3])
        assertEquals(BackgroundTile(BackgroundTileKind.PRESET, "night"), open(BackgroundSelection.Preset("night"), photos)[3])
    }

    @Test
    fun photosAddedOrRemovedInTheOpenSheet() {
        val opened = BackgroundSelection.Preset("night")
        val before = open(opened, listOf("p2", "p1"))
        assertEquals(BackgroundTile(BackgroundTileKind.PRESET, "night"), before[3])
        val removed = open(opened, listOf("p1"))
        assertEquals(before.filter { it != BackgroundTile(BackgroundTileKind.PHOTO, "p2") }, removed)
        val newTile = BackgroundTile(BackgroundTileKind.PHOTO, "p3")
        val added = open(opened, listOf("p3", "p2", "p1"))
        assertEquals(before[3], added[3])
        assertEquals(newTile, added[added.indexOfLast { it.kind == BackgroundTileKind.PRESET } + 1])
        assertEquals(before, added.filter { it != newTile })
    }

    @Test
    fun withoutPicturesOnlyTheFixedTiles() {
        val tiles = openSheetTiles(BackgroundSelection.Preset("lake"), listOf("p1"), picturesAllowed = false, rule = ::coreLike)
        assertEquals(
            listOf(BackgroundTileKind.NONE, BackgroundTileKind.BLUR, BackgroundTileKind.STRONG_BLUR),
            tiles.map { it.kind },
        )
    }
}
