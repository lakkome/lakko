// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.ui.chat

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import me.lakko.app.calls.quietOffer
import me.lakko.app.channels.ChannelsUiState
import me.lakko.app.channels.asPublicChannel
import me.lakko.app.channels.withChannelFlags
import me.lakko.app.chat.ChatFolder
import me.lakko.app.chat.ChatMessage
import me.lakko.app.chat.FolderActions
import me.lakko.app.chat.FolderLimits
import me.lakko.app.chat.folderRows
import me.lakko.app.chat.membershipToggle
import me.lakko.app.chat.membershipToggleBlocked
import me.lakko.app.chat.rowsMatching
import me.lakko.app.chat.searchFoundNoRow
import me.lakko.app.chat.selectedTabIndex
import me.lakko.app.chat.toAttachmentRef
import me.lakko.app.chat.ChatRepository
import me.lakko.app.chat.ChatThread
import me.lakko.app.chat.ConversationListRow
import me.lakko.app.chat.ConversationRowKind
import me.lakko.app.chat.Direction
import me.lakko.app.chat.conversationRowMatchesQuery
import me.lakko.app.chat.orderConversationRows
import me.lakko.app.chat.showsEmptyConversationState
import me.lakko.app.chat.toRowKind
import me.lakko.app.devices.sync.DeviceGroupSyncRepository
import me.lakko.app.devices.sync.FlagsState
import me.lakko.app.devices.sync.ReadCursorState
import me.lakko.app.l10n.LocalStrings
import me.lakko.app.l10n.Localization
import me.lakko.app.l10n.Strings
import me.lakko.app.l10n.UiText
import me.lakko.app.l10n.t
import me.lakko.app.l10n.text
import me.lakko.app.profile.ProfileDirectory
import me.lakko.app.ui.channels.channelRowModel
import me.lakko.app.ui.components.LakkoAvatar
import uniffi.lakko_ffi_uniffi.FolderView
import java.time.ZoneId
import java.util.Locale
import me.lakko.app.R
import me.lakko.app.ui.components.LkIcon
import me.lakko.app.ui.components.LkIconSize

/**
 * Every conversation in one list: one-to-one chats, groups and channels.
 *
 * `docs/ux/navigation.md` section 2. It used to be one screen per container,
 * rendered twice with a `kind` prop and a third time as Channels, and the
 * newest thing that happened to you was in one of them and you had to remember
 * which. The prop is GONE rather than defaulted: a list sorted by WHEN cannot
 * be filtered by kind and still be that list.
 *
 * The order is the shared rule in `crates/lakko-ui-rules`, reached through
 * [orderConversationRows] — one copy behind three clients, because three
 * hand-written translations of one paragraph drift and the drift is only found
 * when someone notices the clients disagreeing.
 *
 * Receiving is automatic (the app-level long poll in `MainActivity`), so there
 * is no Refresh button; pull-to-refresh runs the same poll once. Row actions
 * live behind a swipe (pin to the right, archive to the left) and a long-press
 * menu, never as permanent buttons in the row.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
public fun ChatListScreen(
    repository: ChatRepository,
    onOpenThread: (groupIdHex: String) -> Unit,
    /** A channel row opens the channel, not a chat — the one thing the row's
     *  kind is carried for. */
    onOpenChannel: (channelId: String) -> Unit,
    /** The three items of the create menu, `docs/ux/navigation.md` section 3. */
    onNewChat: () -> Unit,
    onCreateGroup: () -> Unit,
    onCreateChannel: () -> Unit,
    /** A looked-up channel handle: its subscribe page. */
    onSubscribeToChannel: (channelId: String, handle: String) -> Unit,
    /** ADR-0087 section 5.1 — the card's Subscribe: subscribe at once and
     *  open the channel under [name]. */
    onSubscribeChannelPressed: (channelId: String, handle: String, name: String) -> Unit =
        { id, handle, _ -> onSubscribeToChannel(id, handle) },
    modifier: Modifier = Modifier,
    channels: ChannelsUiState? = null,
    deviceGroupSync: DeviceGroupSyncRepository? = null,
    /**
     * The process-wide 1x1 call host ([me.lakko.app.calls.AppCallHost.instance]),
     * or `null`.
     *
     * `docs/ux/calls.md` section 2.1.1 — a call in a MUTED conversation makes no
     * sound and never takes the screen over, so this list is one of the two
     * places it is offered instead: the ringing chat's own row carries Accept and
     * Decline. The host is the one source of what is ringing; this screen reads
     * its slot and adds no state of its own.
     */
    callHost: me.lakko.app.calls.OneToOneCallHost<*>? = null,
    /** `docs/ux/chat-folders.md` 2.2 — the folder editor for one folder. */
    onEditFolder: (folderIdHex: String) -> Unit = {},
    /** UX spec 5 — "New folder..." from a row: the editor with that chat
     *  already added (`null` for an empty editor). */
    onNewFolder: (firstRow: ConversationListRow?) -> Unit = {},
    /** UX spec 2.2 — Settings > Chat folders ("Edit folders", "Reorder folders"). */
    onOpenFolderSettings: () -> Unit = {},
    /** docs/ux/saved-messages-and-file-lifetime.md section 3 — Saved, from
     *  this screen's menu. `null` hides the entry (tests, previews). */
    onOpenSaved: (() -> Unit)? = null,
    /**
     * `docs/ux/who-can-find-me.md` section 6.1 — people in the search field:
     * the people this device knows as the person types, and what the network
     * finds on its own from 3 characters (username, name, contacts of
     * contacts, and the channel namespace). `null` keeps the plain lookup row
     * (tests, previews).
     */
    peopleSearch: me.lakko.app.search.PeopleSearchService? = null,
    /** A contact row of the people results: open their chat. */
    onOpenContact: (keyB64: String) -> Unit = {},
    /** ADR-0079 section 4 — the people added through their invite link whose
     *  app has not answered yet, listed in All chats at once. */
    invited: List<me.lakko.app.contacts.PendingContact> = emptyList(),
    onOpenPendingChat: (accountIdHex: String) -> Unit = {},
    /** `docs/ux/identity-recovery.md` 7.2 — what the list says after a restore. */
    restoredChats: me.lakko.app.backup.RestoredChatsHint = me.lakko.app.backup.RestoredChatsHint.NONE,
    onOpenContacts: () -> Unit = {},
    /** ADR-0099 section 4 - the row at the top of the list while the account
     *  is suspended opens the suspended screen again. */
    onShowSuspension: () -> Unit = {},
) {
    val state by repository.state.collectAsStateWithLifecycle()
    // ADR-0099 section 4 - read-only while the account is suspended.
    val suspendedReadOnly by me.lakko.app.auth.SuspensionGate.readOnly.collectAsStateWithLifecycle()
    // ADR-0087 section 5 — public groups and channels in search.
    // The groups and channels this device is in, read as snapshot state so a
    // card or a result row says Open as soon as a join lands.
    val memberIds = remember { mutableStateOf<Set<String>>(emptySet()) }
    val readKeyContext = LocalContext.current.applicationContext
    val conversationSearch = remember(repository) {
        object : ConversationSearchPort {
            override suspend fun search(query: String) = repository.searchPublicConversations(query)
            override suspend fun requestToJoin(found: me.lakko.app.chat.FoundConversation) =
                repository.requestToJoinPublicGroup(found)
            override fun isMember(idHex: String): Boolean =
                idHex.lowercase() in memberIds.value || repository.holdsGroup(idHex)
            override fun open(found: me.lakko.app.chat.FoundConversation) {
                val hex = found.id.joinToString("") { "%02x".format(it) }
                if (found.kind == uniffi.lakko_ffi_uniffi.FfiHandleRecordKind.GROUP) {
                    onOpenThread(hex)
                } else {
                    onSubscribeToChannel(hex, found.handle)
                }
            }
            override fun subscribe(found: me.lakko.app.chat.FoundConversation) {
                // ADR-0087 section 6 — a public channel's record carries its
                // read key: kept, so the posts open at once under its public
                // seeds with no publisher involved. The same Subscribe as a
                // Discover card's.
                me.lakko.app.channels.subscribePublicChannel(
                    found.asPublicChannel(),
                    channels?.boundAccount,
                    keepReadKey = { acct, hex, key ->
                        me.lakko.app.channels.ChannelReadKeys.put(readKeyContext, acct, hex, key)
                    },
                    open = onSubscribeChannelPressed,
                )
            }
        }
    }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val knownChannels = channels?.channels?.collectAsStateWithLifecycle()?.value.orEmpty()
    val knownChannelName: (String) -> String? = { id ->
        knownChannels.firstOrNull { it.id.equals(id, ignoreCase = true) }
            ?.let { it.sharedName.ifEmpty { it.localName } }
    }
    val flagsState = deviceGroupSync?.flags?.collectAsStateWithLifecycle()
    val flagsMap: Map<String, FlagsState> = flagsState?.value ?: emptyMap()
    var refreshing by remember { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    // navigation.md 9.4 — kept across a width change (the list may move).
    var createMenuOpen by rememberSaveable { mutableStateOf(false) }
    // docs/ux/who-can-find-me.md section 6.1 — the field asks the network on
    // its own (3 characters, 500 ms after the last keystroke).
    val peopleSession = remember(peopleSearch, scope) { peopleSearch?.session(scope) }
    LaunchedEffect(query, peopleSession) { peopleSession?.onQuery(query) }

    // docs/ux/calls.md section 2.1.1 — the muted conversation whose call is
    // ringing right now, or `null`. Read straight from the one call slot: this
    // screen keeps no call state, starts no timer and counts nothing down. The
    // offer disappears on its own when the window runs out, because the host
    // ends the call it belongs to and clears the slot.
    // Both fallbacks are hoisted rather than written inline behind the `?:`, so
    // the `remember`s are reached on every composition: a slot that only exists
    // while nothing is ringing changes the composition's shape the moment a call
    // arrives.
    val noCall = remember { MutableStateFlow<me.lakko.app.calls.OneToOneCall<*>?>(null) }
    val noCallState = remember {
        MutableStateFlow(me.lakko.app.calls.CallSession.WebCallState.Done)
    }
    val ringingCall: me.lakko.app.calls.OneToOneCall<*>? by (callHost?.active ?: noCall)
        .collectAsStateWithLifecycle()
    val ringingCallState by (ringingCall?.session?.state ?: noCallState)
        .collectAsStateWithLifecycle()
    val quietCallOffer = remember(ringingCall, ringingCallState) {
        ringingCall?.quietOffer(ringingCallState)
    }

    LaunchedEffect(Unit) {
        // One immediate poll so the list is fresh on arrival; the continuous
        // long poll across every group runs app-wide from `MainActivity`.
        repository.pollAllGroups()
    }

    // Every conversation, unordered: the one source for All chats, every
    // folder, the folder editor and the picker.
    val allRows = rememberConversationRows(repository, channels, deviceGroupSync)

    // docs/ux/navigation.md 2.2.1 — the pins in the person's order: the
    // synced ConversationOrder register as row ids, and the order this device
    // just wrote, drawn at once until the register reads it back.
    val noOrder = remember { MutableStateFlow<me.lakko.app.devices.sync.OrderState?>(null) }
    val orderState by (deviceGroupSync?.order ?: noOrder).collectAsStateWithLifecycle()
    val storedPinOrder = remember(orderState, allRows) {
        me.lakko.app.chat.pinOrderIds(orderState?.groupIds.orEmpty(), allRows)
    }
    var optimisticPinOrder by remember { mutableStateOf<me.lakko.app.chat.OptimisticPinOrder?>(null) }
    LaunchedEffect(storedPinOrder) {
        if (optimisticPinOrder?.base != storedPinOrder) optimisticPinOrder = null
    }
    val pinOrder = me.lakko.app.chat.effectivePinOrder(storedPinOrder, optimisticPinOrder)
    val rows = remember(allRows, pinOrder) { orderConversationRows(allRows, pinOrder) }
    val currentMembers = remember(allRows) { me.lakko.app.chat.searchMemberIds(allRows) }
    androidx.compose.runtime.SideEffect { if (memberIds.value != currentMembers) memberIds.value = currentMembers }
    val visible = remember(rows, query) {
        rows.filter { conversationRowMatchesQuery(query, it.title, it.preview, it.handle) }
    }
    // The people whose one-to-one is among the matching conversations.
    val visibleChatPeers = remember(visible) {
        visible.mapNotNullTo(HashSet()) { row ->
            row.peerKeyB64.takeIf { row.kind == ConversationRowKind.CHAT }
        }
    }
    // The pending contacts the text matches: rows of the list, so the people
    // half leaves them out (`docs/ux/who-can-find-me.md` section 6.1).
    val visibleInvited = remember(invited, query) { me.lakko.app.contacts.PendingContacts.matching(invited, query) }
    // ADR-0087 section 5 — the groups and channels standing as rows above:
    // the network half draws no second row for them.
    val visibleConversationIds = remember(visible) {
        visible.filter { it.kind != ConversationRowKind.CHAT }.mapTo(HashSet()) { it.id.lowercase() }
    }
    val visibleInvitedKeys = remember(visibleInvited) { visibleInvited.mapTo(HashSet()) { it.signaturePubkeyB64 } }
    val foundNoRow = searchFoundNoRow(visible.size, visibleInvited.size)
    val synchronizing = remember(state) { repository.isSynchronizing() }

    // docs/ux/chat-folders.md — the person's folders, in their order.
    val noFolders = remember { MutableStateFlow<List<FolderView>>(emptyList()) }
    val folderViews by (deviceGroupSync?.folders ?: noFolders).collectAsStateWithLifecycle()
    val folders = remember(folderViews) { folderViews.map(ChatFolder::of) }
    val actions = remember(deviceGroupSync, repository) {
        deviceGroupSync?.let { FolderActions(it, repository) }
    }
    val searching = query.isNotBlank()
    // docs/ux/navigation.md 2.2, "Archived, as built (2026-11-25)" — whether
    // the archive is shown in place of the chats list. Kept while the list
    // exists, never stored or synced; the platform back returns to the chats.
    var archiveOpen by rememberSaveable { mutableStateOf(false) }
    androidx.activity.compose.BackHandler(enabled = archiveOpen) { archiveOpen = false }
    val closeArchive = { archiveOpen = false }
    val openArchive = { archiveOpen = true }
    // Unarchiving the last one returns to the chats list by itself; the list
    // below closes it for the view it shows, this for an emptied list.
    LaunchedEffect(archiveOpen, searching, allRows) {
        if (archiveOpen && !searching && allRows.none { it.archived }) archiveOpen = false
    }
    // docs/ux/navigation.md section 4 / chat-folders.md — no folder bar over an
    // empty list (the web client never showed one), and none while searching.
    val showBar = folders.isNotEmpty() && !searching && rows.isNotEmpty()

    // Section 2.5 — the tab last selected on THIS device, not synced; a folder
    // deleted since (on any device) opens All chats.
    var selectedFolderId by rememberSaveable { mutableStateOf(FolderTabPrefs.load(context)) }
    val pagerState = rememberPagerState(
        initialPage = selectedTabIndex(selectedFolderId, folders),
    ) { 1 + folders.size }
    LaunchedEffect(folders) {
        val target = selectedTabIndex(selectedFolderId, folders)
        if (target == 0 && selectedFolderId != null) {
            selectedFolderId = null
            FolderTabPrefs.save(context, null)
        }
        if (pagerState.currentPage != target) pagerState.scrollToPage(target)
    }
    LaunchedEffect(pagerState, folders) {
        snapshotFlow { pagerState.settledPage }.collect { page ->
            val id = folders.getOrNull(page - 1)?.idHex
            if (id != selectedFolderId) {
                selectedFolderId = id
                // The archive belongs to the tab it was opened in.
                archiveOpen = false
                FolderTabPrefs.save(context, id)
            }
        }
    }

    // Kept across a width change by the folder's id (navigation.md 9.4).
    var deletingFolderId by rememberSaveable { mutableStateOf<String?>(null) }
    val deletingFolder = deletingFolderId?.let { id -> folders.firstOrNull { it.idHex == id } }

    // Chat folders section 2.3 — a folder's own pin list as this device just
    // wrote it, per folder, drawn at once until the fold reads it back.
    var optimisticFolderPins by remember {
        mutableStateOf<Map<String, me.lakko.app.chat.OptimisticPinOrder>>(emptyMap())
    }
    LaunchedEffect(folders) {
        val kept = optimisticFolderPins.filter { (id, o) ->
            folders.firstOrNull { it.idHex == id }?.pinnedRowIds == o.base
        }
        if (kept.size != optimisticFolderPins.size) optimisticFolderPins = kept
    }
    val shownFolder: (ChatFolder) -> ChatFolder = { folder ->
        val o = optimisticFolderPins[folder.idHex]
        if (o == null || o.base != folder.pinnedRowIds) {
            folder
        } else {
            folder.copy(pinned = me.lakko.app.chat.folderPinRefs(o.ids, folder, allRows))
        }
    }
    // Write the pins of All chats: optimistic at once, then the register.
    // The write is folded into the synced state before its first suspension
    // (the publish follows), so it is started undispatched and the register is
    // read right after: applied, refused or thrown, the optimistic order is
    // dropped then and the screen draws the register.
    val writeAllChatsPins: (List<String>) -> Unit = { next ->
        val sync = deviceGroupSync
        if (sync != null) {
            val ours = me.lakko.app.chat.OptimisticPinOrder(next, storedPinOrder)
            optimisticPinOrder = ours
            var threw = false
            scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                try {
                    sync.setOrder(me.lakko.app.chat.pinOrderBytes(next))
                } catch (cause: Throwable) {
                    me.lakko.app.rethrowIfCancelled(cause)
                    threw = true
                    android.util.Log.w("ChatListScreen", "pin order write failed (${cause.javaClass.simpleName})")
                    optimisticPinOrder = me.lakko.app.chat.settleOptimistic(
                        optimisticPinOrder,
                        ours,
                        me.lakko.app.chat.PinWriteOutcome.Failed,
                    )
                }
            }
            val registerNow = me.lakko.app.chat.pinOrderIds(sync.order.value?.groupIds.orEmpty(), allRows)
            val outcome = me.lakko.app.chat.pinWriteOutcome(next, registerNow, threw)
            if (outcome == me.lakko.app.chat.PinWriteOutcome.NotApplied) {
                android.util.Log.w("ChatListScreen", "pin order write not applied")
            }
            optimisticPinOrder = me.lakko.app.chat.settleOptimistic(optimisticPinOrder, ours, outcome)
        }
    }
    // Write a folder's own pins: optimistic at once, then the change set.
    val writeFolderPins: (ChatFolder, uniffi.lakko_ffi_uniffi.FolderChangeSet?) -> Unit = { folder, changes ->
        val register = changes?.pins?.firstOrNull()
        val sync = deviceGroupSync
        if (register != null && actions != null && sync != null) {
            val written = register.pinned.map { me.lakko.app.chat.rowIdOf(it) }
            val ours = me.lakko.app.chat.OptimisticPinOrder(
                ids = written,
                base = folders.firstOrNull { it.idHex == folder.idHex }?.pinnedRowIds ?: folder.pinnedRowIds,
            )
            optimisticFolderPins = optimisticFolderPins + (folder.idHex to ours)
            // As for All chats: the change set is applied before its first
            // suspension, so the register is read right after.
            var refused = false
            scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                if (!actions.applyChanges(changes)) {
                    refused = true
                    android.util.Log.w("ChatListScreen", "folder pins write refused")
                    optimisticFolderPins = me.lakko.app.chat.settleFolderOptimistic(
                        optimisticFolderPins,
                        folder.idHex,
                        ours,
                        me.lakko.app.chat.PinWriteOutcome.Failed,
                    )
                }
            }
            val registerNow = sync.folders.value.firstOrNull { it.folderId.contentEquals(folder.id) }
                ?.pinned?.map { me.lakko.app.chat.rowIdOf(it) }.orEmpty()
            val outcome = me.lakko.app.chat.pinWriteOutcome(written, registerNow, refused)
            if (outcome == me.lakko.app.chat.PinWriteOutcome.NotApplied) {
                android.util.Log.w("ChatListScreen", "folder pins write not applied")
            }
            optimisticFolderPins =
                me.lakko.app.chat.settleFolderOptimistic(optimisticFolderPins, folder.idHex, ours, outcome)
        }
    }
    val folderStamp: me.lakko.app.chat.StampSource = { me.lakko.app.devices.sync.Hlc.mint() }

    // One set of row handlers for every tab; [folder] is the tab the row sits
    // in (`null` = All chats), which is the pin set the row menu's Pin acts on.
    val rowHandlers = RowHandlers(
        folders = folders,
        foldersEnabled = actions != null,
        inFolder = { folder, row -> rowsMatching(folder.rule, listOf(row)).isNotEmpty() },
        onToggleFlag = { row, field ->
            // Navigation 2.2.1 — a pin goes on top of the pins, an unpin
            // leaves the others in their order: the order register is written
            // beside the flag.
            if (field == FlagField.Pin) {
                writeAllChatsPins(me.lakko.app.chat.allChatsPinToggleOrder(pinOrder, rows, row))
            }
            toggleFlag(
                sync = deviceGroupSync,
                groupIdHex = row.id,
                // A chat's or group's conversation id, or a channel's id
                // (`ChannelFlags`): the synced flags take either.
                current = flagsMap[row.id.lowercase()],
                field = field,
                scope = scope,
            )
        },
        onToggleFolderPin = { folder, row ->
            val shown = shownFolder(folder)
            writeFolderPins(
                shown,
                me.lakko.app.chat.folderPinToggleChanges(shown, folderRows(shown, allRows), row, folderStamp),
            )
        },
        onMovePin = { folder, row, toIndex ->
            if (folder == null) {
                writeAllChatsPins(me.lakko.app.chat.allChatsMoveOrder(pinOrder, rows, row, toIndex))
            } else {
                val shown = shownFolder(folder)
                writeFolderPins(
                    shown,
                    me.lakko.app.chat.folderMoveChanges(shown, folderRows(shown, allRows), row, toIndex, folderStamp),
                )
            }
        },
        onToggleMembership = { folder, row, inFolder ->
            scope.launch { actions?.toggleMembership(folder, row, inFolder) }
        },
        onNewFolderWith = { row -> onNewFolder(row) },
        onOpenThread = onOpenThread,
        onOpenChannel = onOpenChannel,
        quietCallOffer = quietCallOffer,
        onAcceptCall = { withVideo -> callHost?.accept(withVideo = withVideo) },
        onDeclineCall = { callHost?.decline() },
    )

    Scaffold(
        modifier = modifier,
        topBar = {
            // docs/ux/navigation.md 2.2 — while the archive is shown, its own
            // header stands in place of the panel's: back and "Archived".
            if (archiveOpen) {
                ArchiveTopBar(onBack = closeArchive)
            } else TopAppBar(
                // docs/ux/connection-state.md: "Waiting for network..." /
                // "Connecting..." in place of "Chats" while this device cannot
                // reach the servers.
                title = {
                    Box {
                        Text(me.lakko.app.ui.connectionHeaderText() ?: t("nav.chats"))
                        me.lakko.app.ui.ConnectionAnnouncer()
                    }
                },
                actions = {
                    Box {
                        IconButton(onClick = { createMenuOpen = true }) {
                            LkIcon(R.drawable.ic_lk_compose, contentDescription = t("chats.compose"))
                        }
                        CreateMenu(
                            expanded = createMenuOpen,
                            onDismiss = { createMenuOpen = false },
                            onNewChat = onNewChat,
                            onCreateGroup = onCreateGroup,
                            onCreateChannel = onCreateChannel,
                            onOpenSaved = onOpenSaved,
                            readOnly = suspendedReadOnly,
                        )
                    }
                },
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize()) {
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = {
                scope.launch {
                    refreshing = true
                    try {
                        repository.pollAllGroups()
                    } catch (_: Throwable) {
                        // The next automatic pass reports through the row state.
                    } finally {
                        refreshing = false
                    }
                }
            },
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                if (suspendedReadOnly) {
                    me.lakko.app.ui.suspension.SuspendedListRow(onOpen = onShowSuspension)
                }
                SearchField(
                    query = query,
                    onQueryChange = { query = it },
                )
                // ADR-0050 / docs/ux/second-device.md section 2: one label while
                // this device is still being admitted to the account's chats.
                if (synchronizing) {
                    Text(
                        t("chats.synchronizing"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
                // group-and-channel-privacy section 6.2 — `Requests sent`,
                // above the list while one is open.
                val requestsSentFlow = remember(repository) { repository.requestsSent() }
                val requestsSent by requestsSentFlow.collectAsStateWithLifecycle()
                val openRequests = remember(requestsSent, state) {
                    requestsSent.filter { !repository.holdsGroup(it.idHex) }
                }
                if (!searching && !archiveOpen) {
                    RequestsSentRow(requests = openRequests, onAskAgain = { repository.askAgain(it) })
                    // ADR-0101 section 7 — a returned channel invitation that
                    // did not verify: the ordinary card, for the person.
                    me.lakko.app.ui.channels.ReturnedInvitations(repository.currentAccountIdB64())
                }
                // docs/ux/chat-folders.md 2.1 — the bar exists once one folder
                // does; a search hides it and searches everything (2.4).
                if (showBar && !archiveOpen) {
                    FolderBar(
                        folders = folders,
                        rows = allRows,
                        selectedIndex = pagerState.currentPage,
                        onSelect = { index -> scope.launch { pagerState.animateScrollToPage(index) } },
                        onEditFolder = { onEditFolder(it.idHex) },
                        onMarkAllRead = { tabRows ->
                            scope.launch {
                                actions?.markAllRead(tabRows)
                                markChannelRowsRead(context, repository.currentAccountIdB64(), tabRows)
                            }
                        },
                        onReorder = onOpenFolderSettings,
                        onDelete = { deletingFolderId = it.idHex },
                        onEditFolders = onOpenFolderSettings,
                    )
                }
                when {
                    // Cold start: the MLS restore that populates the list runs
                    // off the main thread after the first frame, so the list
                    // before it finishes is "loading", not "no chats". Rows are
                    // not drawn either: the threads are published before the
                    // message log is seeded, so they would stand in no order
                    // with no second line and then jump (navigation.md 2.4).
                    !state.bootstrapped -> Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                    // The empty state's button opens the SAME menu the compose
                    // button does, not a different set of choices in a
                    // different place. Only while nothing is typed: with an
                    // empty list a search still reaches the people half below
                    // (docs/ux/navigation.md section 4, "Also with an empty
                    // list").
                    showsEmptyConversationState(rows.isEmpty() && invited.isEmpty(), query) && !showBar ->
                        if (restoredChats == me.lakko.app.backup.RestoredChatsHint.CARD) {
                            RestoredChatsPanel(onOpenContacts = onOpenContacts)
                        } else {
                            EmptyPanel(onStart = { createMenuOpen = true })
                        }
                    // UX who-can-find-me 6.1 — the people half of the search
                    // field replaces the plain lookup row when it is wired.
                    searching && foundNoRow && !archiveOpen && peopleSearch != null && peopleSession != null -> Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState()),
                    ) {
                        PeopleSearchSection(
                            query = query,
                            service = peopleSearch,
                            session = peopleSession,
                            conversationMatches = 0,
                            channelName = knownChannelName,
                            onOpenChannel = { id, handle ->
                                query = ""
                                onSubscribeToChannel(id, handle)
                            },
                            onOpenContact = { key ->
                                query = ""
                                onOpenContact(key)
                            },
                            conversations = conversationSearch,
                        )
                    }
                    searching && foundNoRow -> NoMatchPanel()
                    searching || !showBar -> ConversationList(
                        rows = visible,
                        folder = null,
                        handlers = rowHandlers,
                        invited = visibleInvited,
                        onOpenPendingChat = onOpenPendingChat,
                        searching = searching,
                        archiveOpen = archiveOpen,
                        onOpenArchive = openArchive,
                        onCloseArchive = closeArchive,
                        // UX who-can-find-me 6.1 — people under the matching
                        // conversations; a search in the archive searches the
                        // archive alone.
                        footer = if (searching && !archiveOpen && peopleSearch != null && peopleSession != null) {
                            {
                                PeopleSearchSection(
                                    query = query,
                                    service = peopleSearch,
                                    session = peopleSession,
                                    conversationMatches = visible.size + visibleInvited.size,
                                    channelName = knownChannelName,
                                    onOpenChannel = { id, handle ->
                                        query = ""
                                        onSubscribeToChannel(id, handle)
                                    },
                                    onOpenContact = { key ->
                                        query = ""
                                        onOpenContact(key)
                                    },
                                    excludeKeysB64 = visibleInvitedKeys,
                                    chatPeersB64 = visibleChatPeers,
                                    listedConversationIdsHex = visibleConversationIds,
                                    conversations = conversationSearch,
                                )
                            }
                        } else {
                            null
                        },
                    )
                    // Android: the list pages sideways in step with the tabs.
                    else -> HorizontalPager(
                        state = pagerState,
                        modifier = Modifier.fillMaxSize(),
                        userScrollEnabled = !archiveOpen,
                        key = { page -> if (page == 0) "all" else folders.getOrNull(page - 1)?.idHex ?: "gone-$page" },
                    ) { page ->
                        val folder = folders.getOrNull(page - 1)
                        // The archive belongs to the page it was opened on; a
                        // neighbour composed while paging never shows or closes it.
                        val pageArchiveOpen = archiveOpen && page == pagerState.currentPage
                        if (folder == null) {
                            if (rows.isEmpty() && invited.isEmpty()) {
                                if (restoredChats == me.lakko.app.backup.RestoredChatsHint.CARD) {
                                    RestoredChatsPanel(onOpenContacts = onOpenContacts)
                                } else {
                                    EmptyPanel(onStart = { createMenuOpen = true })
                                }
                            } else {
                                ConversationList(
                                    rows = rows,
                                    folder = null,
                                    handlers = rowHandlers,
                                    invited = invited,
                                    onOpenPendingChat = onOpenPendingChat,
                                    archiveOpen = pageArchiveOpen,
                                    onOpenArchive = openArchive,
                                    onCloseArchive = closeArchive,
                                )
                            }
                        } else {
                            val folderShown = shownFolder(folder)
                            val inFolder = remember(folderShown, allRows) { folderRows(folderShown, allRows) }
                            if (inFolder.isEmpty()) {
                                if (pageArchiveOpen && !searching) LaunchedEffect(Unit) { closeArchive() }
                                EmptyFolderPanel(onEdit = { onEditFolder(folder.idHex) })
                            } else {
                                ConversationList(
                                    rows = inFolder,
                                    folder = folderShown,
                                    handlers = rowHandlers,
                                    archiveOpen = pageArchiveOpen,
                                    onOpenArchive = openArchive,
                                    onCloseArchive = closeArchive,
                                )
                            }
                        }
                    }
                }
            }
        }
        // ADR-0087 UX 9 (decided 2026-11-06) — one short notice at the
        // bottom for the removals noticed now: no close icon, gone by itself
        // after 4 s; a new removal while it is up replaces it with the
        // combined text. A channel whose dialog was answered gets none.
        EndNoticeHost(
            notices = state.endNotices.filterNot {
                me.lakko.app.channels.ChannelRemovalWatch.wasAnswered(it.idHex)
            },
            onShown = { ids -> repository.dismissEndNotices(ids) },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(padding)
                .padding(16.dp),
        )
        }
    }

    deletingFolder?.let { folder ->
        DeleteFolderDialog(
            folder = folder,
            onDismiss = { deletingFolderId = null },
            onConfirm = {
                deletingFolderId = null
                scope.launch { actions?.delete(folder) }
            },
        )
    }
}

/**
 * Every conversation this device holds - chats, groups and channels - as the
 * rows Compose draws, NOT yet ordered. One place builds them, for the merged
 * list, every folder, the folder editor's live count and the chat picker, so
 * a chat cannot be in a folder on one screen and missing from it on another.
 */
@Composable
internal fun rememberConversationRows(
    repository: ChatRepository,
    channels: ChannelsUiState?,
    deviceGroupSync: DeviceGroupSyncRepository?,
): List<ConversationListRow> {
    val state by repository.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // ADR-0048 UX §5 — a two-member chat is listed under the other person's
    // resolved name; a group under its local name or its members' names.
    val directory = remember(repository) { ProfileDirectory.get(repository.context) }
    val nameVersion by directory.version.collectAsStateWithLifecycle()
    // ADR-0051 — a shared group name accepted on a poll re-titles the row.
    val groupNameVersion by me.lakko.app.chat.GroupNameStore.version.collectAsStateWithLifecycle()
    val flagsState = deviceGroupSync?.flags?.collectAsStateWithLifecycle()
    val flagsMap: Map<String, FlagsState> = flagsState?.value ?: emptyMap()
    val readCursorState = deviceGroupSync?.readCursors?.collectAsStateWithLifecycle()
    val readCursorMap: Map<String, ReadCursorState> = readCursorState?.value ?: emptyMap()
    val channelHandles = channels?.channels?.collectAsStateWithLifecycle()?.value ?: emptyList()
    val channelPosts = channels?.postsByChannel?.collectAsStateWithLifecycle()?.value ?: emptyMap()
    val channelKeys = channels?.keysByChannel?.collectAsStateWithLifecycle()?.value ?: emptyMap()

    val zone = remember { ZoneId.systemDefault() }
    // ADR-0061: dates, times and every row line in the interface language.
    val strings = LocalStrings.current
    val locale = remember(strings.language) { Locale.forLanguageTag(strings.language) }
    val use24h = remember(context) { me.lakko.app.l10n.DeviceFormats.is24Hour(context) }

    // Chats and groups. They were already one store split by a filter, so they
    // merge by dropping it.
    val bareLinkOpenings by me.lakko.app.ui.channels.BareGroupLinks.openings.collectAsStateWithLifecycle()
    val threadRows = remember(state, nameVersion, groupNameVersion, flagsMap, readCursorMap, strings, bareLinkOpenings) {
        threadConversationRows(
            context = context,
            repository = repository,
            directory = directory,
            // ADR-0073 R.5 — one row per conversation.
            threads = state.conversations,
            flagsMap = flagsMap,
            readCursorMap = readCursorMap,
            nowMs = System.currentTimeMillis(),
            zone = zone,
            use24h = use24h,
            locale = locale,
            strings = strings,
            bareLinkOpenings = bareLinkOpenings,
            // The message log is seeded before the repository says it is
            // bootstrapped; until then an empty thread is not known to be empty.
            messagesKnown = state.bootstrapped,
        )
    }

    // Channels are their own store, so they have to be mapped in. Their last
    // POST time becomes the same field as a chat's last MESSAGE time, or the
    // one ordering has nothing to order by.
    // `docs/ux/feed.md` section 5, "Channel posts" — a channel's count of new
    // posts: those newer than the newest one read, here, in the channel or in
    // the feed. Counted over the channel-post log the feed keeps.
    val listAccount = repository.currentAccountIdB64()
    val channelPostsVersion by me.lakko.app.feed.FeedSealedStore.channelPostsChanged.collectAsStateWithLifecycle()
    val channelPostLog by androidx.compose.runtime.produceState(
        initialValue = emptyMap<String, me.lakko.app.feed.ChannelPostSlot>(),
        listAccount,
        channelPostsVersion,
    ) {
        val acct = listAccount
        value = if (acct == null) {
            emptyMap()
        } else {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                me.lakko.app.feed.FeedSealedStore.loadChannelPostLog(context, acct).channels
            }
        }
    }
    val channelPostCursors = remember(channelPostLog) {
        channelPostLog.mapValues { (_, slot) -> slot.posts.map { it.cursor } }
    }
    val readingFlow = remember(listAccount) {
        listAccount?.let { me.lakko.app.feed.FeedReadingStore.flow(context, it) }
            ?: MutableStateFlow(me.lakko.app.feed.FeedReading())
    }
    val reading by readingFlow.collectAsStateWithLifecycle()
    // ADR-0073 phase 2 / UX 16.6 — the channels a key reset orphaned on this
    // device carry their own secondary line.
    val orphanedChannels = channels?.orphaned?.collectAsStateWithLifecycle()?.value ?: emptySet()
    val channelRows = remember(channelHandles, channelPosts, channelKeys, channelPostLog, reading.channelRead, strings, orphanedChannels, flagsMap) {
        val now = System.currentTimeMillis()
        channelHandles.map { channel ->
            val model = channelRowModel(
                channel = channel,
                // The row's time and order come from the newest real post
                // below, never from the raw server rows, which include ban
                // lists and metadata records (seen live 2026-11-12).
                posts = null,
                subscriberCount = null,
                // The owner reads "Your channel", a publisher who is not
                // the owner "Publisher" (ADR-0087 section 15).
                role = me.lakko.app.ui.channels.channelViewerRole(
                    holdsPublisherKeys = channelKeys.containsKey(channel.id),
                    joinedAsCoPublisher = channels?.joinedGroupIdOf(channel.id) != null,
                ),
                nowMs = now,
                zone = zone,
                use24h = use24h,
                locale = locale,
                strings = strings,
            )
            // docs/ux/navigation.md section 2 — the second line is the
            // newest post this device can read, the time its time; the
            // @name (the model's subtitle) only when there is none.
            val newest = channelLastPost(channelPostLog[channel.id])
            val newestMs = channelRowActivityMs(newest, channel.addedAtMs.toLong())
            val newestLine = newest?.let { channelRowPreviewLine(it, strings) }
            // UX group-and-channel-privacy 12 — pinned, muted and archived like
            // a group's row, through the same synced flags, keyed on the
            // channel id (`ChannelFlags`).
            ConversationListRow(
                id = channel.id,
                kind = ConversationRowKind.CHANNEL,
                title = model.title,
                preview = if (me.lakko.app.channels.channelIsOrphaned(channel.id, orphanedChannels)) {
                    strings["channels.keys_reset.row_sub"]
                } else {
                    newestLine ?: model.subtitle
                },
                // The newest post's own time, as a group row's; the time the
                // channel was added never stands for a post's.
                time = if (newest != null) {
                    formatListTime(newest.serverTsMs, now, zone, use24h, locale)
                } else {
                    model.time
                },
                lastActivityMs = newestMs,
                // Its count is the feed's channel read state.
                unread = me.lakko.app.feed.channelUnreadCount(
                    postCursors = channelPostCursors[channel.id].orEmpty(),
                    readThrough = reading.channelRead[channel.id],
                    own = channelKeys.containsKey(channel.id),
                ),
                handle = channel.handle,
                previewThumb = newest?.takeIf { newestLine != null }?.let { post ->
                    me.lakko.app.chat.previewThumbOf(post.media.mapNotNull { m -> m.ref?.toAttachmentRef() })
                },
            ).withChannelFlags(me.lakko.app.channels.ChannelFlags.of(flagsMap, channel.id))
        }
    }
    return remember(threadRows, channelRows) { threadRows + channelRows }
}

/** What a row can do, shared by every tab. */
internal class RowHandlers(
    val folders: List<ChatFolder>,
    /** `false` while the sync runtime is not there: no folder items. */
    val foldersEnabled: Boolean,
    val inFolder: (ChatFolder, ConversationListRow) -> Boolean,
    val onToggleFlag: (ConversationListRow, FlagField) -> Unit,
    val onToggleFolderPin: (ChatFolder, ConversationListRow) -> Unit,
    val onToggleMembership: (ChatFolder, ConversationListRow, Boolean) -> Unit,
    val onNewFolderWith: (ConversationListRow) -> Unit,
    val onOpenThread: (String) -> Unit,
    val onOpenChannel: (String) -> Unit,
    val quietCallOffer: me.lakko.app.calls.QuietCallOffer?,
    val onAcceptCall: (Boolean) -> Unit,
    val onDeclineCall: () -> Unit,
    /**
     * Navigation 2.2.1 — a pin dropped (or moved up / down) to [Int] among
     * the pins of the tab: [ChatFolder] is the tab, `null` = All chats.
     */
    val onMovePin: (ChatFolder?, ConversationListRow, Int) -> Unit = { _, _, _ -> },
)

/** One tab's rows. [folder] is the tab (`null` = All chats). */
@Composable
private fun EndNoticeHost(
    notices: List<me.lakko.app.chat.MembershipEndNotice>,
    onShown: (Collection<String>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val fallback = t("chat.group.fallback_name")
    val text = me.lakko.app.chat.endNoticeText(notices, fallback) ?: return
    val ids = notices.map { it.idHex }.toSet()
    // Restarted by a new removal (the set changes): the combined text gets
    // its own 4 seconds.
    LaunchedEffect(ids) {
        kotlinx.coroutines.delay(me.lakko.app.chat.END_NOTICE_SHOW_MS)
        onShown(ids)
    }
    androidx.compose.material3.Surface(
        color = MaterialTheme.colorScheme.inverseSurface,
        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
        shadowElevation = 4.dp,
        modifier = modifier.semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite },
    ) {
        Text(
            text = text.text(),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        )
    }
}

@Composable
private fun ConversationList(
    rows: List<ConversationListRow>,
    folder: ChatFolder?,
    handlers: RowHandlers,
    /** Drawn after the last row (the people search while searching). */
    footer: (@Composable () -> Unit)? = null,
    /** ADR-0079 — the pending contacts, drawn first like any row. */
    invited: List<me.lakko.app.contacts.PendingContact> = emptyList(),
    onOpenPendingChat: (String) -> Unit = {},
    /** Something is typed in the search field. */
    searching: Boolean = false,
    /** The archive is open (navigation 2.2): shown in place of the chats. */
    archiveOpen: Boolean = false,
    onOpenArchive: () -> Unit = {},
    onCloseArchive: () -> Unit = {},
) {
    // docs/ux/navigation.md 2.2, "Archived, as built (2026-11-25)" — archived
    // conversations are never in the chats list: one bar at the bottom of the
    // panel opens them as a list of their own; while searching in the chats
    // view, archived matches stand under a divider. Inside a folder `pinned`
    // is the folder's own pin (`folderRows`), so the folder's own rule holds.
    val section = remember(rows, searching, archiveOpen) {
        me.lakko.app.chat.ArchivedListSplit.split(
            rows,
            searching,
            archiveOpen,
            isArchived = { it.archived },
            isPinned = { it.pinned },
        )
    }
    // Unarchiving the last one returns to the chats list by itself.
    LaunchedEffect(archiveOpen, section.archiveShown) {
        if (archiveOpen && !section.archiveShown) onCloseArchive()
    }
    // The rows are keyed, so a conversation arriving at the top (a group just
    // joined, the groups a cold start loads after the rest) is inserted ABOVE
    // the first visible row and Compose keeps that row where it was: the
    // newest chats sat above the screen's edge after a launch and looked gone
    // (seen on a Pixel 2026-11-10). A list the person left at the top stays at
    // the top; one they scrolled down keeps its place. The chats list keeps
    // its own position while the archive is shown, so back returns to it.
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val archiveState = androidx.compose.runtime.key(archiveOpen) {
        androidx.compose.foundation.lazy.rememberLazyListState()
    }
    var leftAtTop by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(true) }
    androidx.compose.runtime.LaunchedEffect(listState) {
        androidx.compose.runtime.snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (!scrolling) {
                leftAtTop = listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
            }
        }
    }
    // docs/ux/navigation.md 2.2.1 — the pins of this tab are dragged to
    // another place among themselves; Move up / Move down are their TalkBack
    // equivalent. Never while searching, never in the archive, not with one pin.
    val dragScope = androidx.compose.runtime.rememberCoroutineScope()
    val density = androidx.compose.ui.platform.LocalDensity.current
    val dragController = remember(listState, dragScope, density) {
        PinDragController(
            listState = listState,
            scope = dragScope,
            edgePx = with(density) { 56.dp.toPx() },
            maxScrollPerFramePx = with(density) { 12.dp.toPx() },
        )
    }
    val pinRows = section.chatRows.filter { it.pinned }
    dragController.pinKeys = pinRows.map { "${it.kind}:${it.id}" }
    val shownPinIds = pinRows.map { it.id }
    val reorderable = !section.archiveShown &&
        pinRows.isNotEmpty() &&
        me.lakko.app.chat.pinDragAllowed(pinRows.first(), pinRows.size, searching, section.archiveShown)
    val reorderFor: (ConversationListRow) -> RowReorder? = { row ->
        if (!reorderable || !row.pinned) {
            null
        } else {
            val up = me.lakko.app.chat.pinStepTarget(shownPinIds, row.id, up = true)
            val down = me.lakko.app.chat.pinStepTarget(shownPinIds, row.id, up = false)
            RowReorder(
                key = "${row.kind}:${row.id}",
                controller = dragController,
                moveUp = up?.let { to -> { handlers.onMovePin(folder, row, to) } },
                moveDown = down?.let { to -> { handlers.onMovePin(folder, row, to) } },
                onDrop = { to -> handlers.onMovePin(folder, row, to) },
            )
        }
    }
    val chatInvited = if (section.archiveShown) emptyList() else invited
    val firstKey = chatInvited.firstOrNull()?.let { "invited:${it.accountIdHex}" }
        ?: section.chatRows.firstOrNull()?.let { "${it.kind}:${it.id}" }
    androidx.compose.runtime.LaunchedEffect(firstKey) {
        if (leftAtTop && firstKey != null) listState.scrollToItem(0)
    }
    // docs/ux/navigation.md 9.4 — in a wide window the open conversation's
    // row is drawn selected and kept in view, also when the window has just
    // widened with that conversation open.
    val selectedConversation = me.lakko.app.ui.shell.LocalSelectedConversationId.current
    androidx.compose.runtime.LaunchedEffect(selectedConversation, section.archiveShown) {
        val id = selectedConversation ?: return@LaunchedEffect
        if (section.archiveShown) return@LaunchedEffect
        val at = section.chatRows.indexOfFirst { it.id.equals(id, ignoreCase = true) }
        if (at < 0) return@LaunchedEffect
        val index = chatInvited.size + at
        if (listState.layoutInfo.visibleItemsInfo.none { it.index == index }) listState.scrollToItem(index)
    }
    Column(modifier = Modifier.fillMaxSize()) {
        if (section.archiveShown && searching && section.archivedRows.isEmpty()) {
            Box(Modifier.weight(1f)) { NoMatchPanel() }
        } else {
            androidx.compose.runtime.key(section.archiveShown) {
                LazyColumn(
                    state = if (section.archiveShown) archiveState else listState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(vertical = 4.dp),
                ) {
                    items(items = chatInvited, key = { "invited:${it.accountIdHex}" }) { contact ->
                        InvitedChatRow(contact = contact, onClick = { onOpenPendingChat(contact.accountIdHex) })
                    }
                    items(items = section.chatRows, key = { "${it.kind}:${it.id}" }) { row ->
                        val reorder = reorderFor(row)
                        if (reorder == null) {
                            ConversationListItem(row = row, folder = folder, handlers = handlers)
                        } else {
                            PinReorderItem(reorder) {
                                ConversationListItem(row = row, folder = folder, handlers = handlers, reorder = reorder)
                            }
                        }
                    }
                    if (section.divider && !section.archiveShown) {
                        item(key = "archived-divider") {
                            androidx.compose.material3.HorizontalDivider(
                                modifier = Modifier
                                    .padding(horizontal = 16.dp, vertical = 6.dp)
                                    .testTag("archived-divider"),
                                color = MaterialTheme.colorScheme.outlineVariant,
                            )
                        }
                    }
                    items(items = section.archivedRows, key = { "${it.kind}:${it.id}" }) { row ->
                        // Full strength inside the archive; dimmed and marked
                        // as archived under the divider of a chats search.
                        ConversationListItem(
                            row = row,
                            folder = folder,
                            handlers = handlers,
                            markArchived = !section.archiveShown,
                        )
                    }
                    if (footer != null) {
                        item(key = "people-search") { footer() }
                    }
                }
            }
        }
        section.barCount?.let { count -> ArchivedBar(count = count, onClick = onOpenArchive) }
    }
}

/** One conversation row of the list, with its swipes and menu. */
@Composable
private fun ConversationListItem(
    row: ConversationListRow,
    folder: ChatFolder?,
    handlers: RowHandlers,
    /** `false` inside the archive: every row there is archived. */
    markArchived: Boolean = true,
    /** Navigation 2.2.1 — a pin that can be dragged and moved, or `null`. */
    reorder: RowReorder? = null,
) {
    val menu = RowMenuModel(row = row, folder = folder, handlers = handlers)
    if (row.kind == ConversationRowKind.CHANNEL) {
        // UX group-and-channel-privacy 12 — the same row as a group's:
        // the same glyphs, swipes and menu; a tap opens the channel.
        SwipeableThreadRow(
            row = row,
            menu = menu,
            onClick = { handlers.onOpenChannel(row.id) },
            markArchived = markArchived,
            reorder = reorder,
        )
    } else {
        SwipeableThreadRow(
            row = row,
            menu = menu,
            onClick = { handlers.onOpenThread(row.id) },
            // Section 2.1.1 — the row carries Accept and Decline for
            // exactly the conversation the muted call is ringing in,
            // and for no other.
            quietCallOffer = handlers.quietCallOffer?.takeIf { it.isFor(row.headId) },
            // The same two entry points the full-screen ring screen
            // drives.
            onAcceptCall = handlers.onAcceptCall,
            onDeclineCall = handlers.onDeclineCall,
            markArchived = markArchived,
            reorder = reorder,
        )
    }
}


/**
 * Navigation 2.2, "Archived, as built (2026-11-25)" — the one bar the archived
 * conversations of the view shown sit behind, fixed to the bottom of the
 * panel under the scrolling list: archive glyph, the word, their number
 * (muted), a chevron. A tap opens the archive in place of the chats list.
 */
@Composable
private fun ArchivedBar(count: Int, onClick: () -> Unit) {
    val label = t("chats.archived.row_a11y", emptyMap(), mapOf("count" to count.toULong()))
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface),
    ) {
        androidx.compose.material3.HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button, onClick = onClick)
                .semantics(mergeDescendants = true) { contentDescription = label }
                .testTag("archived-bar")
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            LkIcon(
                R.drawable.ic_lk_archive,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(12.dp))
            Text(
                text = t("chats.archived.row"),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(6.dp))
            LkIcon(
                R.drawable.ic_lk_chevron_forward,
                contentDescription = null,
                size = 16.dp,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Navigation 2.2 — the panel's header while the archive is shown in place of
 * the chats list: a back control and the title "Archived", where "Chats" and
 * the New button stand otherwise. The search field below it searches the
 * archive.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ArchiveTopBar(onBack: () -> Unit) {
    TopAppBar(
        modifier = Modifier.testTag("archive-header"),
        navigationIcon = {
            IconButton(onClick = onBack) {
                LkIcon(R.drawable.ic_lk_chevron_back, contentDescription = t("common.back"))
            }
        },
        title = {
            Box {
                Text(
                    text = t("chats.archived.row"),
                    modifier = Modifier.semantics { heading() },
                )
                me.lakko.app.ui.ConnectionAnnouncer()
            }
        },
    )
}

/**
 * ADR-0079 section 4 — the chat with a person added through their invite link
 * before their app answered: drawn like any row (no "pending" badge).
 */
@Composable
private fun InvitedChatRow(contact: me.lakko.app.contacts.PendingContact, onClick: () -> Unit) {
    // ADR-0098 — `Deleted account` once the inviter's account is known gone.
    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val directory = androidx.compose.runtime.remember(appContext) { me.lakko.app.profile.ProfileDirectory.get(appContext) }
    val nameVersion = directory.version.collectAsStateWithLifecycle().value
    val title = if (nameVersion.let { directory.isDeleted(contact.signaturePubkeyB64) }) {
        me.lakko.app.profile.DELETED_ACCOUNT_NAME
    } else {
        me.lakko.app.contacts.PendingContacts.name(contact) ?: t("invite.contact.page.unnamed")
    }
    // UX profile-screen section 7: a chat list row plays a profile video
    // while a pointer hovers it.
    val (hover, playVideo) = me.lakko.app.ui.components.rememberRowHoverPlaysVideo()
    androidx.compose.foundation.layout.Row(
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        modifier = Modifier
            .then(hover)
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        me.lakko.app.ui.components.LakkoAvatar(
            name = title,
            seed = contact.accountIdHex,
            size = 48.dp,
            personKey = me.lakko.app.ui.components.personKeyBytes(contact.signaturePubkeyB64),
            playVideo = playVideo,
        )
        androidx.compose.foundation.layout.Spacer(Modifier.width(12.dp))
        androidx.compose.foundation.layout.Column {
            androidx.compose.material3.Text(
                text = title,
                style = androidx.compose.material3.MaterialTheme.typography.bodyLarge,
                maxLines = 1,
            )
            androidx.compose.material3.Text(
                text = t("chat.pending.waiting", mapOf("name" to title)),
                style = androidx.compose.material3.MaterialTheme.typography.bodyMedium,
                color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

/**
 * The three ways to start something, `docs/ux/navigation.md` section 3.
 *
 * A row with a leading icon and a label and nothing else: an item that needs a
 * sentence to explain it has the wrong label. Reached from the compose button
 * and from the empty state, so a person never meets two different sets of
 * choices for the same intent.
 */
@Composable
private fun CreateMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    onNewChat: () -> Unit,
    onCreateGroup: () -> Unit,
    onCreateChannel: () -> Unit,
    onOpenSaved: (() -> Unit)? = null,
    /** ADR-0099 section 4 - suspended: nothing to create, Saved only. */
    readOnly: Boolean = false,
) {
    if (!expanded) return
    // The app's own action sheet (design system: Action sheet), never the
    // stock Material menu; dismissing it is Cancel.
    val rows = buildList {
        if (!readOnly) {
            add(me.lakko.app.ui.components.LakkoMenuRow(t("chats.create.chat"), R.drawable.ic_lk_chat) { onNewChat() })
            add(me.lakko.app.ui.components.LakkoMenuRow(t("chats.create.group"), R.drawable.ic_lk_person_3) { onCreateGroup() })
            add(me.lakko.app.ui.components.LakkoMenuRow(t("chats.create.channel"), R.drawable.ic_lk_megaphone) { onCreateChannel() })
        }
        if (onOpenSaved != null) {
            add(me.lakko.app.ui.components.LakkoMenuRow(t("saved.title"), R.drawable.ic_lk_bookmark) { onOpenSaved() })
        }
    }
    me.lakko.app.ui.components.LakkoMenu(rows = rows, onDismissRequest = onDismiss, separators = false)
}

/**
 * Mark all read on the tab's channel rows with new posts (UX
 * `chat-folders.md` 2.2; channels are rows like any other): each is read
 * through the newest post this device holds, as opening it would.
 */
private suspend fun markChannelRowsRead(
    context: android.content.Context,
    accountIdB64: String?,
    rows: List<ConversationListRow>,
) {
    val account = accountIdB64 ?: return
    val ids = rows.filter { it.kind == ConversationRowKind.CHANNEL && it.unread > 0 }.map { it.id }
    if (ids.isEmpty()) return
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val slots = me.lakko.app.feed.FeedSealedStore.loadChannelPostLog(context, account).channels
        me.lakko.app.feed.FeedReadingStore.update(context, account) {
            me.lakko.app.feed.markChannelsRead(it, ids, slots)
        }
    }
}

internal enum class FlagField { Pin, Mute, Archive }

private fun toggleFlag(
    sync: DeviceGroupSyncRepository?,
    groupIdHex: String,
    current: FlagsState?,
    field: FlagField,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    val groupId = hexToBytes(groupIdHex)
    if (sync == null || groupId == null) return
    var pinned = current?.pinned ?: false
    var muted = current?.muted ?: false
    var archived = current?.archived ?: false
    val unreadOverride = current?.unreadOverride ?: false
    when (field) {
        FlagField.Pin -> pinned = !pinned
        FlagField.Mute -> muted = !muted
        FlagField.Archive -> archived = !archived
    }
    scope.launch {
        try {
            sync.setFlags(
                groupId = groupId,
                pinned = pinned,
                muted = muted,
                archived = archived,
                unreadOverride = unreadOverride,
            )
        } catch (cause: Throwable) {
            me.lakko.app.rethrowIfCancelled(cause)
            android.util.Log.w("ChatListScreen", "setFlags failed", cause)
        }
    }
}

/**
 * The chat-and-group rows of the merged list, one per thread, as Compose draws
 * them. Shared with the "Forward to" picker (ADR-0052 decision 2 / UX 5.1),
 * which lists "the same merged list the Chats tab shows" and must not build a
 * second one.
 */
internal fun threadConversationRows(
    context: android.content.Context,
    repository: ChatRepository,
    directory: ProfileDirectory,
    threads: List<ChatThread>,
    flagsMap: Map<String, FlagsState>,
    readCursorMap: Map<String, ReadCursorState>,
    nowMs: Long,
    zone: ZoneId,
    use24h: Boolean,
    locale: Locale,
    strings: Strings = Localization.strings.value,
    /** Ledger openings of bare `/g/` links (`BareGroupLinks`), for a row
     *  whose last message is one. */
    bareLinkOpenings: Map<String, me.lakko.app.ui.channels.BareLinkOpening> = emptyMap(),
    /** Whether this device's message log has been read into the threads; see
     *  [rowPreview]. */
    messagesKnown: Boolean = true,
): List<ConversationListRow> = threads.map { thread ->
    val kind = conversationKind(repository, thread.groupIdHex)
    val last = previewSourceRow(thread.messages)
    val lastMs = last?.let { parseMessageTimeMs(it.createdAt) }
    // Section 10 of the group privacy spec — a conversation with no message
    // sorts by the moment this device created or joined it.
    val activityMs = me.lakko.app.chat.conversationActivityMs(lastMs, thread.joinedAtMs)
    val senderName = last?.takeIf { it.direction == Direction.Incoming }
        ?.authorKey?.let { directory.resolve(it).primary }
    val flags = flagsMap[thread.conversationHex]
    val title = conversationTitle(context, repository, directory, thread.groupIdHex, strings)
    ConversationListRow(
        // ADR-0073 R.5 — the conversation id: pins, mutes, the archive,
        // folders and the order are keyed on it and stay with the
        // conversation when it continues in a successor group.
        id = thread.conversationHex,
        headId = thread.groupIdHex,
        kind = kind.toRowKind(),
        title = title,
        preview = rowPreview(
            thread,
            last,
            isGroup = kind == ConversationKind.Group,
            senderName = senderName,
            strings = strings,
            bareLinkOpenings = bareLinkOpenings,
            messagesKnown = messagesKnown,
        ),
        time = activityMs?.let { formatListTime(it, nowMs, zone, use24h, locale) },
        lastActivityMs = activityMs,
        // ADR-0045 UX §6.2.4 / §6.2.11 — no badge once the membership
        // has ended; the count would be frozen for good.
        unread = if (thread.membershipEnded) {
            0
        } else {
            unreadCount(thread = thread, cursor = readCursorMap[thread.groupIdHex])
        },
        pinned = flags?.pinned == true,
        muted = flags?.muted == true,
        archived = flags?.archived == true,
        unreadOverride = flags?.unreadOverride == true && !thread.membershipEnded,
        membershipEnded = thread.membershipEnded,
        peerKeyB64 = if (kind == ConversationKind.Chat) {
            repository.oneToOnePeerKey(thread.groupIdHex)?.let { java.util.Base64.getEncoder().encodeToString(it) }
        } else {
            null
        },
        // media-messages section 11 — the first photo or video's thumbnail.
        previewThumb = last?.takeIf {
            !it.deleted && it.content == null && it.direction != Direction.System && !thread.membershipEnded
        }?.let { me.lakko.app.chat.previewThumbOf(it.attachments) },
        // ADR-0087 — a group's verified @name, so the local search finds it.
        handle = if (kind == ConversationKind.Group) {
            runCatching {
                me.lakko.app.chat.GroupSettingsStore.handle(context, repository.currentAccountIdB64(), thread.groupIdHex)
                    ?.takeIf { it.verified }?.handle
            }.getOrNull().orEmpty()
        } else {
            ""
        },
    )
}

/**
 * The row a conversation's preview is taken from: the last message or call
 * row. A call row IS the conversation's last event and belongs in the
 * preview; the receive loop's bookkeeping rows (a commit, an external-join
 * request) are not and never did, in a group or a one-to-one alike. Found
 * live: a group whose only rows were commits showed the literal
 * "[mls commit]" as its preview, which is a protocol name in a person's face
 * and the one thing the copy rules forbid outright; and in a one-to-one,
 * whose people cannot change (ADR-0062), a commit row is never a "Members
 * changed" line either (2026-10-29). A call row is a system row carrying its
 * parts, so the two are told apart by what the row HOLDS, not by its text.
 */
internal fun previewSourceRow(messages: List<ChatMessage>): ChatMessage? =
    // `docs/ux/message-actions.md` section 9 — never a deleted message: the
    // newest one that is not, with its time; none left reads as a
    // conversation with no messages.
    me.lakko.app.chat.DeletedRows.previewSource(messages)

/**
 * The second line of a row: the membership-ended line when this device's
 * membership is over (ADR-0045 UX §6.2.4), else the last message's preview
 * with its sender prefix, else "No messages yet".
 */
internal fun rowPreview(
    thread: ChatThread,
    last: ChatMessage?,
    isGroup: Boolean,
    senderName: String?,
    strings: Strings = Localization.strings.value,
    bareLinkOpenings: Map<String, me.lakko.app.ui.channels.BareLinkOpening> = emptyMap(),
    ownOrigin: String = me.lakko.app.config.ApiEndpoints.webOrigin,
    /** Whether the message log has been read into [thread]. Until it has, a
     *  thread with no message is not known to be empty: the line stays blank
     *  rather than saying `No messages yet` (on a cold start every row said it
     *  for a moment before the previews arrived; seen on desktop 2026-11-18,
     *  the same order here: threads are published before the log is seeded). */
    messagesKnown: Boolean = true,
): String {
    val endedLine = me.lakko.app.chat.chatListLine(
        me.lakko.app.chat.membershipState(
            isActive = !thread.membershipEnded,
            leaveRequestedAtMs = null,
        ),
    )
    if (endedLine != null) return endedLine.renderWith(strings)
    // ADR-0087 UX 9.4 — the row stays until the leave lands, and says so.
    if (thread.leaveWaiting) return strings["chat.members.pending.waiting_leave"]
    val noMessages = strings["chats.row.no_messages"]
    if (last == null) return if (messagesKnown) noMessages else ""
    if (last.direction == Direction.System) {
        // Only a row this build can render: an unreadable bookkeeping row is
        // never shown raw.
        return last.call?.let { me.lakko.app.calls.callRowText(it, strings) } ?: noMessages
    }
    // ADR-0087 section 14 — a channel invitation reads like its card, never
    // as the link it carries.
    val inviteText = last.channelInvite?.takeIf { !last.deleted }
        ?.let { me.lakko.app.ui.channels.channelInviteSummary(it) }
        ?.let { me.lakko.app.ui.channels.channelInvitePreviewText(it, strings) }
    // ADR-0092 section 1 — a poll, checklist, location, contact card or
    // article reads as one line (`Poll: {question}`), never its attachments.
    val contentText = last.content?.takeIf { !last.deleted }?.let { c ->
        val (key, args) = me.lakko.app.chat.contentSummary(c)
        strings.format(key, args)
    }
    // A bare `/g/` link with no card (an older message): never its secret
    // (`BareGroupLink.kt`; seen live 2026-11-13). The opening starts here and
    // its outcome redraws the row.
    val bareLinkText = if (contentText == null && inviteText == null && !last.deleted &&
        (last.channelInvite?.isEmpty() != false)
    ) {
        me.lakko.app.ui.channels.bareGroupLinkOf(last.text, ownOrigin)?.let { link ->
            me.lakko.app.ui.channels.BareGroupLinks.start(link)
            me.lakko.app.ui.channels.bareGroupLinkRowLine(last.text, bareLinkOpenings[link], ownOrigin, strings)
        }
    } else {
        null
    }
    val line = previewLine(
        text = contentText ?: inviteText ?: bareLinkText ?: last.text,
        attachments = when {
            contentText != null -> emptyList()
            // connection-state section 7.3 — a voice message, video note or
            // GIF not uploaded yet reads as its kind.
            last.attachments.isEmpty() && last.localMedia != null ->
                listOf(PreviewAttachment(last.localMedia.kind, last.localMedia.mime))
            else -> last.attachments.map { PreviewAttachment(it.kind, it.mime) }
        },
        deleted = last.deleted,
        author = previewPrefix(last.direction, isGroup, senderName),
        strings = strings,
        unsupported = last.unsupportedVersion != null,
    )
    return line.ifEmpty { noMessages }
}

/** Compute unread count for a thread.
 *
 *  Two sources, folded by [me.lakko.app.chat.combinedUnread]:
 *   - the cross-device read cursor (Phase 2a3e2c-followup): every incoming
 *     row whose `messageId` is strictly greater than the last broadcast
 *     cursor. Outgoing rows never count — the sender already "read" them by
 *     composing — and neither do system rows (a commit, a membership line, a
 *     call row): they are not messages, and a plain commit row is not even
 *     drawn, so counting them put a badge on a chat whose timeline showed
 *     nothing new (2026-11-22). `null` when the chat has no cursor.
 *   - the local count of incoming messages this device's polls applied while
 *     the chat was not on screen ([ChatThread.localUnread]). Without it a chat
 *     with no cursor never showed a badge, whatever arrived.
 *
 *  A row the pairing history brought is never unread here, with a cursor or
 *  without one ([me.lakko.app.chat.rowInPairingHistory]; the local count leaves
 *  those rows out as they arrive). */
internal fun unreadCount(thread: ChatThread, cursor: ReadCursorState?): Int {
    // ADR-0063 section 5 — a message the feed showed is read, whether or not
    // the chat was opened: its id sits in `feedSeen` or under the feed's own
    // watermark.
    val feedThrough = thread.feedSeenThrough
    // ADR-0073 R.5 — the cursor is a position in the conversation's
    // TIMELINE (segment, message id): a row of an older segment the position
    // has not passed is unread, and a position that only reached the old
    // group reads nothing of its successor, whose ids restart.
    val cursorCount = cursor?.let { c ->
        // An undecodable cursor counts nothing, as before.
        val position = me.lakko.app.chat.decodeReadPosition(c.upToMessageId) ?: return@let 0
        thread.messages.count { m ->
            m.direction == Direction.Incoming &&
                // Section 9 — a deleted message is never unread.
                !m.deleted &&
                !me.lakko.app.chat.rowInPairingHistory(thread, m) &&
                me.lakko.app.chat.rowPastReadPosition(thread, m, position) &&
                // The feed's own marks are the head group's ids.
                (m.isHistory || (m.messageId !in thread.feedSeen && (feedThrough == null || m.messageId > feedThrough)))
        }
    }
    val messages = me.lakko.app.chat.combinedUnread(
        cursorCount = cursorCount,
        local = me.lakko.app.chat.LocalUnread(
            count = thread.localUnread,
            viewedThisSession = thread.unreadViewedThisSession,
        ),
    )
    // Group privacy spec section 8.1 — each request to join this device has
    // not yet shown adds one, so the row is unread while any waits unshown.
    return me.lakko.app.chat.joinRequestRowUnread(messages, thread.joinRequestsUnshown)
}

private fun hexToBytes(hex: String): ByteArray? {
    if (hex.length % 2 != 0) return null
    val out = ByteArray(hex.length / 2)
    var i = 0
    while (i < hex.length) {
        val hi = Character.digit(hex[i], 16)
        val lo = Character.digit(hex[i + 1], 16)
        if (hi < 0 || lo < 0) return null
        out[i / 2] = ((hi shl 4) or lo).toByte()
        i += 2
    }
    return out
}

/**
 * The search field under the app bar.
 *
 * "Search" rather than "Search chats": the list holds every kind of
 * conversation now, and naming one of them would say the other two are not
 * here.
 */
@Composable
internal fun SearchField(query: String, onQueryChange: (String) -> Unit) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        placeholder = { Text(t("chats.search.placeholder")) },
        singleLine = true,
        leadingIcon = { LkIcon(R.drawable.ic_lk_search, contentDescription = null, size = LkIconSize.Row) },
        trailingIcon = if (query.isNotEmpty()) {
            {
                IconButton(onClick = { onQueryChange("") }) {
                    LkIcon(R.drawable.ic_lk_xmark_circle_fill, contentDescription = t("chats.search.clear"), size = LkIconSize.Row)
                }
            }
        } else {
            null
        },
        shape = RoundedCornerShape(12.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
            focusedBorderColor = Color.Transparent,
            unfocusedBorderColor = Color.Transparent,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

/**
 * A row with its swipe actions: right (start to end) pins or unpins, left (end
 * to start) archives or unarchives. The row always snaps back — the swipe is
 * a command, not a dismissal — so `confirmValueChange` refuses every settle.
 * Inside a folder the pin swipe acts on the folder's own pins, like the menu.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SwipeableThreadRow(
    row: ConversationListRow,
    menu: RowMenuModel,
    onClick: () -> Unit,
    quietCallOffer: me.lakko.app.calls.QuietCallOffer? = null,
    onAcceptCall: (withVideo: Boolean) -> Unit = {},
    onDeclineCall: () -> Unit = {},
    markArchived: Boolean = true,
    reorder: RowReorder? = null,
) {
    val dismissState = rememberSwipeToDismissBoxState(
        confirmValueChange = { value ->
            when (value) {
                SwipeToDismissBoxValue.StartToEnd -> if (menu.pinEnabled) menu.onPin()
                SwipeToDismissBoxValue.EndToStart -> menu.onFlag(FlagField.Archive)
                SwipeToDismissBoxValue.Settled -> Unit
            }
            false
        },
        positionalThreshold = { total -> total * 0.35f },
    )
    SwipeToDismissBox(
        state = dismissState,
        backgroundContent = {
            val towardsEnd = dismissState.dismissDirection == SwipeToDismissBoxValue.StartToEnd
            val icon = if (towardsEnd) {
                if (row.pinned) R.drawable.ic_lk_pin_slash else R.drawable.ic_lk_pin
            } else if (row.archived) {
                R.drawable.ic_lk_unarchive
            } else {
                R.drawable.ic_lk_archive
            }
            val label = if (towardsEnd) {
                t(if (row.pinned) "chats.action.unpin" else "chats.action.pin")
            } else {
                t(if (row.archived) "chats.action.unarchive" else "chats.action.archive")
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.primaryContainer)
                    .padding(horizontal = 24.dp),
                contentAlignment = if (towardsEnd) Alignment.CenterStart else Alignment.CenterEnd,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LkIcon(
                        icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        size = LkIconSize.Row,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        label,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
        },
    ) {
        // navigation.md 9.2 — the open conversation's row, in a wide window.
        val selected = me.lakko.app.ui.shell.LocalSelectedConversationId.current
            ?.equals(row.id, ignoreCase = true) == true
        Box(
            modifier = Modifier.background(
                if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.background,
            ),
        ) {
            ThreadRow(
                row = row,
                menu = menu,
                onClick = onClick,
                quietCallOffer = quietCallOffer,
                onAcceptCall = onAcceptCall,
                onDeclineCall = onDeclineCall,
                markArchived = markArchived,
                reorder = reorder,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ThreadRow(
    row: ConversationListRow,
    menu: RowMenuModel,
    onClick: () -> Unit,
    quietCallOffer: me.lakko.app.calls.QuietCallOffer? = null,
    onAcceptCall: (withVideo: Boolean) -> Unit = {},
    onDeclineCall: () -> Unit = {},
    markArchived: Boolean = true,
    reorder: RowReorder? = null,
) {
    var menuOpen by rememberSaveable { mutableStateOf(false) }
    Box {
        Column {
            ConversationRowBody(
                row = row,
                modifier = if (reorder == null) {
                    Modifier.combinedClickable(
                        onClick = onClick,
                        onLongClick = { menuOpen = true },
                    )
                } else {
                    // Navigation 2.2.1 — a pin: a tap opens, press and hold
                    // then move drags, press and hold and lift opens the menu.
                    Modifier.pinReorderable(
                        reorder = reorder,
                        onClick = onClick,
                        onOpenMenu = { menuOpen = true },
                    )
                },
                hoverPlaysVideo = true,
                markArchived = markArchived,
            )
            // docs/ux/calls.md section 2.1.1 — the muted conversation's call is
            // answerable from the row, which is where the person is already
            // looking and needs no navigation. Inside the row's own column, so
            // the rows below move down rather than being covered.
            quietCallOffer?.let { offer ->
                me.lakko.app.ui.call.QuietIncomingCallRowActions(
                    offer = offer,
                    // The row's own title: the conversation is named once.
                    callerName = row.title,
                    onAccept = onAcceptCall,
                    onDecline = onDeclineCall,
                )
            }
        }
        RowMenu(expanded = menuOpen, onDismiss = { menuOpen = false }, model = menu)
    }
}

/**
 * The row menu's state for one row in one tab: which pin set Pin acts on,
 * which folders the row is in, and what each item does.
 */
internal class RowMenuModel(
    val row: ConversationListRow,
    /** The tab the row sits in; `null` = All chats. */
    val folder: ChatFolder?,
    private val handlers: RowHandlers,
) {
    /** Pin / Unpin shows on every row: inside a folder it acts on the
     *  folder's own pins, in All chats on the synced pin. A channel's row
     *  offers what a group's does (UX group-and-channel-privacy 12). */
    val showPin: Boolean = true

    /** Pinned in the pin set this tab uses. */
    val pinned: Boolean = row.pinned

    /** UX spec 3.4 — ten pins per folder. */
    val pinEnabled: Boolean = folder == null || pinned || folder.pinned.size < FolderLimits.MAX_PINS

    val showFlags: Boolean = true
    val showFolderItems: Boolean = handlers.foldersEnabled
    val folders: List<ChatFolder> = handlers.folders
    val canCreateFolder: Boolean = handlers.folders.size < FolderLimits.MAX_FOLDERS

    val hasItems: Boolean get() = showPin || showFlags || showFolderItems

    fun onPin() {
        if (folder != null) handlers.onToggleFolderPin(folder, row) else handlers.onToggleFlag(row, FlagField.Pin)
    }

    fun onFlag(field: FlagField) {
        handlers.onToggleFlag(row, field)
    }

    fun isIn(f: ChatFolder): Boolean = handlers.inFolder(f, row)

    /** Whether tapping [f] in the list would pass a hand-list limit. */
    fun blocked(f: ChatFolder): Boolean = blockedState(f) != null

    /** The hand list tapping [f] would pass the limit of, or `null`. */
    fun blockedState(f: ChatFolder): uniffi.lakko_ffi_uniffi.FolderMemberState? {
        val state = membershipToggle(f, row, isIn(f)) ?: return null
        return state.takeIf { membershipToggleBlocked(f, row, it) }
    }

    fun toggle(f: ChatFolder) = handlers.onToggleMembership(f, row, isIn(f))

    fun newFolder() = handlers.onNewFolderWith(row)
}

/**
 * The long-press menu. "Add to folder" is a second step of the same sheet
 * on Android (`docs/ux/chat-folders.md` 5): the folders with a checkmark where
 * the chat is in them, then "New folder...".
 */
@Composable
private fun RowMenu(expanded: Boolean, onDismiss: () -> Unit, model: RowMenuModel) {
    var folderStep by rememberSaveable { mutableStateOf(false) }
    val close = {
        folderStep = false
        onDismiss()
    }
    if (!expanded) return
    // The app's own action sheet (design system: Action sheet). "Add to
    // folder" keeps it open and shows the folders in the same sheet.
    val rows = buildList {
        if (!folderStep) {
            if (model.showPin) {
                add(
                    me.lakko.app.ui.components.LakkoMenuRow(
                        label = t(if (model.pinned) "chats.action.unpin" else "chats.action.pin"),
                        icon = if (model.pinned) R.drawable.ic_lk_pin_slash else R.drawable.ic_lk_pin,
                        disabledReason = if (model.pinEnabled) {
                            null
                        } else {
                            t("folders.pin_limit", emptyMap(), mapOf("count" to FolderLimits.MAX_PINS.toULong()))
                        },
                    ) { model.onPin() },
                )
            }
            if (model.showFlags) {
                add(
                    me.lakko.app.ui.components.LakkoMenuRow(
                        label = t(if (model.row.muted) "chats.action.unmute" else "chats.action.mute"),
                        icon = if (model.row.muted) R.drawable.ic_lk_bell else R.drawable.ic_lk_bell_slash,
                    ) { model.onFlag(FlagField.Mute) },
                )
                add(
                    me.lakko.app.ui.components.LakkoMenuRow(
                        label = t(if (model.row.archived) "chats.action.unarchive" else "chats.action.archive"),
                        icon = if (model.row.archived) R.drawable.ic_lk_unarchive else R.drawable.ic_lk_archive,
                    ) { model.onFlag(FlagField.Archive) },
                )
            }
            if (model.showFolderItems) {
                // With no folders yet it goes straight to the editor, as
                // "New folder..." would.
                val addEnabled = model.folders.isNotEmpty() || model.canCreateFolder
                add(
                    me.lakko.app.ui.components.LakkoMenuRow(
                        label = t("folders.add_to_folder"),
                        icon = R.drawable.ic_lk_folder_plus,
                        disabledReason = if (addEnabled) {
                            null
                        } else {
                            t("folders.limit", emptyMap(), mapOf("count" to FolderLimits.MAX_FOLDERS.toULong()))
                        },
                        keepOpen = model.folders.isNotEmpty(),
                    ) {
                        if (model.folders.isEmpty()) model.newFolder() else folderStep = true
                    },
                )
                val tab = model.folder
                if (tab != null) {
                    add(
                        me.lakko.app.ui.components.LakkoMenuRow(
                            label = t("folders.remove_from_folder"),
                            icon = R.drawable.ic_lk_folder_minus,
                        ) { model.toggle(tab) },
                    )
                }
            }
        } else {
            for (f in model.folders) {
                add(
                    me.lakko.app.ui.components.LakkoMenuRow(
                        label = f.name,
                        icon = null,
                        // A folder whose hand list is full says which limit,
                        // as the folder editor's picker does.
                        disabledReason = when (model.blockedState(f)) {
                            uniffi.lakko_ffi_uniffi.FolderMemberState.INCLUDED ->
                                t("folders.picker.limit_include", emptyMap(), mapOf("count" to FolderLimits.MAX_HAND.toULong()))
                            uniffi.lakko_ffi_uniffi.FolderMemberState.EXCLUDED ->
                                t("folders.picker.limit_exclude", emptyMap(), mapOf("count" to FolderLimits.MAX_HAND.toULong()))
                            else -> null
                        },
                        checked = model.isIn(f),
                    ) { model.toggle(f) },
                )
            }
            add(
                me.lakko.app.ui.components.LakkoMenuRow(
                    label = t("folders.new_ellipsis"),
                    icon = R.drawable.ic_lk_folder_plus,
                    section = 1,
                    disabledReason = if (model.canCreateFolder) {
                        null
                    } else {
                        t("folders.limit", emptyMap(), mapOf("count" to FolderLimits.MAX_FOLDERS.toULong()))
                    },
                ) { model.newFolder() },
            )
        }
    }
    me.lakko.app.ui.components.LakkoMenu(rows = rows, onDismissRequest = close, separators = folderStep)
}

/**
 * The one row shape, drawn identically for all three kinds
 * (`docs/ux/navigation.md` section 2.1): same avatar treatment, same title,
 * same second line, same trailing column. Nothing here says which kind a row
 * is: a channel's flags are the synced flags under its channel id and its
 * badge is its count of new posts.
 */
@Composable
internal fun ConversationRowBody(
    row: ConversationListRow,
    modifier: Modifier = Modifier,
    /** UX profile-screen section 7: in the chat list a profile video plays
     *  while a pointer hovers the row; pickers keep the still. */
    hoverPlaysVideo: Boolean = false,
    /** Navigation 2.2 — dim an archived row and mark it with the archive
     *  glyph; `false` inside the archive, where every row is archived. */
    markArchived: Boolean = true,
) {
    val (hover, playVideo) = me.lakko.app.ui.components.rememberRowHoverPlaysVideo(hoverPlaysVideo)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .then(hover)
            .fillMaxWidth()
            .alpha(if (row.archived && markArchived) 0.6f else 1f)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        LakkoAvatar(
            name = row.title,
            seed = row.id,
            size = 40.dp,
            group = row.kind != ConversationRowKind.CHAT,
            personKey = me.lakko.app.ui.components.personKeyBytes(row.peerKeyB64.takeIf { row.kind == ConversationRowKind.CHAT }),
            groupIdHex = row.id.takeIf { row.kind != ConversationRowKind.CHAT },
            playVideo = playVideo,
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = row.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = if (row.unread > 0) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (row.time != null) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = row.time,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (row.unread > 0) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                    )
                }
            }
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                row.previewThumb?.let { thumb ->
                    RowPreviewThumb(thumb)
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    text = row.preview,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (row.muted) {
                    Spacer(Modifier.width(6.dp))
                    LkIcon(
                        R.drawable.ic_lk_bell_slash_fill,
                        contentDescription = t("chats.row.muted"),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        size = LkIconSize.Mark,
                    )
                }
                if (row.pinned) {
                    Spacer(Modifier.width(6.dp))
                    LkIcon(
                        R.drawable.ic_lk_pin_fill,
                        contentDescription = t("chats.row.pinned"),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        size = LkIconSize.Mark,
                    )
                }
                if (row.archived && markArchived) {
                    Spacer(Modifier.width(6.dp))
                    LkIcon(
                        R.drawable.ic_lk_archive_fill,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        size = LkIconSize.Mark,
                    )
                }
                // reactions-and-emoji section 12 — a small heart beside the
                // badge while others' reactions to own messages are unseen.
                val unseenVersion by me.lakko.app.chat.UnseenReactions.version.collectAsStateWithLifecycle()
                val unseen = remember(unseenVersion, row.id) {
                    row.kind != ConversationRowKind.CHANNEL && me.lakko.app.chat.UnseenReactions.any(row.id)
                }
                if (unseen) {
                    Spacer(Modifier.width(6.dp))
                    LkIcon(
                        R.drawable.ic_lk_heart_fill,
                        contentDescription = t("chats.row.unseen_reactions"),
                        tint = MaterialTheme.colorScheme.primary,
                        size = LkIconSize.Mark,
                    )
                }
                if (row.unread > 0) {
                    Spacer(Modifier.width(6.dp))
                    UnreadBadge(count = row.unread, muted = row.muted)
                }
            }
        }
    }
}

@Composable
internal fun UnreadBadge(count: Int, muted: Boolean) {
    val label = if (count > 99) t("chats.row.unread_overflow") else count.toString()
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(
                if (muted) {
                    MaterialTheme.colorScheme.surfaceVariant
                } else {
                    MaterialTheme.colorScheme.primary
                },
            )
            .padding(horizontal = 7.dp, vertical = 2.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (muted) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.onPrimary
            },
        )
    }
}

@Composable
private fun EmptyPanel(onStart: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            LkIcon(
                R.drawable.ic_lk_bubbles,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                size = LkIconSize.Empty,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = t("chats.empty.title"),
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = onStart) { Text(t("chats.empty.action")) }
        }
    }
}

/** The empty list of a device restored with no other device left
 *  (`docs/ux/identity-recovery.md` 7.2). Not a loading state: no spinner. */
@Composable
private fun RestoredChatsPanel(onOpenContacts: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = t("chats.restored.card"),
                style = MaterialTheme.typography.bodyLarge,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = onOpenContacts) { Text(t("nav.contacts")) }
        }
    }
}

/** Nothing local matched and no people search is wired: say so. */
@Composable
private fun NoMatchPanel() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = t("chats.search.no_results"),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** The newest post of a channel's log, its text cut to its first non-blank
 *  line; `null` when the device holds none, or the newest has neither text
 *  nor attachments (docs/ux/navigation.md section 2). */
internal fun channelLastPost(slot: me.lakko.app.feed.ChannelPostSlot?): me.lakko.app.feed.PersistedChannelPost? {
    val newest = slot?.posts?.maxByOrNull { it.cursor } ?: return null
    val line = newest.text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
    if (line.isEmpty() && newest.media.isEmpty()) return null
    return newest.copy(text = line)
}

/** When a channel row stands in the list: its newest real post's time (the
 *  channel-post log holds text posts only), else when the channel was added.
 *  Never a raw server row's, which may be a ban list or a metadata record. */
internal fun channelRowActivityMs(newest: me.lakko.app.feed.PersistedChannelPost?, addedAtMs: Long): Long =
    newest?.serverTsMs ?: addedAtMs

/** A channel row's second line for its newest post, in a group row's words:
 *  the text, else the attachment's kind ("Photo", "File", "GIF", "Voice
 *  message", "Video message", "Photo and 2 more"); `null` when it has none. */
internal fun channelRowPreviewLine(
    post: me.lakko.app.feed.PersistedChannelPost,
    strings: me.lakko.app.l10n.Strings = me.lakko.app.l10n.Localization.strings.value,
): String? = previewLine(
    text = post.text,
    attachments = post.media.map { PreviewAttachment(it.kind, it.mime) },
    deleted = false,
    author = null,
    strings = strings,
).takeIf { it.isNotEmpty() }
