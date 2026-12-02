// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.ui.shell

import android.app.Activity
import android.content.pm.ActivityInfo
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * `docs/ux/navigation.md` section 9.1 — the one fact that decides the
 * layout: is the WINDOW wide. Width size class `MEDIUM` or `EXPANDED`
 * (600 dp and wider) and height size class not `COMPACT` (480 dp and
 * taller). The thresholds are the platform's window size classes, not
 * chosen here. Both axes count: a phone held sideways is `MEDIUM` wide but
 * `COMPACT` tall.
 *
 * The navigation and the call backgrounds (`call-backgrounds.md` 2.4) both
 * read this one value through [WindowLayout]; nothing else asks.
 */
internal fun isWideWindow(widthDp: Int, heightDp: Int): Boolean =
    widthDp >= WIDE_MIN_WIDTH_DP && heightDp >= WIDE_MIN_HEIGHT_DP

/** Width class `MEDIUM` starts here (Jetpack window size classes). */
internal const val WIDE_MIN_WIDTH_DP: Int = 600

/** Height class `MEDIUM` starts here (Jetpack window size classes). */
internal const val WIDE_MIN_HEIGHT_DP: Int = 480

/**
 * Section 9.5 — a phone screen: the shorter side of the DISPLAY the window
 * is on (its maximum window metrics, which grow when a foldable unfolds) is
 * under 600 dp. Orientation is about the device in the hand, so this reads
 * the screen, not the window.
 */
internal fun isPhoneScreen(displayShortSideDp: Int): Boolean = displayShortSideDp < PHONE_SHORT_SIDE_MAX_DP

/** The shorter side, in dp, from which a screen is not a phone. */
internal const val PHONE_SHORT_SIDE_MAX_DP: Int = 600

/**
 * Section 9.5 — the activity's requested orientation: a phone screen is
 * portrait only except while a call screen is up (the call screen keeps its
 * own rule, which locks nothing); a tablet or an unfolded foldable turns
 * freely.
 */
internal fun requestedOrientationFor(phoneScreen: Boolean, callScreenShown: Boolean): Int =
    if (phoneScreen && !callScreenShown) {
        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    } else {
        ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

/**
 * The process-wide answer to "is the window wide", kept current by the
 * activity on every configuration change (a fold, a resize, a rotation).
 * Readers that live outside Compose (the camera background holder) read
 * [wide]; screens read [rememberWideWindow].
 */
internal object WindowLayout {
    private val wideFlow = MutableStateFlow(false)
    private val callScreens = MutableStateFlow(0)

    /** `true` while the activity's window is wide ([isWideWindow]). */
    val wide: StateFlow<Boolean> = wideFlow.asStateFlow()

    /** How many call screens are up; a phone turns while one is. */
    val callScreensShown: StateFlow<Int> = callScreens.asStateFlow()

    /** Reads the activity's current window and publishes whether it is wide. */
    fun update(activity: Activity): Boolean {
        val wideNow = try {
            val (w, h) = currentWindowSizeDp(activity)
            isWideWindow(w, h)
        } catch (_: Throwable) {
            false
        }
        wideFlow.value = wideNow
        return wideNow
    }

    /** For tests: set the value directly. */
    fun setWideForTest(wide: Boolean) {
        wideFlow.value = wide
    }

    /** Whether [activity]'s display is a phone screen ([isPhoneScreen]);
     *  a display that cannot be read counts as a phone. */
    fun phoneScreen(activity: Activity): Boolean = try {
        isPhoneScreen(displayShortSideDp(activity))
    } catch (_: Throwable) {
        true
    }

    fun callScreenShown() {
        callScreens.update { it + 1 }
    }

    fun callScreenGone() {
        callScreens.update { (it - 1).coerceAtLeast(0) }
    }

    private fun currentWindowSizeDp(activity: Activity): Pair<Int, Int> {
        val density = activity.resources.displayMetrics.density
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = activity.windowManager.currentWindowMetrics.bounds
            Pair((bounds.width() / density).toInt(), (bounds.height() / density).toInt())
        } else {
            val config = activity.resources.configuration
            Pair(config.screenWidthDp, config.screenHeightDp)
        }
    }

    private fun displayShortSideDp(activity: Activity): Int {
        val density = activity.resources.displayMetrics.density
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = activity.windowManager.maximumWindowMetrics.bounds
            (minOf(bounds.width(), bounds.height()) / density).toInt()
        } else {
            val metrics = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            activity.windowManager.defaultDisplay.getRealMetrics(metrics)
            (minOf(metrics.widthPixels, metrics.heightPixels) / density).toInt()
        }
    }
}

/**
 * Whether this window is wide, recomputed on every configuration change
 * (the activity handles size changes itself, so this is where a fold or a
 * resize arrives in Compose) and published to [WindowLayout.wide].
 */
@Composable
internal fun rememberWideWindow(): Boolean {
    val configuration = LocalConfiguration.current
    val activity = LocalContext.current.findActivity()
    // Keyed on the configuration object: a new one arrives on every change.
    val wide = remember(configuration, configuration.screenWidthDp, configuration.screenHeightDp) {
        if (activity != null) {
            WindowLayout.update(activity)
        } else {
            isWideWindow(configuration.screenWidthDp, configuration.screenHeightDp)
        }
    }
    return wide
}

/**
 * Marks a call screen as up while it is composed, so a phone may turn
 * (section 9.5: the call screen keeps its own rule).
 */
@Composable
internal fun CallScreenOrientationMarker() {
    androidx.compose.runtime.DisposableEffect(Unit) {
        WindowLayout.callScreenShown()
        onDispose { WindowLayout.callScreenGone() }
    }
}

/**
 * The id of the navigation entry that is the first item of the wide
 * content column (it covers nothing: the list is beside it), or `null` in
 * a narrow window. A screen drawn for that entry shows no back icon
 * (`conversation-info.md` 3.1, `navigation.md` 9.2).
 */
internal val LocalContentColumnRootEntryId = compositionLocalOf<String?> { null }

/** `true` under a "‹ Section" control drawn above the screen
 *  (`docs/ux/settings.md` section 7): that control is its back, so its own
 *  back icon is not drawn. */
internal val LocalScreenBackReplaced = compositionLocalOf { false }

/** Whether this screen shows its back icon: everywhere except as the first
 *  item of the wide content column, and under a "‹ Section" control. */
@Composable
internal fun showsBackIcon(): Boolean {
    if (LocalScreenBackReplaced.current) return false
    val rootId = LocalContentColumnRootEntryId.current ?: return true
    val entry = androidx.lifecycle.compose.LocalLifecycleOwner.current as? androidx.navigation.NavBackStackEntry
    return entry?.id != rootId
}

private tailrec fun android.content.Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is android.content.ContextWrapper -> baseContext.findActivity()
    else -> null
}
