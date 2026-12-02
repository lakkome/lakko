// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.ui.contacts

import kotlinx.coroutines.launch
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.lakko.app.contacts.GeneratedInvite
import me.lakko.app.l10n.joinFacts
import me.lakko.app.l10n.t
import me.lakko.app.l10n.text
import me.lakko.app.contacts.IncomingContactRequest
import me.lakko.app.contacts.PendingContacts
import me.lakko.app.contacts.SentContactRequest
import me.lakko.app.auth.base64Encode
import me.lakko.app.discovery.ActiveInvite
import me.lakko.app.profile.ProfileDirectory
import me.lakko.app.profile.ResolvedName
import me.lakko.app.profile.requestSenderLabel
import me.lakko.app.ui.chat.PeopleSearchSection
import me.lakko.app.ui.components.LakkoAvatar
import me.lakko.app.R
import me.lakko.app.ui.components.LkIcon
import me.lakko.app.ui.components.LkIconSize

/**
 * The Contacts tab — docs/ux/client-redesign.md section 5.3.
 *
 * Top bar with the title, a search field and one add action whose menu holds
 * Share invite link and Scan QR code (a scanned `/i/`, `/g/` or `/c/` link
 * takes the route an opened app link takes; an invite link's own QR is shown
 * from its row in the Invite links sheet). The search field is
 * the one people search of `docs/ux/who-can-find-me.md` section 6.1: it
 * filters the contacts and, from 3 characters, asks the network for people
 * on its own, listed under **People** with **Add contact** on each row.
 * Below: a Requests section (incoming rows with Accept and Decline; sent
 * requests collapsed under "Sent"), then the alphabetical contact list with
 * sticky letter headers. Pull-to-refresh runs the same inbox poll the screen
 * already runs continuously.
 *
 * Invite links are managed in an "Invite links" sheet (create with the
 * defaults, copy, QR code, edit while unshared, delete).
 *
 * Call links are not here at all. They were, briefly, and the create-a-link
 * form that held them is gone from every screen: a link now belongs to a call
 * that is already happening and is offered from inside it
 * (`docs/ux/call-links.md` sections 1 and 6).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
public fun ContactsScreen(
    viewModel: ContactsViewModel,
    /** Open a contact's detail by its route key (base64url signature key).
     *  `null` makes a row open the chat directly when it has one (tests). */
    onOpenContact: ((key: String) -> Unit)? = null,
    /** Open the 1x1 chat for an accepted contact (fallback when
     *  [onOpenContact] is not wired). */
    onOpenChat: ((groupIdHex: String) -> Unit)? = null,
    /** ADR-0079 — open the chat with a person added through their invite
     *  link whose app has not answered yet (by account id hex). */
    onOpenPendingChat: ((accountIdHex: String) -> Unit)? = null,
    /** `docs/ux/who-can-find-me.md` section 6.1 — people under the search
     *  field, local and network; `null` filters the contacts only (tests). */
    peopleSearch: me.lakko.app.search.PeopleSearchService? = null,
    /** A Lakko `/i/`, `/g/` or `/c/` link read off a scanned QR code, handed
     *  to the same intake an opened app link uses; `null` hides Scan QR code
     *  (tests). */
    onScannedLink: ((me.lakko.app.contacts.LakkoLink) -> Unit)? = null,
    /** ADR-0087 phase B — the channel state and client a private channel
     *  link's revoke uses to delete its invite key; `null` deletes the ledger
     *  row and the record only (tests). */
    channelsState: me.lakko.app.channels.ChannelsUiState? = null,
    channelsClient: me.lakko.app.channels.ChannelsClient? = null,
    /** `docs/ux/navigation.md` 9.2 — in a wide window the invite links
     *  panel opens in the content column instead of a sheet; `null` keeps
     *  the sheet (a narrow window, tests). */
    onOpenInviteLinks: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    // ADR-0099 section 4 - a suspended account adds no contacts.
    val suspendedReadOnly by me.lakko.app.auth.SuspensionGate.readOnly.collectAsStateWithLifecycle()
    // ADR-0048 — every name on this screen comes from the one resolver; the
    // version flow recomposes a row in place when a profile arrives or a
    // username verifies.
    val appContext = LocalContext.current.applicationContext
    val directory = remember(appContext) { ProfileDirectory.get(appContext) }
    val nameVersion by directory.version.collectAsStateWithLifecycle()
    val context = LocalContext.current

    // Refresh on arrival only. The continuous long poll moved to the session
    // root (`SessionRoot` in `MainActivity`), because the account mailbox
    // carries contact requests, acknowledgements and the Welcome that makes a
    // peer's 1x1 chat appear — none of which may wait for this screen to be
    // open. Two continuous readers would race the repository's single cursor,
    // so this one is a one-shot.
    LaunchedEffect(Unit) {
        viewModel.onRefreshClicked()
    }

    // navigation.md 9.4 — the search, the open menu and sheets are kept
    // across a width change (the list moves between the two layouts).
    var query by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var menuOpen by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var inviteSheetOpen by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var scanSheetOpen by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var sentExpanded by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }

    // docs/ux/who-can-find-me.md section 6.1 — the field asks the network on
    // its own (3 characters, 500 ms after the last keystroke).
    val scope = rememberCoroutineScope()
    val peopleSession = remember(peopleSearch, scope) { peopleSearch?.session(scope) }
    LaunchedEffect(query, peopleSession) { peopleSession?.onQuery(query) }

    // A sheet left open in a narrow window moves to the content column when
    // the window widens (navigation.md 9.4).
    LaunchedEffect(inviteSheetOpen, onOpenInviteLinks) {
        if (inviteSheetOpen && onOpenInviteLinks != null) {
            inviteSheetOpen = false
            onOpenInviteLinks()
        }
    }
    if (inviteSheetOpen && onOpenInviteLinks == null) {
        InviteLinksFor(
            viewModel = viewModel,
            onDismiss = { inviteSheetOpen = false },
            channelsState = channelsState,
            channelsClient = channelsClient,
            asPage = false,
        )
    }
    if (scanSheetOpen && onScannedLink != null) {
        ScanLinkSheet(
            onLink = { link ->
                scanSheetOpen = false
                onScannedLink(link)
            },
            onDismiss = { scanSheetOpen = false },
        )
    }

    // The rows of the alphabetical list: resolved, filtered, sectioned.
    // Defensive: rows persisted before the accept path deduplicated by key
    // may still hold one person twice, and LazyColumn keys must be unique.
    val accepted = state.accepted.distinctBy { contactRouteKey(it.request.fromPubkey) }
    // ADR-0079 section 4 — a person added through their invite link is listed
    // at once, under the name the link states, mixed in alphabetically.
    val invitedAll by viewModel.invited.collectAsStateWithLifecycle()
    val invited = remember(invitedAll, accepted) {
        PendingContacts.shown(invitedAll, accepted.mapTo(HashSet()) { base64Encode(it.request.fromPubkey) })
    }
    val unnamed = t("invite.contact.page.unnamed")
    // UX 16.11 - rows of accounts that started over read so under the name.
    val startedOverKeys by viewModel.startedOverKeys.collectAsStateWithLifecycle()
    val sections = remember(accepted, invited, nameVersion, query, unnamed, startedOverKeys) {
        val rows = accepted.map { c ->
            val resolved = directory.resolve(c.request.fromPubkey)
            ContactRowModel(
                key = contactRouteKey(c.request.fromPubkey),
                name = resolved.primary,
                username = resolved.verifiedUsername,
                placeholder = resolved.isPlaceholder,
                startedOver = base64Encode(c.request.fromPubkey) in startedOverKeys,
            )
        } + invited.map { p ->
            // ADR-0098 — a pending contact whose account was deleted is
            // `Deleted account`, with no stated name or username.
            val deleted = directory.isDeleted(p.signaturePubkeyB64)
            val stated = if (deleted) me.lakko.app.profile.DELETED_ACCOUNT_NAME else PendingContacts.name(p)
            ContactRowModel(
                key = INVITED_ROW_PREFIX + p.accountIdHex,
                name = stated ?: unnamed,
                username = if (deleted) null else p.username.ifEmpty { null },
                placeholder = stated == null,
                personKey = p.signaturePubkeyB64,
            )
        }
        contactSections(filterContacts(rows, query))
    }
    val byKey = remember(accepted) { accepted.associateBy { contactRouteKey(it.request.fromPubkey) } }
    // UX who-can-find-me 6.1 — **Open** on a people row opens the conversation
    // (the contact's page when there is none yet).
    val openPerson: (String) -> Unit = { keyB64 ->
        val key = runCatching { java.util.Base64.getDecoder().decode(keyB64) }.getOrNull()
        val contact = key?.let { k -> accepted.firstOrNull { it.request.fromPubkey.contentEquals(k) } }
        val chat = contact?.let(viewModel::chatOf)
        when {
            chat != null && onOpenChat != null -> onOpenChat(chat)
            key != null && onOpenContact != null -> onOpenContact(contactRouteKey(key))
        }
    }
    // The people the filter lists above the People part, contacts and pending
    // contacts alike; the People part leaves them out.
    val listedKeys = remember(sections, byKey) {
        listedPersonKeys(sections) { rowKey -> byKey[rowKey]?.let { base64Encode(it.request.fromPubkey) } }
    }
    val pendingAll = remember(state.pending) { sortRequestsNewestFirst(state.pending) { it.messageId } }
    // ADR-0099 step 4 / UX 3 — a request held from before its sender's
    // suspension leaves the list once the moderation log confirms it; the
    // list shows at once and an unknown standing keeps the request.
    val pendingKeys = remember(pendingAll) {
        pendingAll.mapTo(HashSet()) { java.util.Base64.getEncoder().encodeToString(it.fromPubkey) }
    }
    val suspendedRequesters by me.lakko.app.ui.suspension.rememberSuspendedAmong(pendingKeys)
    val pending = remember(pendingAll, suspendedRequesters) {
        me.lakko.app.contacts.shownPendingRequests(pendingAll, suspendedRequesters)
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(t("nav.contacts")) },
                actions = {
                    if (!suspendedReadOnly) Box {
                        IconButton(onClick = { menuOpen = true }) {
                            LkIcon(R.drawable.ic_lk_person_plus, contentDescription = t("contacts.list.add"))
                        }
                        if (menuOpen) {
                            me.lakko.app.ui.components.LakkoMenu(
                                rows = buildList {
                                    add(
                                        me.lakko.app.ui.components.LakkoMenuRow(t("contacts.add.share_invite"), R.drawable.ic_lk_link) {
                                            if (onOpenInviteLinks != null) onOpenInviteLinks() else inviteSheetOpen = true
                                        },
                                    )
                                    if (onScannedLink != null) {
                                        add(
                                            me.lakko.app.ui.components.LakkoMenuRow(t("contacts.scan_qr"), R.drawable.ic_lk_qrcode_scan) {
                                                scanSheetOpen = true
                                            },
                                        )
                                    }
                                },
                                onDismissRequest = { menuOpen = false },
                                separators = false,
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = state.refreshing,
            onRefresh = viewModel::onRefreshClicked,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            if (state.requiresReauth) {
                ReauthPanel()
                return@PullToRefreshBox
            }
            val nothingAtAll = accepted.isEmpty() && invited.isEmpty() && pending.isEmpty() && state.sent.isEmpty()
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                item(key = "search") {
                    SearchField(
                        query = query,
                        onQueryChange = { query = it },
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
                if (state.acceptDeletedNotice) {
                    // ADR-0098 / UX section 3 — an Accept whose requester's
                    // account was deleted: the card is gone, one line says why.
                    item(key = "accept-deleted") {
                        Text(
                            text = t("person.deleted.body"),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                }
                state.refreshError?.let { inboxError ->
                    // The transport detail stays out of the copy (UX section 6);
                    // the sentence follows the error's kind (ADR-0061 section 6).
                    item(key = "refresh-error") {
                        Text(
                            text = t(inboxError.key),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                }

                // who-can-find-me.md section 6.1, "One list": while a text is
                // typed the field shows one list with no headings, so the
                // request blocks and the letter headers step aside.
                val oneList = query.isNotBlank()
                if (pending.isNotEmpty() && !oneList) {
                    item(key = "requests-header") { SectionTitle(t("contacts.list.requests")) }
                    items(pending.distinctBy { it.messageId }, key = { "req-${it.messageId}" }) { req ->
                        RequestRow(
                            req = req,
                            name = nameVersion.let { directory.resolve(req.fromPubkey) },
                            accepting = req.messageId in state.acceptingIds,
                            acceptFailed = req.messageId in state.acceptFailedIds,
                            via = viaGroupLine(req.viaGroupIdHex, req.viaGroupIdHex?.let(viewModel::groupNameOf)),
                            onAccept = { viewModel.onAcceptClicked(req.messageId) },
                            onDecline = { viewModel.onDeclineClicked(req.messageId) },
                            // ADR-0099 — Block and Report, behind the row's overflow.
                            onBlock = {
                                val key = java.util.Base64.getEncoder().encodeToString(req.fromPubkey)
                                val shown = nameVersion.let { directory.resolve(req.fromPubkey) }
                                me.lakko.app.ui.moderation.ModerationRequests.askBlock(
                                    me.lakko.app.ui.moderation.BlockRequest(key, shown.primary),
                                )
                            },
                            onReport = {
                                val key = java.util.Base64.getEncoder().encodeToString(req.fromPubkey)
                                val shown = nameVersion.let { directory.resolve(req.fromPubkey) }
                                me.lakko.app.ui.moderation.ModerationRequests.openReport(
                                    me.lakko.app.ui.moderation.ReportRequest(
                                        me.lakko.app.moderation.contactRequestReportSubject(
                                            requesterKeyB64 = key,
                                            name = shown.primary,
                                            requestWire = req.wire,
                                        ),
                                    ),
                                )
                            },
                        )
                    }
                }

                if (state.sent.isNotEmpty() && !oneList) {
                    item(key = "sent-header") {
                        SentHeader(
                            count = state.sent.size,
                            expanded = sentExpanded,
                            onToggle = { sentExpanded = !sentExpanded },
                        )
                    }
                    if (sentExpanded) {
                        items(state.sent.distinctBy { it.messageId }, key = { "sent-${it.messageId}" }) { s ->
                            SentRow(s, onDismiss = { viewModel.onDismissSentClicked(s) })
                        }
                    }
                }

                if (nothingAtAll && query.isBlank()) {
                    item(key = "empty") {
                        EmptyState(
                            onAdd = if (suspendedReadOnly) {
                                null
                            } else {
                                { if (onOpenInviteLinks != null) onOpenInviteLinks() else inviteSheetOpen = true }
                            },
                        )
                    }
                } else if (sections.isEmpty() && query.isNotBlank()) {
                    item(key = "no-match") {
                        if (peopleSearch != null && peopleSession != null) {
                            PeopleSearchSection(
                                query = query,
                                service = peopleSearch,
                                session = peopleSession,
                                conversationMatches = 0,
                                onOpenChannel = { _, _ -> },
                                onOpenContact = openPerson,
                                noLocalMatchKey = "search.nothing_found",
                                excludeKeysB64 = listedKeys,
                            )
                        } else {
                            Text(
                                t("contacts.list.no_match"),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    }
                } else {
                    if ((pending.isNotEmpty() || state.sent.isNotEmpty()) && !oneList) {
                        item(key = "contacts-header") { SectionTitle(t("nav.contacts")) }
                    }
                    for (section in sections) {
                        if (!oneList) stickyHeader(key = "letter-${section.letter}") { LetterHeader(section.letter) }
                        items(section.rows, key = { "c-${it.key}" }) { row ->
                            val contact = byKey[row.key]
                            // ADR-0098 section 2 — a visible row: the directory
                            // is asked about the person when a check is due.
                            val rowPersonKey = contact?.let { base64Encode(it.request.fromPubkey) } ?: row.personKey
                            LaunchedEffect(rowPersonKey) { rowPersonKey?.let(directory::noteOnScreen) }
                            ContactRow(
                                row = row,
                                onClick = {
                                    when {
                                        row.key.startsWith(INVITED_ROW_PREFIX) ->
                                            onOpenPendingChat?.invoke(row.key.removePrefix(INVITED_ROW_PREFIX))
                                        onOpenContact != null -> onOpenContact(row.key)
                                        onOpenChat != null && contact?.let(viewModel::chatOf) != null ->
                                            contact.let(viewModel::chatOf)?.let(onOpenChat)
                                    }
                                },
                            )
                        }
                    }
                    if (query.isNotBlank() && peopleSearch != null && peopleSession != null) {
                        item(key = "people") {
                            PeopleSearchSection(
                                query = query,
                                service = peopleSearch,
                                session = peopleSession,
                                conversationMatches = sections.sumOf { it.rows.size },
                                onOpenChannel = { _, _ -> },
                                onOpenContact = openPerson,
                                noLocalMatchKey = null,
                                excludeKeysB64 = listedKeys,
                            )
                        }
                    }
                    item(key = "tail") { Spacer(Modifier.height(24.dp)) }
                }
            }
        }
    }
}

// =============================================================================
// List pieces
// =============================================================================

/** The row key prefix of a pending contact (ADR-0079); a contact's key is a
 *  base64url signature key, which never contains `:`. */
private const val INVITED_ROW_PREFIX = "invited:"

@Composable
private fun SearchField(query: String, onQueryChange: (String) -> Unit, modifier: Modifier = Modifier) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        LkIcon(
            R.drawable.ic_lk_search,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            size = LkIconSize.Row,
        )
        Spacer(Modifier.width(8.dp))
        androidx.compose.foundation.text.BasicTextField(
            value = query,
            onValueChange = onQueryChange,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary),
            decorationBox = { inner ->
                Box(modifier = Modifier.padding(vertical = 8.dp)) {
                    if (query.isEmpty()) {
                        Text(
                            t("contacts.list.search"),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    inner()
                }
            },
            modifier = Modifier.weight(1f),
        )
        if (query.isNotEmpty()) {
            IconButton(onClick = { onQueryChange("") }, modifier = Modifier.size(32.dp)) {
                LkIcon(
                    R.drawable.ic_lk_xmark_circle_fill,
                    contentDescription = t("chats.search.clear"),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    size = LkIconSize.Row,
                )
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
    )
}

@Composable
private fun LetterHeader(letter: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Text(
            text = letter,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ContactRow(row: ContactRowModel, onClick: () -> Unit) {
    // UX profile-screen section 7: a contacts list row plays a profile video
    // while a pointer hovers it; a finger never counts as hovering.
    val (hover, playVideo) = me.lakko.app.ui.components.rememberRowHoverPlaysVideo()
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .then(hover)
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        LakkoAvatar(
            name = row.name,
            seed = row.key,
            size = 40.dp,
            personKey = me.lakko.app.ui.components.personKeyBytes(row.personKey ?: row.key),
            playVideo = playVideo,
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(row.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            when (val line = contactRowSecondLine(row)) {
                is ContactRowSecondLine.Username -> Text(
                    "@${line.username}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ContactRowSecondLine.StartedOver -> Text(
                    t("contacts.started_over.row"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                null -> Unit
            }
        }
    }
}

@Composable
private fun RequestRow(
    req: IncomingContactRequest,
    name: ResolvedName,
    accepting: Boolean,
    acceptFailed: Boolean,
    via: ViaLine?,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
    onBlock: () -> Unit = {},
    onReport: () -> Unit = {},
) {
    var overflow by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    // The resolver's "Someone" placeholder is a data value; the screen says it in the interface language.
    val title = if (name.isPlaceholder) t("contacts.request.someone") else requestSenderLabel(name)
    // UX profile-screen section 7: every contacts list row plays a profile
    // video while a pointer hovers it.
    val (hover, playVideo) = me.lakko.app.ui.components.rememberRowHoverPlaysVideo()
    Column(
        modifier = Modifier
            .then(hover)
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            LakkoAvatar(
                name = if (name.isPlaceholder) "?" else name.primary,
                seed = contactRouteKey(req.fromPubkey),
                size = 40.dp,
                personKey = req.fromPubkey,
                playVideo = playVideo,
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                Text(
                    t("contacts.request.no_intro"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // UX 16.11 - the keys of a person this device knows changed
                // and nothing they set up before confirms it is them.
                if (req.startedOverNote) {
                    Text(
                        t("contacts.started_over.request_note"),
                        style = MaterialTheme.typography.bodySmall,
                        color = me.lakko.app.ui.auth.lakkoWarningColor(),
                    )
                }
                // `docs/ux/who-can-find-me.md` 6.4 — where it came from.
                via?.let { line ->
                    Text(
                        if (line.groupName != null) t(line.key, mapOf("group" to line.groupName)) else t(line.key),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (!req.intro.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = req.intro,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(start = 52.dp),
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(start = 52.dp),
        ) {
            // ADR-0099 section 4 - accepting adds a contact: not while suspended.
            val acceptReadOnly by me.lakko.app.auth.SuspensionGate.readOnly.collectAsStateWithLifecycle()
            if (!acceptReadOnly) Button(onClick = onAccept, enabled = !accepting) { Text(t(acceptButtonKey(acceptFailed))) }
            OutlinedButton(onClick = onDecline, enabled = !accepting) { Text(t("contacts.request.decline")) }
            androidx.compose.foundation.layout.Box {
                androidx.compose.material3.IconButton(onClick = { overflow = true }) {
                    me.lakko.app.ui.components.LkIcon(
                        me.lakko.app.R.drawable.ic_lk_ellipsis,
                        contentDescription = t("common.more_options"),
                    )
                }
                if (overflow) {
                    me.lakko.app.ui.components.LakkoMenu(
                        rows = listOf(
                            me.lakko.app.ui.components.LakkoMenuRow(t("report.action"), icon = null, danger = true) { onReport() },
                            me.lakko.app.ui.components.LakkoMenuRow(t("block.action"), icon = null, danger = true) { onBlock() },
                        ),
                        onDismissRequest = { overflow = false },
                        separators = false,
                    )
                }
            }
        }
        if (acceptFailed) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = t("contacts.request.accept_failed"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = 52.dp),
            )
        }
    }
}

@Composable
private fun SentHeader(count: Int, expanded: Boolean, onToggle: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text(
            text = t("contacts.list.sent", mapOf("count" to count.toString())),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f),
        )
        LkIcon(
            icon = if (expanded) R.drawable.ic_lk_chevron_up else R.drawable.ic_lk_chevron_down,
            contentDescription = if (expanded) t("common.collapse") else t("common.expand"),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            size = LkIconSize.Row,
        )
    }
}

@Composable
private fun SentRow(s: SentContactRequest, onDismiss: () -> Unit) {
    val (hover, playVideo) = me.lakko.app.ui.components.rememberRowHoverPlaysVideo()
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .then(hover)
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        val text = sentRowText(s.recipientName, s.recipientUsername)
        LakkoAvatar(
            name = text.title.trimStart('@'),
            seed = s.recipientAccountIdB64,
            size = 40.dp,
            personKey = me.lakko.app.ui.components.personKeyBytes(s.recipientKeyB64),
            playVideo = playVideo,
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text.title, style = MaterialTheme.typography.bodyLarge)
            text.username?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                t("contacts.list.sent_waiting"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // UX 16.11 - the new account of a person who started over: the
            // same note as on an incoming request from it.
            if (s.startedOverNote) {
                Text(
                    t("contacts.started_over.request_note"),
                    style = MaterialTheme.typography.bodySmall,
                    color = me.lakko.app.ui.auth.lakkoWarningColor(),
                )
            }
        }
        val dismissLabel = t("contacts.list.sent_dismiss")
        TextButton(
            onClick = onDismiss,
            modifier = Modifier.semantics { contentDescription = dismissLabel },
        ) { Text(t("common.dismiss")) }
    }
}

@Composable
private fun EmptyState(onAdd: (() -> Unit)?) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 48.dp),
    ) {
        LkIcon(
            R.drawable.ic_lk_person_circle_plus,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            size = LkIconSize.Empty,
        )
        Spacer(Modifier.height(12.dp))
        Text(t("contacts.list.empty.title"), style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(4.dp))
        Text(
            t("contacts.list.empty.body"),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
        if (onAdd != null) {
            Spacer(Modifier.height(12.dp))
            Button(onClick = onAdd) { Text(t("contacts.add.share_invite")) }
        }
    }
}

@Composable
private fun ReauthPanel() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = 32.dp),
        verticalArrangement = Arrangement.Top,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = t("chat.reauth.title"),
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = t("contacts.reauth.body"),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// =============================================================================
// Invite links — bottom sheet
// =============================================================================

private fun GeneratedInvite.toRow(): InviteLinkRow = InviteLinkRow(
    slug = blobIdSlug,
    url = url,
    label = label,
    createdAtMs = createdAtMs,
    expiryMs = expiryMs,
    maxUses = maxUses,
    fromSession = true,
)

private fun ActiveInvite.toRow(heldUrls: Map<String, String>): InviteLinkRow = InviteLinkRow(
    slug = blobIdSlug,
    // Sealed links: the server list carries no link secret. A link this device
    // created kept its secret (UX 5.3), so it is shareable; one created on
    // another device is not.
    url = heldUrls[blobIdSlug],
    label = label,
    createdAtMs = createdAtMs,
    expiryMs = expiryMs,
    maxUses = maxUses,
    fromSession = false,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InviteLinksSheet(
    state: ContactsUiState,
    /** The synced record of each row by slug (UX section 9): the pencil and
     *  the confirmation before Delete. */
    linkSync: Map<String, InviteLinkSync>,
    onLoad: () -> Unit,
    onCreate: () -> Unit,
    onSaveEdit: (slug: String, InviteCreateParams, onSaved: () -> Unit) -> Unit,
    onCopy: (InviteLinkRow, String) -> Unit,
    onDelete: (InviteLinkRow) -> Unit,
    onDismiss: () -> Unit,
    groupLinks: List<uniffi.lakko_ffi_uniffi.LinkRecord> = emptyList(),
    channelsState: me.lakko.app.channels.ChannelsUiState? = null,
    channelsClient: me.lakko.app.channels.ChannelsClient? = null,
    /** Drawn as a page (the wide content column) rather than a sheet. */
    asPage: Boolean = false,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    // The server's list loads when the sheet opens; there is no Refresh button.
    LaunchedEffect(Unit) { onLoad() }
    val rows = remember(state.outstandingInvites, state.activeInvites, state.activeInviteUrls, linkSync) {
        mergeInviteLinkRows(
            session = state.outstandingInvites.map { it.toRow() },
            server = state.activeInvites.map { it.toRow(state.activeInviteUrls) },
            sync = linkSync,
        )
    }
    val now = remember(rows) { System.currentTimeMillis() }
    val language = me.lakko.app.l10n.LocalStrings.current.language
    // The created fact carries the time too: words in the interface
    // language, order and clock from the device (localization.md 5).
    // The link whose terms are open (UX section 9), and the form's state.
    var editingSlug by remember { mutableStateOf<String?>(null) }
    var form by remember { mutableStateOf(InviteCreateForm()) }
    var qrUrl by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf<InviteLinkRow?>(null) }
    qrUrl?.let { url -> InviteQrSheet(url = url, onDismiss = { qrUrl = null }) }
    confirmDelete?.let { row ->
        // A Lakko dialog, never a system alert (UX section 9).
        me.lakko.app.ui.components.LakkoDialog(
            onDismissRequest = { confirmDelete = null },
            title = t("invite.links.delete_confirm_title"),
            body = t("invite.links.delete_confirm_body"),
            confirm = me.lakko.app.ui.components.LakkoDialogAction(
                t("common.delete"),
                me.lakko.app.ui.components.LakkoDialogTone.Danger,
            ) {
                confirmDelete = null
                onDelete(row)
            },
        )
    }
    val panel: @Composable () -> Unit = {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // As a page the title is in the top bar.
            if (!asPage) Text(t("contacts.invite_links.title"), style = MaterialTheme.typography.titleLarge)
            Text(
                t("invite.links.desc"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val error = state.inviteError ?: state.activeInvitesError
            if (error != null) {
                Text(error.text(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            } else {
                state.inviteNotice?.let { notice ->
                    Text(notice.text(), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
                }
            }
            val editing = editingSlug
            // While the form is open it takes the list's place, so the whole
            // form stays on screen above the keyboard.
            if (editing != null) {
                InviteCreateFormView(
                    form = form,
                    onChange = { form = it },
                    busy = state.generatingInvite,
                    onCreate = { params ->
                        onSaveEdit(editing, params) {
                            editingSlug = null
                            form = InviteCreateForm()
                        }
                    },
                    onCancel = {
                        editingSlug = null
                        form = InviteCreateForm()
                    },
                    modifier = Modifier.weight(1f, fill = false),
                    title = t("invite.links.edit_title"),
                    note = t("invite.links.edit_note"),
                    submitLabel = t("common.save"),
                    busyLabel = t("common.saving"),
                )
            } else if (state.loadingActiveInvites && rows.isEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(t("common.loading"), style = MaterialTheme.typography.bodySmall)
                }
            } else if (rows.isEmpty() && state.activeInvitesLoaded) {
                Text(
                    t("invite.links.empty"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (editing == null && groupLinks.isNotEmpty()) GroupLinksSection(groupLinks, channelsState, channelsClient)
            if (editing == null) LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
            ) {
                items(rows, key = { it.slug }) { row ->
                    val meta = joinFacts(
                        buildList {
                            row.createdAtMs?.let {
                                add(t("invite.links.created", mapOf("date" to me.lakko.app.l10n.DeviceFormats.mediumDateTime(it, language))))
                            }
                            add(describeInviteExpiry(row.expiryMs, now).text())
                            add(describeInviteLimit(row.maxUses).text())
                        },
                    )
                    val share = inviteRowShare(row)
                    val shareUrl = (share as? InviteRowShare.Shareable)?.url
                    val sync = linkSync[row.slug]
                    val idle = state.revokingActiveInviteSlug == null && !state.generatingInvite
                    LinkRow(
                        title = inviteRowTitle(row),
                        meta = meta,
                        note = if (share is InviteRowShare.CreatedElsewhere) INVITE_CREATED_ELSEWHERE_COPY.text() else null,
                        onCopy = shareUrl?.let { url -> { onCopy(row, url) } },
                        onShowQr = shareUrl?.let { url -> { qrUrl = url } },
                        trailing = {
                            // The pencil only while nobody can hold the link.
                            if (inviteRowEditable(sync)) {
                                IconButton(
                                    onClick = {
                                        form = inviteFormFromTerms(
                                            label = row.label,
                                            expiryMs = row.expiryMs,
                                            mintedAtMs = row.createdAtMs,
                                            maxUses = row.maxUses,
                                        )
                                        editingSlug = row.slug
                                    },
                                    enabled = idle,
                                ) {
                                    LkIcon(R.drawable.ic_lk_pencil, contentDescription = t("invite.links.edit"), size = LkIconSize.Row)
                                }
                            }
                            if (state.revokingActiveInviteSlug == row.slug) {
                                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                }
                            } else {
                                IconButton(
                                    onClick = {
                                        if (inviteDeleteNeedsConfirmation(sync)) confirmDelete = row else onDelete(row)
                                    },
                                    enabled = idle,
                                ) {
                                    LkIcon(
                                        R.drawable.ic_lk_trash,
                                        contentDescription = t("invite.links.delete"),
                                        tint = if (idle) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                        size = LkIconSize.Row,
                                    )
                                }
                            }
                        },
                    )
                    HorizontalDivider()
                }
            }
            if (editing == null) {
                // Create link mints at once with the defaults (UX section 9).
                Button(
                    onClick = onCreate,
                    enabled = !state.generatingInvite,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (state.generatingInvite) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(t("common.creating"))
                    } else {
                        Text(t("invite.links.create"))
                    }
                }
            }
        }
    }
    if (asPage) {
        panel()
    } else {
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = sheetState,
            sheetMaxWidth = me.lakko.app.ui.shell.lakkoSheetMaxWidth(),
        ) {
            panel()
        }
    }
}

/** The invite links panel with its inputs read from [viewModel]: a sheet in a
 *  narrow window, a page in the wide content column ([asPage]). */
@Composable
private fun InviteLinksFor(
    viewModel: ContactsViewModel,
    onDismiss: () -> Unit,
    channelsState: me.lakko.app.channels.ChannelsUiState?,
    channelsClient: me.lakko.app.channels.ChannelsClient?,
    asPage: Boolean,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val linkRecords by remember(viewModel) { viewModel.inviteLinkRecords() }.collectAsStateWithLifecycle()
    InviteLinksSheet(
        state = state,
        linkSync = remember(linkRecords) { inviteLinkSyncBySlug(linkRecords) },
        onLoad = viewModel::onRefreshActiveInvitesClicked,
        onCreate = { viewModel.onGenerateInviteClicked() },
        onSaveEdit = viewModel::onEditInviteSaved,
        onCopy = { row, url -> viewModel.onCopyInviteClicked(row.slug, url) { copyToClipboard(context, it) } },
        onDelete = { row -> viewModel.onDeleteInviteClicked(row.slug) },
        onDismiss = onDismiss,
        // ADR-0087 phase B — group, channel and publisher links made on
        // any device of the account.
        groupLinks = remember(linkRecords) {
            linkRecords.filter { me.lakko.app.channels.GroupLinkRegister.isGroupKind(it) && !it.revoked }
                .sortedByDescending { it.mintedAtMs }
        },
        channelsState = channelsState,
        channelsClient = channelsClient,
        asPage = asPage,
    )
}

/**
 * `docs/ux/navigation.md` 9.2 — the invite links panel from the Contacts add
 * menu, in the wide content column: the sheet's content as a page. It
 * covers nothing there, so it has no back icon ([LakkoBackButton] hides it).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
public fun ContactsInviteLinksPage(
    viewModel: ContactsViewModel,
    onBack: () -> Unit,
    channelsState: me.lakko.app.channels.ChannelsUiState? = null,
    channelsClient: me.lakko.app.channels.ChannelsClient? = null,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(t("contacts.invite_links.title")) },
                navigationIcon = { me.lakko.app.ui.shell.LakkoBackButton(onClick = onBack) },
            )
        },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            InviteLinksFor(
                viewModel = viewModel,
                onDismiss = onBack,
                channelsState = channelsState,
                channelsClient = channelsClient,
                asPage = true,
            )
        }
    }
}

/** A link row: title, meta line, a copy icon, an optional trailing action. The
 *  URL itself is never shown as text (UX 5.3). A link is handed out by Copy
 *  link, never by the system's share sheet (design system: no
 *  operating-system surface inside a Lakko screen). */
@Composable
private fun LinkRow(
    /** The label, or `null` for a link without one: the meta line leads. */
    title: String?,
    meta: String,
    onCopy: (() -> Unit)?,
    /** Opens the link's QR sheet; `null` when the row has no shareable URL. */
    onShowQr: (() -> Unit)? = null,
    /** One line shown under the meta line in place of Copy (UX 5.3: a link
     *  created on another device). */
    note: String? = null,
    trailing: @Composable () -> Unit = {},
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            if (title != null) {
                Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            }
            if (meta.isNotEmpty()) {
                Text(
                    meta,
                    // With no title the meta line leads the row.
                    style = if (title == null) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall,
                    color = if (title == null) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (note != null) {
                Text(
                    note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (onShowQr != null) {
            IconButton(onClick = onShowQr) {
                LkIcon(R.drawable.ic_lk_qrcode, contentDescription = t("invite.links.show_qr"), size = LkIconSize.Row)
            }
        }
        if (onCopy != null) {
            IconButton(onClick = onCopy) {
                LkIcon(R.drawable.ic_lk_copy, contentDescription = t("chat.invite_link.copy"), size = LkIconSize.Row)
            }
        }
        trailing()
    }
}

// =============================================================================
// System helpers
// =============================================================================

/** Copy [text] to the system clipboard. Android 13+ surfaces its own
 *  "copied" confirmation, so no toast is needed. */
internal fun copyToClipboard(context: Context, text: String) {
    val clipboard =
        context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText(me.lakko.app.l10n.Localization.strings.value["common.clipboard.link"], text))
}

/**
 * The request row's main button: Accept, or Try again once an accept could not
 * found the one-to-one (no contact was made; pressing it founds the chat, and
 * success makes the contact and retires the request).
 */
/** The "Via" line of a request that arrived inside a group. */
internal data class ViaLine(val key: String, val groupName: String?)

/** `docs/ux/who-can-find-me.md` 6.4 — "Via {group}", or "Via a group you're
 *  both in" when the group has no name; `null` for a mailbox request. */
internal fun viaGroupLine(viaGroupIdHex: String?, groupName: String?): ViaLine? = when {
    viaGroupIdHex == null -> null
    !groupName.isNullOrBlank() -> ViaLine("contacts.request.via_group", groupName)
    else -> ViaLine("contacts.request.via_unnamed_group", null)
}

internal fun acceptButtonKey(acceptFailed: Boolean): String =
    if (acceptFailed) "common.try_again" else "contacts.request.accept"


/**
 * ADR-0087 phase B — the account's group, channel and publisher links, as
 * the synced link register lists them (made on any of the account's
 * devices), each with its kind, its label and Revoke. A revoke deletes the
 * ledger row with the revocation key the record carries, then marks the
 * record revoked on every device.
 */
@Composable
private fun GroupLinksSection(
    records: List<uniffi.lakko_ffi_uniffi.LinkRecord>,
    channelsState: me.lakko.app.channels.ChannelsUiState?,
    channelsClient: me.lakko.app.channels.ChannelsClient?,
) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var busy by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<me.lakko.app.l10n.UiText?>(null) }
    Text(t("invite.links.group_title"), style = MaterialTheme.typography.titleMedium)
    for (record in records) {
        val id = record.linkId.joinToString("") { "%02x".format(it) }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.weight(1f)) {
                Text(
                    when (record.kind) {
                        uniffi.lakko_ffi_uniffi.LinkRecordKind.CHANNEL -> t("invite.links.kind_channel")
                        uniffi.lakko_ffi_uniffi.LinkRecordKind.PUBLISHER -> t("invite.links.kind_publisher")
                        else -> t("invite.links.kind_group")
                    },
                    style = MaterialTheme.typography.bodyLarge,
                )
                if (record.label.isNotBlank()) {
                    Text(
                        record.label,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            androidx.compose.material3.TextButton(
                enabled = busy == null,
                onClick = {
                    busy = id
                    error = null
                    scope.launch {
                        try {
                            me.lakko.app.channels.GroupLinkRegister.revoke(record, channelsState, channelsClient)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            android.util.Log.w("ContactsScreen", "group link revoke failed: ${e.javaClass.simpleName}")
                            error = me.lakko.app.l10n.UiText(
                                me.lakko.app.channels.channelLinkErrorKey(e, "channels.links.revoke_failed"),
                            )
                        } finally {
                            busy = null
                        }
                    }
                },
            ) { Text(t("chat.invite_link.revoke"), color = MaterialTheme.colorScheme.error) }
        }
    }
    error?.let { Text(it.text(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
}
