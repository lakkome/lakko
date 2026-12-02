// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.calls

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

/**
 * The twelve picture presets of the camera background
 * (`docs/ux/call-backgrounds.md` section 5, ADR-0089 amendment of
 * 2026-12-01).
 *
 * The pictures ship in the app's assets under [ASSET_DIR]: the repository's
 * `assets/call-backgrounds/` copied in at build time by the `app` module's
 * `copyCallBackgrounds` task, so the files are kept once in git for every
 * client. `<id>.jpg` is what is drawn behind the person (exactly like an
 * own photo); `<id>-thumb.jpg` is the picker tile.
 *
 * The ids and their order are the core's (`backgroundPresetIds`); this
 * client writes none of them down.
 */
internal object BackgroundPresets {
    private const val TAG = "BackgroundPresets"

    /** The folder inside the app's assets. */
    const val ASSET_DIR = "call-backgrounds"

    @Volatile private var known: List<String>? = null

    /** The preset ids in picker order; empty when the core cannot be asked. */
    fun ids(): List<String> = known ?: try {
        uniffi.lakko_ffi_uniffi.backgroundPresetIds().also { known = it }
    } catch (_: Throwable) {
        emptyList()
    }

    /** The asset path of preset [id]'s picture, or `null` when [id] is not
     *  one of [presetIds]: no other text ever names an asset. */
    fun picturePath(id: String, presetIds: List<String> = ids()): String? =
        if (id in presetIds) "$ASSET_DIR/$id.jpg" else null

    /** The asset path of preset [id]'s tile picture; `null` as [picturePath]. */
    fun thumbnailPath(id: String, presetIds: List<String> = ids()): String? =
        if (id in presetIds) "$ASSET_DIR/$id-thumb.jpg" else null

    /** Preset [id]'s picture decoded for drawing; `null` when it cannot be. */
    fun decodePicture(context: Context, id: String): Bitmap? =
        picturePath(id)?.let { decodeAsset(context, it) }

    private val thumbnails = ConcurrentHashMap<String, Bitmap>()

    /** Preset [id]'s tile picture, decoded once per process (twelve small
     *  pictures, kept). */
    fun thumbnail(context: Context, id: String): Bitmap? {
        thumbnails[id]?.let { return it }
        val path = thumbnailPath(id) ?: return null
        val bitmap = decodeAsset(context, path) ?: return null
        thumbnails[id] = bitmap
        return bitmap
    }

    private fun decodeAsset(context: Context, path: String): Bitmap? = try {
        context.applicationContext.assets.open(path).use { BitmapFactory.decodeStream(it) }
    } catch (cause: Throwable) {
        Log.w(TAG, "a preset picture could not be read: ${cause.javaClass.simpleName}")
        null
    }
}
