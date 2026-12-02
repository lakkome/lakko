// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.ui.shell

/**
 * `docs/ux/navigation.md` section 9.3 — one navigation state, two drawings.
 *
 * The state is the navigation back stack (the routes from the start
 * destination to the top). This file decides, from that one state and
 * whether the window is wide, what the shell draws: the rail or the tab
 * bar, which list goes in the list column, and what the content column
 * shows when nothing is open. A change of width changes only the drawing:
 * the same stack, so nothing opens, closes or reloads.
 *
 * Pure, so it is tested on the host.
 */
internal data class ShellState(
    /** The selected destination: the last top-level route in the stack. */
    val tab: String?,
    /** The route pattern of the screen on top. */
    val top: String?,
    /** The top screen is the selected destination itself (nothing open). */
    val topIsTabRoot: Boolean,
    /** The id of the entry directly above the tab root (the open item), or `null`. */
    val openItemEntryId: String?,
    /** The concrete route of that open item (arguments filled in), or `null`. */
    val openItemRoute: String?,
    /** The top screen is a full-window screen (a landing page). */
    val fullWindow: Boolean,
)

/** What the shell draws for a [ShellState] at a width. */
internal data class ShellDrawing(
    /** The nav rail (wide). */
    val rail: Boolean,
    /** The bottom tab bar (narrow, on a destination's own screen). */
    val bottomBar: Boolean,
    /** The destination whose list is drawn in the list column, or `null`. */
    val listColumn: String?,
    /** The tab root draws its list inside the navigation host (narrow). */
    val listInHost: Boolean,
    /** What the tab root draws in the content column when nothing is open (wide). */
    val filler: RootFiller?,
    /** The entry drawn first in the content column, which shows no back icon. */
    val contentColumnRootEntryId: String?,
)

/** What the wide content column shows when the destination has nothing open. */
internal enum class RootFiller {
    /** Chats: the hint `chats.empty.select`. */
    SELECT_CHAT,

    /** Contacts: the empty page surface, no text. */
    EMPTY,

    /** Settings: Profile, no section row selected. */
    PROFILE,
}

/** One entry of the stack as the shell sees it. */
internal data class ShellEntry(val id: String, val route: String?, val concreteRoute: String?)

internal fun shellState(
    stack: List<ShellEntry>,
    topLevel: Set<String>,
    fullWindowRoutes: Set<String>,
): ShellState {
    val routed = stack.filter { it.route != null }
    val rootIndex = routed.indexOfLast { it.route in topLevel }
    val tab = routed.getOrNull(rootIndex)?.route
    val top = routed.lastOrNull()
    val open = if (rootIndex >= 0) routed.getOrNull(rootIndex + 1) else null
    return ShellState(
        tab = tab,
        top = top?.route,
        topIsTabRoot = top != null && rootIndex == routed.lastIndex,
        openItemEntryId = open?.id,
        openItemRoute = open?.concreteRoute,
        fullWindow = top?.route in fullWindowRoutes,
    )
}

/**
 * The drawing of [state]. [listTabs] maps a destination with a list column
 * to its filler (Chats, Contacts, Settings); the others (Feed, Calls) are
 * one pane in both layouts.
 */
internal fun shellDrawing(state: ShellState, wide: Boolean, listTabs: Map<String, RootFiller>): ShellDrawing {
    val hasList = state.tab != null && state.tab in listTabs
    return if (wide && !state.fullWindow) {
        ShellDrawing(
            rail = true,
            bottomBar = false,
            listColumn = if (hasList) state.tab else null,
            listInHost = false,
            filler = if (hasList && state.topIsTabRoot) listTabs[state.tab] else null,
            contentColumnRootEntryId = if (hasList) state.openItemEntryId else null,
        )
    } else {
        ShellDrawing(
            rail = false,
            bottomBar = state.topIsTabRoot && !state.fullWindow,
            listColumn = null,
            listInHost = hasList,
            filler = null,
            contentColumnRootEntryId = null,
        )
    }
}

/** The concrete route of an entry: its pattern with `{name}` replaced by
 *  the argument values ([args] returns `null` for an absent one). */
internal fun concreteRoute(pattern: String?, args: (String) -> String?): String? {
    if (pattern == null) return null
    return Regex("\\{([^}]+)\\}").replace(pattern) { m -> args(m.groupValues[1]).orEmpty() }
}

/** The id the open item names in the conversation list (a chat's group id,
 *  a channel's id), or `null` when the open item is not a conversation. */
internal fun selectedConversationId(openItemRoute: String?): String? {
    val r = openItemRoute ?: return null
    return when {
        r.startsWith("chat/") -> r.removePrefix("chat/").substringBefore('/').substringBefore('?')
        r.startsWith("channel/") -> r.removePrefix("channel/").substringBefore('/').substringBefore('?')
        r.startsWith("invited/") -> r.removePrefix("invited/").substringBefore('/')
        else -> null
    }.takeIf { !it.isNullOrEmpty() }
}

/**
 * The column widths of the wide layout (section 9.2). The rule is the
 * core's `split_list_width`, so iOS and Android cannot round differently;
 * if the core cannot be reached the list keeps its maximum.
 */
internal fun splitListWidthDp(windowWidthDp: Int, settings: Boolean): Int = try {
    val max = if (settings) uniffi.lakko_ffi_uniffi.splitSettingsMaxWidth() else uniffi.lakko_ffi_uniffi.splitListMaxWidth()
    uniffi.lakko_ffi_uniffi.splitListWidth(windowWidthDp.coerceAtLeast(0).toUInt(), max).toInt()
} catch (_: Throwable) {
    if (settings) 280 else 340
}

/** The rail's width (section 9.2); the core's number. */
internal fun splitRailWidthDp(): Int = try {
    uniffi.lakko_ffi_uniffi.splitRailWidth().toInt()
} catch (_: Throwable) {
    72
}
