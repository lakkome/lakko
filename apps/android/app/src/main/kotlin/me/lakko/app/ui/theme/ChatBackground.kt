// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.ui.theme

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * `docs/ux/settings.md` section 7.2 — the chat background: None, six
 * built-ins drawn by code, or the person's own photo. Kept on this device
 * only, per account, like the theme.
 */
public enum class ChatBackgroundChoice(public val id: String, public val labelKey: String) {
    NONE("none", "settings.appearance.background.none"),
    DOTS("dots", "settings.appearance.background.dots"),
    WAVES("waves", "settings.appearance.background.waves"),
    GRID("grid", "settings.appearance.background.grid"),
    DAWN("dawn", "settings.appearance.background.dawn"),
    DUSK("dusk", "settings.appearance.background.dusk"),
    SEA("sea", "settings.appearance.background.sea"),
    PHOTO("photo", "settings.appearance.background.photo"),
    ;

    public companion object {
        public fun of(id: String?): ChatBackgroundChoice = entries.firstOrNull { it.id == id } ?: NONE

        /** The built-ins, in the order of the tiles. */
        public val BUILT_IN: List<ChatBackgroundChoice> = listOf(NONE, DOTS, WAVES, GRID, DAWN, DUSK, SEA)
    }
}

/**
 * The six built-ins, in ONE place. Values copied from the web client
 * (`apps/web/src/chat/chat-background.ts`) so every platform draws the same
 * backgrounds; chosen, not measured. Sizes are dp (= CSS px).
 */
public object ChatBackgroundSpec {
    /** The plain chat colour under the patterns (the theme tokens). */
    public val BASE_LIGHT: Color = Color(0xFFF6F7FB)
    public val BASE_DARK: Color = Color(0xFF0F1220)

    /** Dots: an 18x18 tile, one dot of radius 1.6 at its centre. */
    public const val DOTS_TILE: Float = 18f
    public const val DOTS_RADIUS: Float = 1.6f
    public val DOTS_LIGHT: Color = Color(55, 48, 163).copy(alpha = 0.10f)
    public val DOTS_DARK: Color = Color(165, 180, 252).copy(alpha = 0.10f)

    /** Waves: a 48x24 tile, path M0 12 Q12 4 24 12 T48 12, stroke 1.5. */
    public const val WAVES_TILE_W: Float = 48f
    public const val WAVES_TILE_H: Float = 24f
    public const val WAVES_STROKE: Float = 1.5f
    public val WAVES_LIGHT: Color = Color(55, 48, 163).copy(alpha = 0.08f)
    public val WAVES_DARK: Color = Color(165, 180, 252).copy(alpha = 0.09f)

    /** Grid: a 24x24 tile, one vertical and one horizontal line of width 1. */
    public const val GRID_TILE: Float = 24f
    public val GRID_LIGHT: Color = Color(55, 48, 163).copy(alpha = 0.07f)
    public val GRID_DARK: Color = Color(165, 180, 252).copy(alpha = 0.08f)

    /** Gradients, CSS 160deg (down and a little to the right). */
    public const val GRADIENT_DEG: Float = 160f
    public val DAWN_LIGHT: List<Pair<Float, Color>> =
        listOf(0f to Color(0xFFFDE8DC), 0.55f to Color(0xFFF4E9FB), 1f to Color(0xFFE3E9FF))
    public val DAWN_DARK: List<Pair<Float, Color>> =
        listOf(0f to Color(0xFF2E1D27), 0.55f to Color(0xFF251D38), 1f to Color(0xFF161B33))
    public val DUSK_LIGHT: List<Pair<Float, Color>> = listOf(0f to Color(0xFFECE6FF), 1f to Color(0xFFFFE0EC))
    public val DUSK_DARK: List<Pair<Float, Color>> = listOf(0f to Color(0xFF1F1836), 1f to Color(0xFF331A2C))
    public val SEA_LIGHT: List<Pair<Float, Color>> = listOf(0f to Color(0xFFE0F5F7), 1f to Color(0xFFE3ECFF))
    public val SEA_DARK: List<Pair<Float, Color>> = listOf(0f to Color(0xFF0D2830), 1f to Color(0xFF111D3A))

    /** The photo: a light scrim in the light theme, a dark one in the dark theme. */
    public val PHOTO_LIGHT_SCRIM: Color = Color.White.copy(alpha = 0.35f)
    public val PHOTO_DARK_SCRIM: Color = Color.Black.copy(alpha = 0.45f)
    public const val PHOTO_LONG_SIDE: Int = 2048
    public const val PHOTO_JPEG_QUALITY: Int = 85
}

/** The choice and, for a photo, the photo itself. */
public data class ChatBackgroundState(
    val choice: ChatBackgroundChoice = ChatBackgroundChoice.NONE,
    val photo: ImageBitmap? = null,
)

/**
 * The per-account store: the choice and the photo, sealed under the feed's
 * Keystore-resident key behind the account store gate
 * ([me.lakko.app.feed.FeedSealedStore]); never uploaded. Deleted by Forget
 * device / account wipe ([deleteAccount]).
 */
public object ChatBackgroundStore {
    private const val DIR = "chat-background"
    private const val TAG = "ChatBackground"
    private val mutable = MutableStateFlow(ChatBackgroundState())
    public val state: StateFlow<ChatBackgroundState> = mutable.asStateFlow()

    @Volatile private var account: String? = null

    /** Load the account's choice (the session root calls it). */
    public suspend fun bind(context: Context, accountIdB64: String) {
        account = accountIdB64
        val loaded = withContext(Dispatchers.IO) { load(context, accountIdB64) }
        if (account == accountIdB64) mutable.value = loaded
    }

    private fun load(context: Context, accountIdB64: String): ChatBackgroundState {
        val text = me.lakko.app.feed.FeedSealedStore.read(context, DIR, accountIdB64) ?: return ChatBackgroundState()
        return try {
            val o = JSONObject(text)
            val choice = ChatBackgroundChoice.of(o.optString("choice"))
            val photo = o.optString("photo").takeIf { it.isNotEmpty() }?.let { b64 ->
                val bytes = java.util.Base64.getDecoder().decode(b64)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            }
            if (choice == ChatBackgroundChoice.PHOTO && photo == null) {
                ChatBackgroundState()
            } else {
                ChatBackgroundState(choice, photo)
            }
        } catch (cause: Exception) {
            android.util.Log.w(TAG, "stored background unreadable (${cause.javaClass.simpleName})")
            ChatBackgroundState()
        }
    }

    private fun save(context: Context, choice: ChatBackgroundChoice, photoJpeg: ByteArray?): Boolean {
        val acct = account ?: return false
        val o = JSONObject().put("choice", choice.id)
        if (photoJpeg != null) o.put("photo", java.util.Base64.getEncoder().encodeToString(photoJpeg))
        return me.lakko.app.feed.FeedSealedStore.write(context, DIR, acct, o.toString())
    }

    /** Choose a built-in. A held photo is dropped. */
    public suspend fun choose(context: Context, choice: ChatBackgroundChoice) {
        require(choice != ChatBackgroundChoice.PHOTO)
        mutable.value = ChatBackgroundState(choice)
        withContext(Dispatchers.IO) { save(context, choice, null) }
    }

    /**
     * Take the photo at [uri]: scaled down on the device to a long side of
     * [ChatBackgroundSpec.PHOTO_LONG_SIDE], JPEG. `false` when it could not be
     * read or stored; nothing changes then.
     */
    public suspend fun setPhoto(context: Context, uri: Uri): Boolean = withContext(Dispatchers.IO) {
        try {
            val jpeg = downscale(context, uri) ?: run {
                android.util.Log.w(TAG, "photo not taken (unreadable)")
                return@withContext false
            }
            val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return@withContext false
            if (!save(context, ChatBackgroundChoice.PHOTO, jpeg)) {
                android.util.Log.w(TAG, "photo not taken (not stored)")
                return@withContext false
            }
            mutable.value = ChatBackgroundState(ChatBackgroundChoice.PHOTO, bitmap.asImageBitmap())
            true
        } catch (cause: Exception) {
            android.util.Log.w(TAG, "photo not taken (${cause.javaClass.simpleName})")
            false
        } catch (cause: OutOfMemoryError) {
            android.util.Log.w(TAG, "photo not taken (out of memory)")
            false
        }
    }

    /** "Remove photo": back to None. */
    public suspend fun removePhoto(context: Context) {
        choose(context, ChatBackgroundChoice.NONE)
    }

    /** Forget device / account wipe. */
    public fun deleteAccount(context: Context, accountIdB64: String) {
        me.lakko.app.feed.FeedSealedStore.delete(context, DIR, accountIdB64)
        if (account == accountIdB64) {
            account = null
            mutable.value = ChatBackgroundState()
        }
    }

    private fun downscale(context: Context, uri: Uri): ByteArray? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsStream = resolver.openInputStream(uri) ?: return null
        boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) }
        val longSide = maxOf(bounds.outWidth, bounds.outHeight)
        if (longSide <= 0) return null
        var sample = 1
        while (longSide / (sample * 2) >= ChatBackgroundSpec.PHOTO_LONG_SIDE) sample *= 2
        val decoded = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null
        val scale = ChatBackgroundSpec.PHOTO_LONG_SIDE.toFloat() / maxOf(decoded.width, decoded.height)
        val scaled = if (scale < 1f) {
            Bitmap.createScaledBitmap(decoded, (decoded.width * scale).toInt(), (decoded.height * scale).toInt(), true)
        } else {
            decoded
        }
        return ByteArrayOutputStream().use { out ->
            scaled.compress(Bitmap.CompressFormat.JPEG, ChatBackgroundSpec.PHOTO_JPEG_QUALITY, out)
            out.toByteArray()
        }
    }
}

/**
 * The CSS linear-gradient line for [deg] over [w] x [h]: start and end
 * points (0deg = towards the top, clockwise).
 */
internal fun cssGradientLine(deg: Float, w: Float, h: Float): Pair<Offset, Offset> {
    val rad = Math.toRadians(deg.toDouble())
    val dx = kotlin.math.sin(rad).toFloat()
    val dy = (-kotlin.math.cos(rad)).toFloat()
    val len = kotlin.math.abs(w * dx) + kotlin.math.abs(h * dy)
    val c = Offset(w / 2f, h / 2f)
    return Offset(c.x - dx * len / 2f, c.y - dy * len / 2f) to Offset(c.x + dx * len / 2f, c.y + dy * len / 2f)
}

private fun DrawScope.drawBuiltIn(choice: ChatBackgroundChoice, dark: Boolean) {
    val s = ChatBackgroundSpec
    val px = 1.dp.toPx()
    fun stops(light: List<Pair<Float, Color>>, darkStops: List<Pair<Float, Color>>) {
        val (start, end) = cssGradientLine(s.GRADIENT_DEG, size.width, size.height)
        drawRect(Brush.linearGradient(*(if (dark) darkStops else light).toTypedArray(), start = start, end = end))
    }
    when (choice) {
        ChatBackgroundChoice.NONE, ChatBackgroundChoice.PHOTO -> Unit
        ChatBackgroundChoice.DOTS -> {
            drawRect(if (dark) s.BASE_DARK else s.BASE_LIGHT)
            val tile = s.DOTS_TILE * px
            val color = if (dark) s.DOTS_DARK else s.DOTS_LIGHT
            var y = tile / 2f
            while (y < size.height + tile) {
                var x = tile / 2f
                while (x < size.width + tile) {
                    drawCircle(color, radius = s.DOTS_RADIUS * px, center = Offset(x, y))
                    x += tile
                }
                y += tile
            }
        }
        ChatBackgroundChoice.WAVES -> {
            drawRect(if (dark) s.BASE_DARK else s.BASE_LIGHT)
            val w = s.WAVES_TILE_W * px
            val h = s.WAVES_TILE_H * px
            val color = if (dark) s.WAVES_DARK else s.WAVES_LIGHT
            var y = 0f
            while (y < size.height) {
                val path = Path()
                var x = 0f
                path.moveTo(0f, y + 12 * px)
                while (x < size.width + w) {
                    // Q12 4 24 12 then the smooth T48 12 (control mirrored to 36 20).
                    path.quadraticTo(x + 12 * px, y + 4 * px, x + 24 * px, y + 12 * px)
                    path.quadraticTo(x + 36 * px, y + 20 * px, x + 48 * px, y + 12 * px)
                    x += w
                }
                drawPath(path, color, style = Stroke(width = s.WAVES_STROKE * px))
                y += h
            }
        }
        ChatBackgroundChoice.GRID -> {
            drawRect(if (dark) s.BASE_DARK else s.BASE_LIGHT)
            val tile = s.GRID_TILE * px
            val color = if (dark) s.GRID_DARK else s.GRID_LIGHT
            var x = tile
            while (x < size.width) {
                drawLine(color, Offset(x, 0f), Offset(x, size.height), strokeWidth = px)
                x += tile
            }
            var y = tile
            while (y < size.height) {
                drawLine(color, Offset(0f, y), Offset(size.width, y), strokeWidth = px)
                y += tile
            }
        }
        ChatBackgroundChoice.DAWN -> stops(s.DAWN_LIGHT, s.DAWN_DARK)
        ChatBackgroundChoice.DUSK -> stops(s.DUSK_LIGHT, s.DUSK_DARK)
        ChatBackgroundChoice.SEA -> stops(s.SEA_LIGHT, s.SEA_DARK)
    }
}

/** [photo] drawn to cover the area, centred (CSS `cover`), with the theme's scrim over it. */
private fun DrawScope.drawPhoto(photo: ImageBitmap, dark: Boolean) {
    val iw = photo.width.toFloat()
    val ih = photo.height.toFloat()
    if (iw <= 0f || ih <= 0f || size.width <= 0f || size.height <= 0f) return
    val scale = maxOf(size.width / iw, size.height / ih)
    val sw = (size.width / scale).coerceAtMost(iw)
    val sh = (size.height / scale).coerceAtMost(ih)
    drawImage(
        photo,
        srcOffset = androidx.compose.ui.unit.IntOffset(((iw - sw) / 2f).toInt(), ((ih - sh) / 2f).toInt()),
        srcSize = androidx.compose.ui.unit.IntSize(sw.toInt().coerceAtLeast(1), sh.toInt().coerceAtLeast(1)),
        dstSize = androidx.compose.ui.unit.IntSize(size.width.toInt(), size.height.toInt()),
    )
    drawRect(if (dark) ChatBackgroundSpec.PHOTO_DARK_SCRIM else ChatBackgroundSpec.PHOTO_LIGHT_SCRIM)
}

/** Draw [choice] (or [photo]) behind the content of this modifier. */
public fun Modifier.chatBackground(choice: ChatBackgroundChoice, photo: ImageBitmap?, dark: Boolean): Modifier =
    if (choice == ChatBackgroundChoice.NONE) {
        this
    } else {
        this.drawBehind {
            if (choice == ChatBackgroundChoice.PHOTO) {
                photo?.let { drawPhoto(it, dark) }
            } else {
                drawBuiltIn(choice, dark)
            }
        }
    }

/**
 * The message area of a conversation (chat, group, channel): the person's
 * chat background behind it, nothing for None. Put it before any padding so
 * it covers the whole area.
 */
@Composable
public fun Modifier.conversationBackground(): Modifier {
    val state by ChatBackgroundStore.state.collectAsStateWithLifecycle()
    return chatBackground(state.choice, state.photo, isLakkoDark())
}
