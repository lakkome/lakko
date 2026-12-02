// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import AVFoundation
import LakkoCore
import PhotosUI
import SwiftUI
import UniformTypeIdentifiers

/// SwiftUI per-thread chat screen.
///
/// Mirror of:
///
///   * `apps/web/src/chat/ChatRoute.tsx` (1.17f4b)
///   * `apps/android/.../ui/chat/ChatScreen.kt` (1.15f4b)
///
/// Renders the messages list (outgoing right-aligned, incoming
/// left-aligned, system rows centred as a faded separator) + a
/// composer with a multi-line `TextField` and a Send button.
/// Long-poll loop runs while the screen is on-screen via SwiftUI's
/// `.task` modifier (the standard auto-cancel-on-disappear shape).
public struct ChatScreen: View {

    @ObservedObject public var viewModel: ChatViewModel
    /// The contacts the signed-in shell holds. Read only to answer one
    /// question — who is on the other side of a conversation between two
    /// people — so tapping the name opens THAT person
    /// (`docs/ux/conversation-info.md` section 1).
    @ObservedObject public var contacts: ContactsViewModel
    /// ADR-0061 — observed so a language switch re-renders the screen.
    @ObservedObject private var l10n = Localization.shared
    /// docs/ux/connection-state.md — "Waiting for network..." /
    /// "Connecting..." while this device cannot reach the servers.
    @ObservedObject private var connection = ConnectionState.shared
    /// ADR-0065 — the account's saved messages (the Save rows and marks).
    @ObservedObject private var saved = SavedMessagesCenter.shared
    /// ADR-0098 — a person learned deleted re-draws the screen (composer,
    /// call buttons, menus).
    @ObservedObject private var deletions = DeletedAccounts.shared
    /// Leave this screen (pop it). Navigation back is the system back button
    /// and edge swipe; this is only for the case the chat was deleted from
    /// the members sheet, when there is nothing left to show.
    public var onBack: () -> Void
    /// Open the contact card for the person on the other side, pushed the way
    /// the Contacts list pushes it: one card (`docs/ux/conversation-info.md`
    /// section 3, "Except a person").
    public var onOpenContact: (Int64) -> Void
    /// Push the group's info over this conversation
    /// (`docs/ux/conversation-info.md` section 3): a screen with a back that
    /// returns here as it was left.
    public var onOpenGroupInfo: () -> Void
    /// ADR-0087 section 10 — `Add members` in a group of one opens the Add
    /// members screen itself (over the info), not the info.
    public var onOpenAddMembers: () -> Void
    /// ADR-0052 decision 2 — open another conversation, pushed the way the
    /// Chats list pushes it: after a forward, the conversation it went to;
    /// on a tapped attribution, the origin, with the message to scroll to.
    public var onOpenConversation: (_ groupIdHex: String, _ jumpTo: Int64?) -> Void

    /// ADR-0052 — the pinned / muted / archived flags and read cursors the
    /// "Forward to" picker's rows are built with, exactly as the Chats tab
    /// builds its own. Read only inside the picker sheet.
    @EnvironmentObject private var deviceGroupSync: DeviceGroupSyncRepository

    /// `docs/ux/call-links.md` section 3 — where the `Join` of a call
    /// invitation goes: the app's own `/c/` link handling.
    @EnvironmentObject private var inviteIntake: InviteIntake

    // 1.19c3 — picker state. Swift's `PhotosPicker` returns
    // `PhotosPickerItem`s asynchronously (we resolve them to
    // `Data` + MIME inside the `.onChange`); the file
    // importer is a one-shot URL handoff that we read in the
    // result callback. Both routes funnel into
    // ``ChatViewModel/onAttachmentPicked(bytes:mime:name:)``.
    @State private var photoPickerItems: [PhotosPickerItem] = []
    /// ADR-0099 — the blocked set the banner, the collapsed rows and the
    /// card follow.
    @ObservedObject private var blocks = BlockList.shared
    /// ADR-0099 step 4 — the suspension marks the one-to-one's top banner
    /// and the member list follow.
    @ObservedObject private var suspensions = SuspensionMarks.shared
    /// ADR-0099 / UX 2.2 — the open report sheet.
    @State private var reportRequest: ReportRequest?
    /// UX 1.2 — collapsed rows of a blocked person the reader tapped open.
    @State private var revealedBlocked: Set<Int64> = []
    @State private var fileImporterPresented: Bool = false
    @State private var attachActionSheetPresented: Bool = false
    /// ADR-0092 — the menu item picked, run once the menu sheet has gone.
    @State private var pendingMenuItem: AttachmentMenuItem?
    /// ADR-0092 — the editor or reader on screen.
    @State private var contentScreen: ContentScreenRequest?
    @State private var audioImporterPresented = false
    /// UX 7.3 / 8.2 — `Close this poll?` / `Close this checklist?`.
    @State private var closeConfirm: ContentCloseConfirm?
    /// ADR-0092 section 7 — what each contact card's button says after a tap.
    @State private var contactCardStates: [String: ContactCardButton] = [:]
    // Inline preview of an image attachment — set when a
    // bubble-chip "Open" tap resolves the bytes. Sheet
    // dismisses on `nil`.
    @State private var previewImageData: Data?

    /// ADR-0047 — the per-chat media runtime (recording, the media send queue,
    /// playback, decrypted-media temp files). A `@StateObject`, so it lives
    /// exactly as long as this screen and goes away — taking its temp files
    /// with it — when the chat closes.
    @StateObject private var media: ChatMediaController
    /// ADR-0047 §4 — the caret the emoji picker inserts at.
    @StateObject private var caret = ComposerCaret()
    /// ADR-0099 step 3 — a suspended account reads its chats: no composer,
    /// no call controls.
    @Environment(\.accountSuspended) private var accountSuspended
    /// `docs/ux/navigation.md` section 9.2 — the bottom of the content column
    /// of a wide window.
    @Environment(\.lakkoIsContentRoot) private var isContentRoot
    /// ADR-0047 §4 — the open picker, if any.
    @State private var picker: PickerRequest?

    /// The composer field's focus. Owned here so the view model can ask for
    /// the keyboard (choosing Reply focuses the composer,
    /// `docs/ux/message-actions.md` section 3.1).
    @State private var composerFocused = false

    /// ADR-0052 / section 3.1 "tap to jump" — the row a tapped quote pointed
    /// at, highlighted for about a second and a half, then `nil`.
    @State private var highlightedMessageId: Int64?

    /// The timeline was scrolled to the newest message when this screen first
    /// appeared; a later appearance (a back from a pushed screen) keeps the
    /// position the person left.
    @State private var timelineOpenedAtNewest = false

    /// The visible height of the timeline's scroll view and the bottom edge
    /// of its content in the scroll view's own space (see `TimelineFollow`):
    /// a keyboard or a bar that takes room keeps a conversation that was at
    /// its newest message there.
    @State private var timelineViewportHeight: CGFloat = 0
    @State private var timelineContentMaxY: CGFloat = 0
    private static let timelineSpace = "chat-timeline"

    /// A quote tap the timeline's `ScrollViewReader` has yet to act on. A
    /// counter rides along so two taps on the same quote both scroll.
    @State private var quoteJump: QuoteJump?

    private struct QuoteJump: Equatable {
        let messageId: Int64
        let nonce: Int
    }

    /// How long a jumped-to row stays highlighted (section 3.1: "about a
    /// second and a half").
    static let jumpHighlightSeconds: Double = 1.5

    /// `docs/ux/message-actions.md` section 8 — the selection, while the
    /// screen is in selection mode; `nil` otherwise. Screen state and not
    /// view-model state on purpose: section 8 says nothing about a selection
    /// is persisted and that navigating to another conversation leaves the
    /// mode, and a `@State` on the screen dies with the screen.
    @State private var selection: MessageSelection?

    /// `docs/ux/message-actions.md` section 9 — a row seen going is in front
    /// of the person only while the scene is `active`; with Reduce Motion it
    /// goes without the collapse.
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    /// Section 8 — the "Forward to" picker opened from the action bar (the
    /// single forward's picker is driven by the view model's
    /// `forwardingMessage`; the bulk one has no single message to hang on).
    @State private var bulkForwardOpen = false

    /// Section 8 — "Delete N messages?" is up.
    @State private var confirmBulkDelete = false

    /// Section 8 — what the action bar says after a run stopped short
    /// ("Deleted 5 of 12."). `nil` until a run fails; cleared on the next tap.
    @State private var bulkNotice: String?

    /// Section 8 — a run is in flight; the bar's buttons wait for it.
    @State private var bulkRunning = false

    /// Which picker is open: the composer's (Emoji + GIF), or the reaction
    /// bar's `+` for one message (Emoji only).
    /// Section 8.1 — the reactions list rows, names from the timeline's
    /// resolver; this person's own row is `You`.
    private func reactorRows(_ message: ChatMessage) -> [ReactorRow] {
        let own = viewModel.ownIdentity
        return message.heldReactions.map { r in
            let key = Data(base64Encoded: r.reactor).flatMap { $0.count == 32 ? $0 : nil }
            let isOwn = r.reactor == own || r.reactor == AuthorIdentity.ownReactionSentinel
            let directory = ProfileDirectory.shared
            let ownName = (directory.ownProfile?.displayName ?? directory.ownUsername)
                .flatMap { $0.isEmpty ? nil : $0 }
            return ReactorRow(
                id: "\(r.reactor)|\(r.emoji)", key: key,
                name: (isOwn ? ownName : nil)
                    ?? viewModel.personName(signatureKeyB64: r.reactor) ?? ResolvedDisplayName.placeholderMember,
                emoji: r.emoji, isOwn: isOwn)
        }
    }

    private struct PickerRequest: Identifiable {
        let id = UUID()
        let mode: MediaPickerSheet.Mode
        let message: ChatMessage?
    }

    /// Reactions-and-emoji spec section 8.1 — the open reactions list.
    private struct ReactorsRequest: Identifiable {
        let id = UUID()
        let message: ChatMessage
        let emoji: String?
    }
    @State private var reactorsRequest: ReactorsRequest?

    public init(
        viewModel: ChatViewModel,
        contacts: ContactsViewModel,
        onBack: @escaping () -> Void,
        onOpenContact: @escaping (Int64) -> Void = { _ in },
        onOpenGroupInfo: @escaping () -> Void = {},
        onOpenAddMembers: @escaping () -> Void = {},
        onOpenConversation: @escaping (String, Int64?) -> Void = { _, _ in }
    ) {
        self.viewModel = viewModel
        self.contacts = contacts
        self.onBack = onBack
        self.onOpenContact = onOpenContact
        self.onOpenGroupInfo = onOpenGroupInfo
        self.onOpenAddMembers = onOpenAddMembers
        self.onOpenConversation = onOpenConversation
        _media = StateObject(wrappedValue: ChatMediaController(port: viewModel.mediaPort()))
    }

    /// `docs/ux/conversation-info.md` section 1 — which info the name opens,
    /// decided by what this conversation is. The rule is
    /// ``ConversationInfoDestination``; this only feeds it the two facts the
    /// client already holds.
    private var infoDestination: ConversationInfoDestination {
        ConversationInfoDestination.of(
            kind: viewModel.conversationKind,
            contactMessageId: viewModel.presentsAsGroup
                ? nil
                : contacts.personMessageId(forOneToOneChat: viewModel.groupIdHex)
        )
    }

    /// ADR-0047 §6 — the call owns the audio session and the camera.
    ///
    /// This used to be `activeCall != nil || anyCallInProgress`, which answers a
    /// different question: a ringing offer takes the call slot and takes no
    /// microphone, so the recorder was refused at exactly the moment a voice
    /// message was the only reply that fitted. ``CallCapture`` and the shared
    /// rule tell the two apart.
    private var callOwnsCapture: Bool {
        viewModel.callOwnsCapture
    }

    public var body: some View {
#if DEBUG
        let _ = BodyEvaluationCounter.tick("ChatScreen")
#endif
        // `docs/ux/message-actions.md` §2 — the per-message menu is a custom
        // presentation (§7: `.contextMenu` cannot put a reaction row above the
        // bubble), so the conversation is wrapped in the host that dims it and
        // draws the menu over it. Inside the `.environmentObject` calls below,
        // deliberately: the menu re-draws the production bubble, and a media
        // bubble reads the controller out of the environment.
        MessageMenuHost(closingIds: viewModel.lastAppliedDeletions) { chatBody }
            // ADR-0098 section 2 — an open one-to-one asks whether the other
            // person still has an account, when a check is due.
            .checksAccountExists(personKey: viewModel.presentsAsGroup ? nil : viewModel.oneToOnePeerSignatureKey)
            .overlay { VideoNoteOverlay(media: media) }
            // ADR-0082 — the conversation id the rows translate under, the
            // translation session host, the pack dialog and the picker.
            .modifier(TranslationOverlays(conversation: viewModel.groupIdHex, messages: viewModel.messages))
            .environmentObject(media)
            .environmentObject(media.live)
            .onAppear {
                media.updateTimeline(viewModel.messages)
                media.callActive = callOwnsCapture
            }
            .onChange(of: viewModel.messages) { _, messages in
                media.updateTimeline(messages)
            }
            .onChange(of: callOwnsCapture) { _, live in
                media.callActive = live
            }
            .onDisappear { media.chatHidden() }
            .sheet(item: $picker) { request in
                Group {
                    MediaPickerSheet(
                        mode: request.mode,
                        media: media,
                        onEmoji: { emoji in
                            if let message = request.message {
                                viewModel.reactFromPicker(to: message, emoji: emoji)
                                picker = nil
                            } else {
                                let end = ComposerCaret.insert(emoji, into: &viewModel.draft, at: caret.utf16Range)
                                caret.utf16Range = end..<end
                            }
                        },
                        onClose: { picker = nil },
                        reactionOnly: request.message == nil ? nil : {
                            if case .only(let list) = viewModel.allowedReactions { return list }
                            return nil
                        }(),
                        reactionEnabled: { emoji in
                            guard let message = request.message else { return true }
                            let verdict = ReactionRules.verdict(
                                emoji: emoji, message: message, own: viewModel.ownIdentity,
                                allowed: viewModel.allowedReactions)
                            return verdict == .add || verdict == .remove
                        },
                        reactionNote: request.message.flatMap { message in
                            viewModel.reactionRow(for: message).capReached
                                ? Localization.text("chat.reaction.cap_reached") : nil
                        }
                    )
                    .presentationDetents([.medium, .large])
                }
                .lakkoSheetWidth()
            }
            .sheet(item: $reactorsRequest) { request in
                Group {
                    ReactionsListSheet(
                        rows: reactorRows(request.message),
                        emojiOrder: viewModel.reactionChips(for: request.message).chips.map(\.emoji),
                        selected: request.emoji,
                        onOpenPerson: nil)
                }
                .lakkoSheetWidth()
            }
            // ADR-0099 / UX 2.2 — the report sheet; the checked follow-up
            // (Also block / Leave the group) applies when the report goes.
            .reportSheet($reportRequest) { follow in
                switch follow {
                case .block:
                    if let key = reportRequest.flatMap({ request -> Data? in
                        if case .person(let k) = request.target { return k }
                        return nil
                    }) {
                        BlockList.shared.block(key)
                    }
                case .leave:
                    viewModel.onLeaveGroup()
                case .unsubscribe:
                    break
                }
            }
    }

    @ViewBuilder
    private var chatBody: some View {
        VStack(spacing: 0) {
            // ADR-0099 step 4 / UX `reporting-and-moderation.md` section 3 —
            // the other person's account is suspended (verified in the
            // moderation log): one line at the top, no action, the chat still
            // works. A blocked person's banner stands alone.
            if let peer = viewModel.oneToOnePeerKey,
               SuspensionMarkRules.showsOneToOneBanner(
                   blocked: viewModel.blockedOneToOnePeer != nil,
                   suspended: suspensions.isSuspended(peer)) {
                suspendedPeerBanner(peer)
            }
            // ADR-0082 / UX 3.6 — "Messages here are in Spanish." at the top
            // of the conversation, a child of this VStack like the pinned bar.
            TranslationBar(conversation: viewModel.groupIdHex, messages: viewModel.messages)
            // ADR-0052 decision 3 / `docs/ux/message-actions.md` section 4 —
            // the pinned bar, under the header: one pin at a time, newest
            // first, shared before personal. A child of this VStack, so the
            // list starts lower while there is a pin and nothing is covered.
            // No pins, no bar; the header does not move.
            if let entry = viewModel.pinnedBarEntry {
                let entries = viewModel.pinnedEntries
                let lines = viewModel.pinnedLines(for: entry)
                PinnedBarView(
                    entry: entry,
                    index: PinnedBar.clamped(viewModel.pinBarIndex, count: entries.count),
                    count: entries.count,
                    author: lines.author,
                    excerpt: lines.excerpt,
                    onTap: {
                        // Section 4 — scroll to the shown pin with the reply
                        // jump's highlight, then advance (wrapping).
                        if let messageId = viewModel.tapPinnedBar() {
                            jumpToQuoted(messageId)
                        }
                    },
                    onList: { viewModel.pinListOpen = true }
                )
            }
            // `docs/ux/calls.md` section 2.1.1 — the ONE call surface this
            // screen owns: a call arriving in a MUTED conversation, offered
            // here rather than thrown across the screen. It is a child of this
            // VStack and not an overlay, so the message list below simply
            // starts lower while the offer stands and nothing already on screen
            // is covered. Bounded by the host's ring timer, not by anything
            // here.
            if let quietCall = viewModel.quietIncomingCall {
                QuietIncomingCallPanel(
                    call: quietCall,
                    onAccept: {
                        viewModel.acceptQuietIncomingCall(withVideo: quietCall.video)
                    },
                    onAcceptWithoutVideo: {
                        viewModel.acceptQuietIncomingCall(withVideo: false)
                    },
                    onDecline: { viewModel.declineQuietIncomingCall() }
                )
            }
            // No other call is presented here: every full-screen call (1x1,
            // group, call link) and the full-screen incoming call are presented
            // app-wide from the root view (`CallHostOverlay`), so a call rings
            // on any screen and survives leaving this chat. Returning to the
            // chat of a live group call shows that call, never a second one.
            // A live group call on this chat that this device is not in.
            // Liveness is time-based (a call nobody joined stops being
            // joinable after a minute, any call after four hours), so the
            // banner re-evaluates on a timer rather than only on a new
            // journal row.
            if !viewModel.membershipHasEnded, !accountSuspended {
                GroupCallBanner(
                    affordance: viewModel.groupCallAffordance(
                        nowMs: Int64(now.timeIntervalSince1970 * 1000)
                    ),
                    busy: viewModel.groupCallStarting,
                    // One call at a time: a live call anywhere withdraws Join.
                    joinAvailable: !viewModel.anyCallInProgress,
                    onJoin: { video in viewModel.joinOngoingGroupCall(video: video) }
                )
            }
            // `docs/ux/group-and-channel-privacy.md` section 8.1 — requests to
            // join waiting for the owner or an admin; directly under the call
            // bar when both are up. No close: answering them dismisses it.
            if let banner = viewModel.joinRequestBanner {
                JoinRequestsBar(banner: banner) {
                    viewModel.reviewJoinRequests()
                    onOpenGroupInfo()
                }
            }
            // The timeline must not touch the top edge of the safe area. On
            // iOS 27 a scroll view that does is given the navigation bar's
            // height again as a top inset while the screen is pushed, on top
            // of starting below the bar: seen on a simulator (27.0 and 27.2),
            // a short conversation drew about 120 pt low for the push and then
            // jumped up under the header, and once stayed low (reported on a
            // phone the other way round: drawn under the header, then
            // lower). iOS 26.4 does not do it. A line of nothing above the
            // list keeps the scroll view off that edge, so the first frame is
            // already the final position. `ignoresSafeArea` on the scroll view
            // is not the fix: it extends the list under the bar.
            Color.clear
                .frame(height: 1)
                .accessibilityHidden(true)
            messagesList
            Divider()
            // Section 8 — the composer is REPLACED by the action bar while
            // selecting, the way the header is replaced by the selection bar.
            if let selection {
                selectionActionBar(selection)
            } else {
                composer
            }
        }
        .onGeometryChange(for: CGFloat.self) { proxy in
            proxy.size.width
        } action: { width in
            messagesWidth = width
        }
        .background(Color.lakkoBackground)
        // ADR-0099 step 4 — ask about the other person when the one-to-one
        // opens (and when its roster first names them).
        .task(id: viewModel.oneToOnePeerKey) {
            guard let peer = viewModel.oneToOnePeerKey else { return }
            _ = await suspensions.standing(peer)
            // ADR-0073 R.2 — and its identity, when the check is due.
            await viewModel.checkPeerIdentityOnOpen()
        }
        .onReceive(Self.affordanceClock) { date in
            // The time input of the call affordances (banner + toolbar
            // labels): a call nobody joined stops being joinable after a
            // minute, any call after four hours. A plain timer feeding one
            // state value, on purpose: see `now`.
            now = date
        }
        .onAppear {
            // Phase 2a3e2b — the cross-device draft / read-cursor sync is
            // attached where the view model is made (`SessionRoot`), so this
            // screen observes nothing but its own view model.
            // ADR-0024 — mark the thread visible: arms read-receipt
            // publishing for the loaded timeline.
            viewModel.screenVisible = true
            // ADR-0042 — provision opaque push routing for this thread
            // (owner mints + broadcasts the `push_routing_secret`; everyone
            // subscribes under the derived `push_gid`, or defers). Mirror of
            // the web `Chat.tsx` onMount `provisionPushRouting`.
            viewModel.ensurePushRouting()
        }
        .onDisappear {
            // ADR-0024 — leaving the thread stops advertising typing.
            viewModel.screenVisible = false
            // A screen pushed over the chat (a tapped `/g/` or `/i/` link)
            // takes the keyboard away. SwiftUI restored the composer's focus
            // on the way back, during the pop, and the keyboard then rose
            // without the chat moving up for it: the composer sat under the
            // keyboard. The field does not take focus again on return; a tap
            // on it does.
            composerFocused = false
        }
        // The read position is written before the app can be closed.
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.willResignActiveNotification)) { _ in
            viewModel.flushPendingReadCursor()
        }
        // `docs/ux/message-actions.md` section 9 — a row in its going is gone
        // when the person comes back to the app.
        .onChange(of: scenePhase) { _, phase in
            if phase != .active { viewModel.endDeletedHolds() }
        }
        .onAppear { viewModel.reduceMotion = reduceMotion }
        .onChange(of: reduceMotion) { _, on in viewModel.reduceMotion = on }
        // Section 9 — an open action card, reaction list or picker on a
        // message closes when its deletion is applied; the selection drops it.
        .onChange(of: viewModel.lastAppliedDeletions) { _, deleted in
            if let message = picker?.message, deleted.contains(message.messageId) { picker = nil }
            if let request = reactorsRequest, deleted.contains(request.message.messageId) { reactorsRequest = nil }
            if let current = selection, !bulkRunning, !current.ids.isDisjoint(with: deleted) {
                selection = MessageSelection(remaining: current.ids.subtracting(deleted))
            }
        }
        .onChange(of: viewModel.composerFocusRequest) { _, _ in
            // ADR-0052 — choosing Reply puts the keyboard on the composer.
            composerFocused = true
        }
        // UX 9.1, 9.4 — the conversation left from under the screen. The route
        // goes, with whatever was pushed over it.
        .onChange(of: viewModel.conversationGone) { _, gone in
            if gone { onBack() }
        }
        .modifier(EndDialogPresenter(viewModel: viewModel, active: !viewModel.conversationInfoOpen))
        // ADR-0052 decision 2 — a forward's attribution tapped elsewhere asked
        // this conversation to show the original: consumed once, on appear
        // (the screen was pushed for it) or on change (it was already up).
        .onAppear { consumePendingJump() }
        .onChange(of: viewModel.pendingJump) { _, _ in consumePendingJump() }
        // ADR-0052 decision 2 / section 5.1 — the "Forward to" picker, a
        // sheet over the chat. Picking sends at once and dismisses, then
        // opens that conversation; Cancel sends nothing.
        .sheet(
            isPresented: Binding(
                get: { viewModel.forwardingMessage != nil },
                set: { open in if !open { viewModel.cancelForward() } }
            )
        ) {
            Group {
                if let message = viewModel.forwardingMessage {
                    ForwardPickerScreen(
                        rows: viewModel.forwardTargets(
                            flags: deviceGroupSync.flags,
                            readCursors: deviceGroupSync.readCursors,
                            order: deviceGroupSync.order),
                        onPick: { row in
                            viewModel.forward(message, to: row.id)
                            onOpenConversation(row.id, nil)
                        },
                        onCancel: { viewModel.cancelForward() }
                    )
                }
            }
            .lakkoSheetWidth()
        }
        // Section 8 — the same picker, titled the same, one target, opened
        // from the selection's action bar. Picking sends one forward per
        // selected message, oldest first; Cancel returns to the selection as
        // it was.
        .sheet(isPresented: $bulkForwardOpen) {
            Group {
                ForwardPickerScreen(
                    rows: viewModel.forwardTargets(
                        flags: deviceGroupSync.flags,
                        readCursors: deviceGroupSync.readCursors,
                        order: deviceGroupSync.order),
                    onPick: { row in
                        bulkForwardOpen = false
                        runBulkForward(to: row.id)
                    },
                    onCancel: { bulkForwardOpen = false }
                )
            }
            .lakkoSheetWidth()
        }
        // Section 8 — a bulk delete is irreversible and multiplied, so it
        // confirms where the single delete asks nothing.
        .lakkoDialog(
            isPresented: $confirmBulkDelete,
            title: MessageSelection.confirmDeleteLabel(selection?.count ?? 0)
        ) {
            [.danger(l10n.t("common.delete")) { runBulkDelete() }, .cancel()]
        }
        // ADR-0052 decision 3 / section 4.1 — the pin sheet: who is this pin
        // for. A row acts at once and dismisses; Cancel does nothing.
        .sheet(
            item: Binding(
                get: { viewModel.pinSheet },
                set: { request in if request == nil { viewModel.cancelPinSheet() } }
            )
        ) { request in
            Group {
                PinScopeSheet(
                    options: request.options,
                    onChoose: { choice in viewModel.choosePin(choice, for: request.message) },
                    onCancel: { viewModel.cancelPinSheet() }
                )
            }
            .lakkoSheetWidth()
        }
        // Section 4.1 — every pin as rows; a row jumps to its message and
        // closes the list.
        .sheet(isPresented: $viewModel.pinListOpen) {
            Group {
                PinnedListSheet(
                    entries: viewModel.pinnedEntries,
                    lines: { viewModel.pinnedLines(for: $0) },
                    onPick: { entry in
                        viewModel.pinListOpen = false
                        Task { @MainActor in
                            try? await Task.sleep(for: .milliseconds(350))
                            jumpToQuoted(entry.messageId)
                        }
                    },
                    onClose: { viewModel.pinListOpen = false }
                )
            }
            .lakkoSheetWidth()
        }
        .navigationTitle(headline)
        .navigationBarTitleDisplayMode(.inline)
        // Section 8 — while selecting, the header IS the selection bar: a
        // leading Cancel where Back was, the count in the middle, nothing
        // trailing. Back is hidden rather than left beside Cancel, because
        // section 8 says Cancel leaves the mode and Back would leave the
        // conversation.
        // `docs/ux/navigation.md` section 9.2 — beside the list in a wide
        // window the conversation covers nothing and carries no back icon.
        .navigationBarBackButtonHidden(selection != nil || isContentRoot)
        .toolbar {
            if let selection {
                ToolbarItem(placement: .navigationBarLeading) {
                    Button(l10n.t("common.cancel")) { leaveSelection() }
                        .disabled(bulkRunning)
                        .accessibilityIdentifier("selection-cancel")
                }
                ToolbarItem(placement: .principal) {
                    Text(selection.countLabel)
                        .font(.headline)
                        .foregroundStyle(Color.lakkoText)
                        .accessibilityIdentifier("selection-count")
                }
            } else {
            // UX spec section 5.2: system back, avatar + name in the middle,
            // then call and video call. The overflow menu is gone with the
            // duplicate route it held (`docs/ux/conversation-info.md`
            // section 1).
            ToolbarItem(placement: .principal) {
                // `docs/ux/conversation-info.md` section 1 — the name is the
                // ONLY way into this conversation's info, and what opens
                // follows from what the conversation is.
                Button {
                    // A person opens the one contact card, pushed - a person
                    // the viewer removed too, whose card then offers `Add to
                    // contacts` (amended 2026-10-24); a group pushes its info
                    // screen (amended 2026-10-29). A one-to-one whose other person cannot be read
                    // opens nothing: that is not a state with a screen.
                    switch infoDestination {
                    case .person(let contactMessageId?):
                        onOpenContact(contactMessageId)
                    case .group:
                        viewModel.openConversationInfo()
                        onOpenGroupInfo()
                    case .person(nil), .channel:
                        break
                    }
                } label: {
                    ChatTitleView(title: headline, subtitle: subtitle, identity: viewModel.groupIdHex,
                                  isGroup: viewModel.presentsAsGroup,
                                  personKey: viewModel.presentsAsGroup ? nil : viewModel.oneToOnePeerSignatureKey)
                }
                .buttonStyle(.plain)
                .accessibilityHint(infoDestination.accessibilityHint)
            }
            // Phase 3a9 — audio Call button. Hidden when a call
            // overlay is up (the overlay carries the
            // Accept / Decline / Hang up affordances).
            //
            // ADR-0045 UX §6.2.8 item 4 — and GONE once this device's
            // membership has ended. The per-call SFrame seed comes from
            // `exportSecret("lakko/call/v1", …)`, which is gated on
            // `is_active()` and now raises, so the button fails closed — which
            // is correct, and is not enough. A button that always errors is the
            // shape §6.1.1 rejects, and §6.2.11 forbids any live indicator on a
            // dead group for a stronger reason: a call control asserts a live
            // E2EE session, and there is not one.
            //
            // `docs/ux/group-and-channel-privacy.md` section 10 — and absent
            // in a group of one: there is nobody to call.
            if !viewModel.membershipHasEnded, viewModel.hasSomeoneToCall, !accountSuspended {
            ToolbarItem(placement: .navigationBarTrailing) {
                // No `TimelineView` in a toolbar item, ever: one inside a bar
                // item host re-rendered on every layout pass and dirtied the
                // navigation stack's hosting view, which laid the bar items
                // out again -- a layout feedback loop that held the main
                // thread at full CPU on every chat with content (UIKit's
                // `-UIViewLayoutFeedbackLoopDebuggingThreshold` named the bar
                // item hosts). The join-or-start decision is taken at tap
                // time anyway; the label follows `now`.
                callButton(video: false)
            }
            // Video-call button — starts the call with the local
            // camera published (`config.video`). Group chats publish
            // SFrame-sealed video through the SFU; a 1×1 chat opens a
            // P2P video call. Withdrawn with its sibling above once the
            // membership has ended (§6.2.8 item 4).
            ToolbarItem(placement: .navigationBarTrailing) {
                callButton(video: true)
            }
            }
            // `docs/ux/conversation-info.md` section 1 — the overflow menu's
            // `Members` / `Group info` item is GONE. It was a second route to
            // the same screen, and the whole menu was that one item, so the
            // menu goes with it. Anything the menu later carries that is not
            // info belongs back here.
            }
        }
        .task {
            // Continuous foreground polling. SwiftUI's `.task`
            // ties the lifecycle to the view: the loop starts on
            // appear + cancels automatically on disappear. Mirror
            // of the Compose `LaunchedEffect(Unit) { while
            // (isActive) }` pattern from Android 1.15e7.
            // ADR-0045 UX §6.2.8 item 1 — and stop entirely once this device's
            // membership has ended. The repository refuses the fetch, so
            // `pollOnceLongPoll` would return IMMEDIATELY instead of parking on
            // its ~30 s long poll, and this loop would spin. The condition is
            // checked before each iteration rather than only once, because the
            // eviction can land on a poll this loop itself drove.
            //
            // While this loop runs the chat is "open": the app-wide foreground
            // receive skips it (it polls itself) and its messages do not count
            // as unread. Opened and closed on the same model instance, captured
            // here, so the pair always balances even if the screen's model were
            // ever swapped while the task lives on.
            //
            // While the membership has ended the loop does not poll and the
            // chat stops counting as open, so the app-wide receive covers the
            // group; it waits for the membership to come back (a person added
            // again while this screen is up) and polls again. It used to end
            // for good, and the screen read the new membership only through
            // the app-wide sweep (seen on Android 2026-11-23, where that left
            // the group unpolled: same loop, `ScreenPollLoop.kt`).
            let openedModel = viewModel
            var counted = true
            openedModel.chatScreenOpened()
            while !Task.isCancelled {
                if !viewModel.pollLoopShouldContinue {
                    if counted {
                        openedModel.chatScreenClosed()
                        counted = false
                    }
                    await viewModel.waitUntilMembershipResumes()
                    continue
                }
                if !counted {
                    openedModel.chatScreenOpened()
                    counted = true
                }
                await viewModel.pollOnceLongPoll()
                await Task.yield()
            }
            if counted { openedModel.chatScreenClosed() }
        }
        // ADR-0092 / `docs/ux/attachments.md` section 2 — the one menu the
        // paperclip opens: rows from the core, an in-app bottom sheet. The
        // picked row runs once the sheet has gone, so a picker it presents is
        // not refused by the dismissal still in flight.
        .sheet(isPresented: $attachActionSheetPresented, onDismiss: runPendingMenuItem) {
            Group {
                AttachmentMenuSheet(rows: viewModel.attachmentMenuRows(
                    hasCamera: ContentDevice.hasCamera, hasLocation: ContentDevice.hasLocation)
                ) { item in
                    pendingMenuItem = item
                    attachActionSheetPresented = false
                }
            }
            .lakkoSheetWidth()
        }
        .fullScreenCover(item: $contentScreen) { request in
            contentScreenView(request)
        }
        .lakkoDialog(item: $closeConfirm) { confirm in
            LakkoDialogContent(
                title: l10n.t(confirm.isPoll ? "poll.close_confirm" : "checklist.close_confirm"),
                message: nil, field: nil,
                actions: [
                    .danger(l10n.t(confirm.isPoll ? "poll.close" : "checklist.close")) {
                        viewModel.closeContent(messageId: confirm.message.messageId)
                    },
                    .cancel(),
                ])
        }
        .background(
            // UX section 6 — the document picker filtered to audio. On its own
            // view: SwiftUI keeps one file importer per view.
            Color.clear.fileImporter(
                isPresented: $audioImporterPresented, allowedContentTypes: [.audio],
                allowsMultipleSelection: true
            ) { result in
                guard case .success(let urls) = result else { return }
                viewModel.tray.add(urls.map { .audio($0) })
            }
        )
        // PhotosPicker — multi-select, resolved on `.onChange`.
        .photosPicker(
            isPresented: $photoPickerOpenRequested,
            selection: $photoPickerItems,
            maxSelectionCount: 10,
            // UX spec section 10 — photos and videos both become media bubbles.
            matching: .any(of: [.images, .videos])
        )
        .onChange(of: photoPickerItems) { _, newItems in
            // Resolve each picked photo on a Task → bytes +
            // MIME → hand to the view model. Clear the binding
            // after kicking off the work so the same photo can
            // be re-picked later if the user wants to attach it
            // again.
            // `docs/ux/media-messages.md` section 11 — the picked items join
            // the composer tray, in the order picked.
            let items = newItems
            photoPickerItems = []
            guard !items.isEmpty else { return }
            Task { await addPicked(items, to: viewModel.tray) }
        }
        // File importer for arbitrary files.
        .fileImporter(
            isPresented: $fileImporterPresented,
            allowedContentTypes: [UTType.data],
            allowsMultipleSelection: true
        ) { result in
            switch result {
            case .success(let urls):
                // Attachments UX section 4 — the picked files join the tray
                // as file chips; a file over the cap is not added and says so.
                var sources: [ComposerTraySource] = []
                for url in urls {
                    guard let payload = readFileURL(url) else { continue }
                    guard payload.bytes.count <= AttachmentBridge.maxAttachmentBytes else {
                        viewModel.tray.report(.key("attach.preview.file_too_big"))
                        continue
                    }
                    sources.append(.file(payload.bytes, name: payload.name ?? "file", mime: payload.mime))
                }
                viewModel.tray.add(sources)
            case .failure:
                // Cancelled or denied — silent.
                break
            }
        }
        // Image preview sheet — populated by the bubble's
        // "Open" tap on a previewable attachment chip.
        .sheet(
            isPresented: Binding(
                get: { previewImageData != nil },
                set: { open in if !open { previewImageData = nil } }
            )
        ) {
            Group {
                if let data = previewImageData,
                   let image = UIImage(data: data) {
                    NavigationStack {
                        Image(uiImage: image)
                            .resizable()
                            .scaledToFit()
                            .toolbar {
                                ToolbarItem(placement: .topBarTrailing) {
                                    Button(l10n.t("common.done")) { previewImageData = nil }
                                }
                            }
                    }
                }
            }
            .lakkoSheetWidth()
        }
        // ADR-0023 — edit sheet. Presented when the context menu's
        // "Edit" sets `editingMessage`; pre-filled with the current
        // body. Save publishes the edit op; Cancel discards.
        .sheet(
            isPresented: Binding(
                get: { viewModel.editingMessage != nil },
                set: { open in if !open { viewModel.cancelEdit() } }
            )
        ) {
            Group {
                EditMessageSheet(
                    text: $viewModel.editText,
                    onCancel: { viewModel.cancelEdit() },
                    onSave: { viewModel.commitEdit() })
            }
            .lakkoSheetWidth()
        }
    }

    /// Workaround for `PhotosPicker` lacking a programmatic
    /// `isPresented` modifier — there's a sibling
    /// `.photosPicker(isPresented:…)` modifier that requires
    /// its own backing `@State`. The confirmation dialog flips
    /// this on, the modifier opens, the user picks, the items
    /// land in `photoPickerItems`, the `.onChange` fires, the
    /// modifier auto-closes on selection. iOS 17+.
    @State private var photoPickerOpenRequested: Bool = false

    /// ADR-0048 — a 1x1 chat is titled with the other person's resolved
    /// name (rename, profile name, verified username). A group is titled from
    /// its members ("Anna, Ivan, Maria +2"), never from the group id (UX spec
    /// section 5.1).
    private var headline: String {
        viewModel.conversationTitle
    }

    /// "@username" in a 1x1 chat, "N members" in a group, and "typing..."
    /// while a typing indicator is live (UX spec section 5.2).
    ///
    /// ADR-0024 — the indicator auto-hides when nobody is typing (the VM nils
    /// the text). ADR-0045 UX §6.2.11 — and never on a dead group: no new
    /// typing signal can arrive, so what would render is whatever was in
    /// flight at the moment of the eviction.
    private var subtitle: String? {
        // docs/ux/connection-state.md — the connection state replaces the
        // line, ahead of a (stale) typing indicator.
        if let key = connection.phase.headerKey { return l10n.t(key) }
        if let typing = viewModel.typingIndicatorText, !viewModel.membershipHasEnded {
            return typing
        }
        return viewModel.conversationSubtitle
    }

    /// The rows the timeline draws: every message except the bookkeeping
    /// system rows and the deleted messages (`docs/ux/message-actions.md`
    /// section 9: only one in its 2-second going is still drawn), laid out
    /// into days and runs (UX spec section 5.2) over what remains.
    private func timelineEntries(callLinkEnds: CallLinkEnd.Summary) -> [ChatTimeline.Entry] {
        let held = viewModel.heldDeletedIds
        return ChatTimeline.layout(
            messages: viewModel.messages.filter {
                DeletedRows.isDrawn($0, held: held)
                    && (!ChatTimeline.isHiddenSystemRow($0, isGroup: viewModel.presentsAsGroup)
                        // `docs/ux/call-links.md` section 3.1 — a `call ended`
                        // row is drawn only when its card is not.
                        || callLinkEnds.standaloneRowIds.contains($0.messageId))
            },
            nowMs: ChatRepository.nowMs(),
            calendar: .current,
            locale: l10n.locale,
            parseMs: ChatRepository.parseDsTimestampMs)
    }

    /// The last row the timeline draws, for the scroll-to-bottom.
    /// The anchor at the end of the timeline (see the list's last view).
    private static let timelineBottomId = "timeline-bottom"

    /// Scroll to the end of the timeline, and again once the lazy stack has
    /// measured the new rows: a photo or a video note is far taller than the
    /// estimate it is first laid out with, and one scroll stopped short of it
    /// (seen on an iPhone 2026-11-10: the newest video note half off screen).
    private func scrollToNewest(_ proxy: ScrollViewProxy, animated: Bool = true) {
        if animated {
            withAnimation {
                proxy.scrollTo(Self.timelineBottomId, anchor: .bottom)
            }
        } else {
            proxy.scrollTo(Self.timelineBottomId, anchor: .bottom)
        }
        Task { @MainActor in
            for delayMs in [0, 150, 600] {
                try? await Task.sleep(for: .milliseconds(delayMs))
                proxy.scrollTo(Self.timelineBottomId, anchor: .bottom)
            }
        }
    }

    private var lastDrawnMessageId: Int64? {
        let held = viewModel.heldDeletedIds
        let standalone = callLinkEnds.standaloneRowIds
        return viewModel.messages.last(where: {
            DeletedRows.isDrawn($0, held: held)
                && (!ChatTimeline.isHiddenSystemRow($0, isGroup: viewModel.presentsAsGroup)
                    || standalone.contains($0.messageId))
        })?.messageId
    }

    /// `docs/ux/call-links.md` section 3.1 — the ends of the call links this
    /// chat holds, over the rows it draws.
    private var callLinkEnds: CallLinkEnd.Summary {
        let held = viewModel.heldDeletedIds
        return CallLinkEnd.summary(
            viewModel.messages.filter { DeletedRows.isDrawn($0, held: held) },
            ownOrigin: CallInviteUrl.defaultOrigin,
            parseMs: ChatRepository.parseDsTimestampMs)
    }

    /// See `messagesList`.
    @State private var messagesWidth: CGFloat = 0

    /// The time the call affordances are evaluated at. Driven by a timer
    /// into one state value rather than by `TimelineView`s: the banner's
    /// was harmless, the toolbar's caused the layout loop described at the
    /// call buttons, and one clock for both keeps them in step.
    @State private var now = Date()
    private static let affordanceClock = Timer.publish(every: 10, on: .main, in: .common).autoconnect()

    @ViewBuilder
    private var messagesList: some View {
        // The width the bubbles size against, read with `onGeometryChange` on
        // the screen's outer column (`chatBody`) so it is written only when it
        // actually changes, and not on the list, whose own width moves with
        // its rows. Until the first read arrives the rows size against a
        // conservative width.
        messagesColumn(width: messagesWidth > 0 ? messagesWidth : 360)
            .overlay(alignment: .bottomTrailing) { unseenReactionsButton }
    }

    /// Reactions-and-emoji spec section 12 — a round heart button with the
    /// count; jumps to the oldest such message and highlights it.
    @ViewBuilder
    private var unseenReactionsButton: some View {
        let ids = viewModel.unseenReactionIds
        if let oldest = ids.first {
            Button {
                jumpToQuoted(oldest)
                viewModel.repositoryMarkSeen(oldest)
            } label: {
                ZStack(alignment: .topTrailing) {
                    LkIconView(.heartFill, size: 20, relativeTo: nil)
                        .foregroundStyle(Color.lakkoAccent)
                        .frame(width: 44, height: 44)
                        .background(Circle().fill(Color.lakkoSurface))
                        .overlay(Circle().stroke(Color.lakkoBorder, lineWidth: 0.5))
                    Text(ids.count.formatted(.number.locale(l10n.locale)))
                        .font(.caption2.weight(.semibold))
                        .foregroundStyle(Color.lakkoAccentForeground)
                        .padding(.horizontal, 5)
                        .background(Capsule().fill(Color.lakkoAccent))
                        .offset(x: 4, y: -4)
                }
            }
            .buttonStyle(.plain)
            .padding(16)
            .accessibilityLabel(l10n.t("chat.reaction.unseen_a11y", counts: ["count": UInt64(ids.count)]))
        }
    }

    @ViewBuilder
    private func messagesColumn(width: CGFloat) -> some View {
        ScrollViewReader { scrollProxy in
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 0) {
                    // UX section 10 — the creation row stays as the
                    // timeline's first row; the solo block goes when a second
                    // person lands.
                    if viewModel.createdHere {
                        Text(l10n.t("group_solo.created"))
                            .font(.footnote)
                            .foregroundStyle(Color.lakkoTextMuted)
                            .frame(maxWidth: .infinity, alignment: .center)
                            .padding(.top, 16)
                    }
                    if viewModel.isAloneInGroup {
                        soloGroupBlock
                    }
                    // Section 9 — a conversation whose every message was
                    // deleted reads as one with no messages yet.
                    if !viewModel.messages.contains(where: viewModel.isDrawn) {
                        if !viewModel.isAloneInGroup { emptyHint }
                    } else {
                        let linkEnds = callLinkEnds
                        let entries = timelineEntries(callLinkEnds: linkEnds)
                        ForEach(entries, id: \.message.id) { entry in
                            if let dateLabel = entry.dateLabel {
                                DateSeparator(label: dateLabel)
                            }
                            // Section 8 — while selecting, each row gets a
                            // mark at its leading edge and the whole row is
                            // the toggle; a row that cannot be acted on shows
                            // no mark and takes no tap.
                            Color.clear.frame(height: 0)
                                .onAppear { viewModel.noteRowShown(entry.message) }
                            let rowSelection = selectionRowState(for: entry.message)
                            Group {
                            if blockedCollapsed(entry.message) {
                                collapsedBlockedRow(entry.message)
                            } else {
                            SelectableMessageRow(
                                state: rowSelection,
                                accessibilityName: MessageSelection.accessibilityName(
                                    text: entry.message.deleted ? "" : entry.message.text,
                                    attachmentCount: entry.message.attachments.count),
                                onToggle: { toggleSelection(entry.message.messageId) }
                            ) {
                            MessageRow(
                                message: entry.message,
                                ownIdentity: viewModel.ownIdentity,
                                // ADR-0048 — who wrote an incoming group
                                // message, resolved from the identity stored
                                // at receipt (C-68). A 1x1 needs no label;
                                // a run shows it once.
                                authorName: viewModel.presentsAsGroup
                                    && entry.message.direction == .incoming
                                    ? entry.message.authorKeyB64.flatMap {
                                        viewModel.personName(signatureKeyB64: $0)
                                    }
                                    : nil,
                                showsSenderColumn: viewModel.presentsAsGroup
                                    && entry.message.direction == .incoming,
                                startsRun: entry.startsRun,
                                timeLabel: entry.timeLabel,
                                // UX spec section 5.2 — about 78 percent of
                                // the timeline width.
                                maxBubbleWidth: width * 0.78,
                                conversationIdHex: viewModel.groupIdHex,
                                callLinkEndedAtMs: linkEnds.endedAtMs,
                                reactorNames: { emoji in
                                    entry.message.heldReactions
                                        .filter { $0.emoji == emoji }
                                        .compactMap { viewModel.personName(signatureKeyB64: $0.reactor) }
                                },
                                // ADR-0045 UX §6.2.5 — the same predicate the
                                // composer is gated on.
                                actionsAvailable: viewModel.messageActionsAvailable,
                                sendActionsAvailable: viewModel.sendActionsAvailable,
                                retryAvailable: !viewModel.peerStartedOver,
                                quotedAuthorDeleted: viewModel.quotedAuthorDeleted(entry.message),
                                // ADR-0024 — "Sent" / "Read" glyph on our own
                                // messages, derived from the other members'
                                // read watermarks.
                                readState: viewModel.readState(of: entry.message),
                                onRetrySend: { viewModel.onRetrySend(localId: $0) },
                                outboxProgress: viewModel.outboxProgress(entry.message),
                                onPreview: openAttachmentPreview,
                                onEdit: {
                                    if entry.message.content != nil {
                                        contentScreen = .article(editing: entry.message)
                                    } else {
                                        viewModel.beginEdit(entry.message)
                                    }
                                },
                                onDelete: { viewModel.deleteMessage(entry.message) },
                                contentContext: entry.message.content == nil ? nil : contentContext,
                                contentActions: contentMenuActions(entry.message),
                                onContentAction: { performContentAction($0, entry.message) },
                                onReact: { emoji in
                                    viewModel.react(to: entry.message, emoji: emoji)
                                },
                                // ADR-0047 §4 — the reaction bar's `+`.
                                onMoreReactions: {
                                    picker = PickerRequest(mode: .reaction, message: entry.message)
                                },
                                reactionRow: viewModel.reactionRow(for: entry.message),
                                chipRow: viewModel.reactionChips(for: entry.message),
                                showsCapLine: viewModel.capLineMessageId == entry.message.id,
                                onQuickReact: { viewModel.quickReact(to: entry.message) },
                                onShowReactors: { emoji in
                                    reactorsRequest = ReactorsRequest(message: entry.message, emoji: emoji)
                                },
                                // `docs/ux/calls.md` section 6 — tapping a
                                // call row calls back, the same way the
                                // header's phone button does.
                                onCallBack: { viewModel.onCallButton(video: $0) },
                                // ADR-0052 — Reply arms the composer with a
                                // snapshot of this message.
                                onReply: { viewModel.beginReply(entry.message) },
                                // Section 3.1 "tap to jump" — the quote's
                                // target, by message id.
                                onQuoteTap: jumpToQuoted,
                                // ADR-0052 decision 2 — Forward opens the
                                // picker; the attribution line leads to the
                                // original when this device holds it.
                                onForward: { viewModel.beginForward(entry.message) },
                                onForwardTap: jumpToForwardOrigin,
                                // `docs/ux/call-links.md` section 3 — `Join` on
                                // a call invitation opens the call through the
                                // same intake a tapped link goes through.
                                onJoinCallInvite: { inviteIntake.handle($0) },
                                // `docs/ux/message-links.md` section 2 — a Lakko
                                // link in the text opens the same way.
                                onOpenOwnLink: { inviteIntake.handle($0) },
                                // ADR-0052 decision 3 / section 4.1 — `Pin`
                                // or `Unpin` after Forward; the sheet decides
                                // who it is for.
                                pinState: viewModel.pinMenuState(for: entry.message),
                                onPin: { viewModel.beginPin(entry.message) },
                                // ADR-0065 — Save under Pin.
                                saveState: viewModel.saveMenuState(for: entry.message, saved: saved.entries),
                                onToggleSave: { viewModel.toggleSave(entry.message) },
                                // Section 8 — the menu's Select enters the
                                // mode with this message; while in it the
                                // menu does not open.
                                selecting: selection != nil,
                                onSelect: { enterSelection(with: entry.message.messageId) },
                                quotesOwnMessage: viewModel.quotesOwnMessage(entry.message),
                                // ADR-0099 / UX 2.1 — Report on someone else's
                                // message: its author, with this message.
                                // Built on tap: it reads the whole timeline.
                                onReport: viewModel.canReport(entry.message)
                                    ? { reportRequest = viewModel.reportRequest(for: entry.message) }
                                    : nil
                            )
                            }
                            }
                            }
                            // Tighter inside a run, a clear gap between runs.
                            .padding(.top, entry.startsRun ? 10 : 2)
                            // Section 3.1 — the jumped-to row is tinted with
                            // the surface used for a pressed row, briefly;
                            // section 8 — a selected row keeps that tint.
                            .background(
                                highlightedMessageId == entry.message.messageId
                                    || rowSelection == .selected
                                    ? Color.lakkoSurfaceSelected : Color.clear
                            )
                            // `docs/ux/message-actions.md` section 9 — a row
                            // seen going holds "Message deleted", then its
                            // height goes to zero.
                            .modifier(DeletedRowCollapse(phase: viewModel.deletedPhase(entry.message.messageId)))
                            .id(entry.message.messageId)
                        }
                    }
                    // ADR-0047 — outgoing media still uploading (or failed):
                    // shown in the timeline immediately with a determinate
                    // ring, or `Not sent · Retry`. Nothing has reached the
                    // other side until the row is replaced by the sent message.
                    ForEach(media.pendingSends) { pending in
                        PendingMediaRow(pending: pending) {
                            media.retry(sendId: pending.id)
                        }
                        .padding(.top, 10)
                        .id("pending-\(pending.id)")
                    }
                    // ADR-0045 UX §6.2.5 — the terminal row.
                    //
                    // It goes in the TIMELINE, not in a banner: it is an
                    // outcome that happened at a definite point in the
                    // transcript. A row marks WHERE the history stops,
                    // survives scrollback and needs no dismissal state. It
                    // renders after the list because it is not a
                    // `ChatMessage` (nothing produced it on the wire) and
                    // the state is terminal. Carried by TEXT, never by hue
                    // or an icon, and never announced over what the reader
                    // is doing.
                    if let row = viewModel.terminalRowCopy {
                        VStack(spacing: 4) {
                            Text(row.headline)
                            Text(row.consequence)
                        }
                        .font(.footnote)
                        .foregroundStyle(Color.lakkoTextMuted)
                        .multilineTextAlignment(.center)
                        .frame(maxWidth: .infinity, alignment: .center)
                        .padding(.top, 12)
                        .accessibilityElement(children: .combine)
                    }
                    // The very end of the timeline: what "scroll to the
                    // newest" scrolls to, so the last row is whole even
                    // while the lazy stack is still measuring it.
                    Color.clear
                        .frame(height: 1)
                        .id(Self.timelineBottomId)
                        .accessibilityHidden(true)
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
                // The content's bottom edge in the scroll view's own space,
                // read on the whole stack (always laid out) rather than on
                // the bottom anchor, which a lazy stack drops once it is far
                // off screen and would then report a stale position.
                .onGeometryChange(for: CGFloat.self) { proxy in
                    proxy.frame(in: .named(Self.timelineSpace)).maxY
                } action: { maxY in
                    timelineContentMaxY = maxY
                }
            }
            .coordinateSpace(name: Self.timelineSpace)
            // Keep the bottom of the content where it is when the content or
            // the visible frame changes size. Without it the scroll view keeps
            // its offset from the top, and a lazy stack whose rows it has not
            // drawn yet are sized by estimate can fail to settle: seen on
            // 2026-11-25 with the keyboard up (a visible frame of about 337 pt)
            // over 320 pt GIF and photo rows, where each layout pass changed
            // which rows were drawn, the estimate of the rows above moved the
            // content size by about 1300 pt, the drawn rows changed again, and
            // the app spun at full CPU without drawing a frame. Anchored at the
            // bottom, a changed estimate above the visible rows no longer moves
            // them. Not `defaultScrollAnchor(.bottom)` for every role: that
            // also bottom-aligns a chat shorter than the screen (see the open
            // at the newest message below).
            .modifier(TimelineBottomAnchor())
            // The keyboard rising (tapping the composer, or the composer
            // taking focus again after the edit sheet), the pinned bar or any
            // other bar appearing: the scroll view gets shorter and keeps its
            // offset from the top, which put the newest rows under the
            // composer. A conversation that was at its newest message stays
            // there; one scrolled up keeps its place.
            .onGeometryChange(for: CGFloat.self) { proxy in
                proxy.size.height
            } action: { height in
                let old = timelineViewportHeight
                timelineViewportHeight = height
                guard TimelineFollow.staysAtBottom(
                    contentMaxY: timelineContentMaxY,
                    oldViewportHeight: old,
                    newViewportHeight: height
                ) else { return }
                scrollProxy.scrollTo(Self.timelineBottomId, anchor: .bottom)
            }
            .onAppear {
                // Open at the newest message. The view model is handed the
                // thread's messages before this view exists (`sync(state:)`
                // runs in its init), so the count below never changes on
                // open and a long chat used to appear at the top of its
                // history. Not `defaultScrollAnchor(.bottom)`: that also
                // bottom-aligns a chat shorter than the screen, which web
                // does not do. The second call runs after the lazy stack has
                // laid its rows out, when the first one may have had nothing
                // to measure yet.
                //
                // Only on the FIRST appearance: a back from a screen pushed
                // over the chat (the group's info, a contact) appears this
                // view again, and the conversation must return as it was left
                // (`docs/ux/conversation-info.md` section 3).
                guard !timelineOpenedAtNewest else { return }
                timelineOpenedAtNewest = true
                guard lastDrawnMessageId != nil else { return }
                scrollToNewest(scrollProxy, animated: false)
            }
            .onChange(of: viewModel.messages.count) { _, _ in
                // Scroll to the latest message whenever the list grows.
                guard lastDrawnMessageId != nil else { return }
                scrollToNewest(scrollProxy)
            }
            .onChange(of: media.pendingSends.count) { old, new in
                guard new > old else { return }
                scrollToNewest(scrollProxy)
            }
            .onChange(of: quoteJump) { _, jump in
                // ADR-0052 / section 3.1 — scroll to the quoted row (the same
                // anchor ids the list uses to reach the bottom) and highlight
                // it for about a second and a half.
                guard let jump else { return }
                withAnimation {
                    scrollProxy.scrollTo(jump.messageId, anchor: .center)
                    highlightedMessageId = jump.messageId
                }
                Task { @MainActor in
                    try? await Task.sleep(for: .seconds(Self.jumpHighlightSeconds))
                    if highlightedMessageId == jump.messageId {
                        withAnimation { highlightedMessageId = nil }
                    }
                }
            }
        }
    }

    /// Section 3.1 "tap to jump" — act only when the quoted message is in the
    /// timeline this device holds; otherwise do nothing and say nothing ("a
    /// quote is not a promise that the original exists").
    private func jumpToQuoted(_ messageId: Int64) {
        // ADR-0073 R.7 case 1 — a reply flushed into a successor group
        // carries target 0: the quote is drawn, and there is nowhere to jump
        // (an unsent row also has id 0 and is not what was quoted).
        guard messageId != HeldSend.replyNoJumpTarget else { return }
        // Section 9 — a deleted message is not in the timeline: the quote
        // keeps its snapshot and a tap on it does nothing.
        guard viewModel.messages.contains(where: {
            $0.messageId == messageId && !$0.deleted && !ChatTimeline.isHiddenSystemRow($0)
        }) else { return }
        quoteJump = QuoteJump(messageId: messageId, nonce: (quoteJump?.nonce ?? 0) + 1)
    }

    /// ADR-0052 decision 2 / section 5.1 "tap to jump" — the attribution of a
    /// forwarded message was tapped. When the original is in THIS
    /// conversation it is the same scroll a quote makes; when it is in
    /// another one this device holds, that conversation is opened with the
    /// message to show; otherwise nothing happens and nothing is said.
    private func jumpToForwardOrigin(_ forward: ForwardRef) {
        guard let target = viewModel.forwardOriginJump(of: forward) else { return }
        if target.groupIdHex == viewModel.groupIdHex {
            jumpToQuoted(target.messageId)
        } else {
            onOpenConversation(target.groupIdHex, target.messageId)
        }
    }

    /// Take the jump another screen asked for, once the timeline has had a
    /// moment to lay out — a `scrollTo` issued in the same tick the list
    /// appears has nothing to scroll yet.
    private func consumePendingJump() {
        guard let messageId = viewModel.takePendingJump() else { return }
        Task { @MainActor in
            try? await Task.sleep(for: .milliseconds(350))
            jumpToQuoted(messageId)
        }
    }

    @ViewBuilder
    /// ADR-0087 section 10 / UX 10 — a group of one: "Only you are here."
    /// with `Add members` and `Copy invite link`. Goes when a second person
    /// lands.
    private var soloGroupBlock: some View {
        VStack(spacing: 12) {

            Text(l10n.t("group_solo.only_you"))
                .font(.body)
                .foregroundStyle(Color.lakkoTextMuted)
            HStack(spacing: 12) {
                if viewModel.canManageMembers {
                    Button(l10n.t("group_solo.add_members")) { onOpenAddMembers() }
                        .buttonStyle(.bordered)
                    Button(l10n.t("group_solo.copy_invite")) {
                        Task { @MainActor in
                            if let link = await viewModel.mintInviteLinkForCopy() {
                                MessageClipboard.copy(link)
                            }
                        }
                    }
                    .buttonStyle(.bordered)
                }
            }
        }
        .tint(Color.lakkoAccent)
        .frame(maxWidth: .infinity, alignment: .center)
        .padding(.vertical, 24)
    }

    @ViewBuilder
    private var emptyHint: some View {
        VStack(alignment: .leading, spacing: 8) {
            // ADR-0045 UX §6.2 — the empty-timeline copy invites a send, and
            // once the membership has ended that is an invitation the composer
            // below can no longer accept. The terminal row that follows carries
            // the whole of what there is to say.
            if viewModel.membershipHasEnded {
                EmptyView()
            } else if viewModel.threadKnown {
                Text(l10n.t("chat.timeline.empty"))
                    .font(.body)
                    .foregroundStyle(Color.lakkoTextMuted)
                    .frame(maxWidth: .infinity, alignment: .center)
                    .padding(.top, 40)
            } else {
                Text(l10n.t("common.loading"))
                    .font(.body)
                    .foregroundStyle(.secondary)
                Text(l10n.t("chat.timeline.setting_up"))
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
        }
    }

    /// VoiceOver label for a toolbar call button — says "Join" when the tap
    /// joins the live group call rather than starting a new one.
    @ViewBuilder
    private func callButton(video: Bool) -> some View {
        Button {
            // A live group call this device is not in is JOINED; else
            // a group chat (>2 members) starts an SFU call (multi-party
            // + SFrame) and a 1×1 chat stays P2P.
            viewModel.onCallButton(video: video)
        } label: {
            LkIconView(video ? .video : .phone, size: 24)
        }
        .accessibilityLabel(callButtonLabel(video: video))
        .disabled(viewModel.chatCallAction == .unavailable)
    }

    private func callButtonLabel(video: Bool) -> String {
        if case .joinable = viewModel.groupCallAffordance() {
            return l10n.t(video ? "chat.call.join_video" : "chat.call.join")
        }
        return l10n.t(video ? "chat.call.video" : "chat.call.voice")
    }

    /// "Group call in progress" — shown while this chat has a live group call
    /// this device is not in. Join connects to that call id; nothing here can
    /// start a second call.
    private struct GroupCallBanner: View {
        @ObservedObject private var l10n = Localization.shared
        let affordance: GroupCallAffordance
        let busy: Bool
        let joinAvailable: Bool
        let onJoin: (Bool) -> Void

        var body: some View {
            if case .joinable(_, let joinedCount, _) = affordance {
                VStack(alignment: .leading, spacing: 8) {
                    HStack(spacing: 10) {
                        LkIconView(.phoneConnectionFill, size: 20)
                            .foregroundStyle(.white)
                            .accessibilityHidden(true)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(l10n.t("chat.call.group_in_progress"))
                                .font(.headline)
                                .foregroundStyle(.white)
                            Text(Self.joinedText(joinedCount))
                                .font(.caption2)
                                .foregroundStyle(.white.opacity(0.85))
                        }
                        Spacer()
                        if busy {
                            ProgressView().tint(.white)
                        }
                    }
                    HStack(spacing: 8) {
                        Button(l10n.t("chat.call.join_short")) { onJoin(false) }
                            .buttonStyle(.borderedProminent)
                            .tint(.white)
                            .foregroundStyle(.green)
                        Button(l10n.t("chat.call.join_video")) { onJoin(true) }
                            .buttonStyle(.bordered)
                            .tint(.white)
                    }
                    .disabled(busy || !joinAvailable)
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 10)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(Color.green)
                .accessibilityElement(children: .contain)
            }
        }

        static func joinedText(_ count: Int) -> String {
            switch count {
            case 0: return Localization.text("chat.call.group_starting")
            default:
                return Localization.text("chat.call.group_people", counts: ["count": UInt64(max(0, count))])
            }
        }
    }

    /// `docs/ux/group-and-channel-privacy.md` section 8.1 — `3 requests to
    /// join · Review`, the same bar shape as ``GroupCallBanner``.
    private struct JoinRequestsBar: View {
        @ObservedObject private var l10n = Localization.shared
        let banner: JoinRequestSignals.Banner
        let onReview: () -> Void

        var body: some View {
            HStack(spacing: 10) {
                LkIconView(.personFill, size: 20)
                    .foregroundStyle(Color.lakkoAccent)
                    .accessibilityHidden(true)
                Text(banner.text)
                    .font(.headline)
                    .foregroundStyle(Color.lakkoText)
                Spacer()
                Button(l10n.t("chat.join_requests.review"), action: onReview)
                    .buttonStyle(.borderedProminent)
                    .tint(Color.lakkoAccent)
                    .foregroundStyle(Color.lakkoAccentForeground)
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 10)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Color.lakkoAccentSoft)
            .accessibilityElement(children: .contain)
        }
    }

    // MARK: - `docs/ux/message-actions.md` section 8 — selection mode

    /// Section 8's row gate, over the same facts the single actions gate on
    /// (own is not among them: a row is selectable whether or not it is own,
    /// Delete's own-only rule is read over the whole selection at the bar).
    private func isSelectable(_ message: ChatMessage) -> Bool {
        MessageSelection.canSelect(
            actionsAvailable: viewModel.messageActionsAvailable,
            isSystemRow: message.direction == .system,
            hasId: message.messageId > 0,
            deleted: message.deleted || message.unsupportedVersion != nil,
            sendComplete: message.ack == .sent)
    }

    /// What the row draws for `message`: nothing outside the mode, no mark for
    /// a row that cannot be acted on, else its mark.
    private func selectionRowState(for message: ChatMessage) -> SelectionRowState {
        guard let selection else { return .notSelecting }
        guard isSelectable(message) else { return .notSelectable }
        return selection.contains(message.messageId) ? .selected : .unselected
    }

    /// Section 8, "Entering" — with the message the card was opened on
    /// already selected. The menu is closed by the time this runs.
    private func enterSelection(with messageId: Int64) {
        bulkNotice = nil
        selection = MessageSelection(initial: messageId)
    }

    /// Section 8, "Leaving" — Cancel, a completed action; the selection is
    /// cleared with the mode.
    private func leaveSelection() {
        selection = nil
        bulkNotice = nil
        confirmBulkDelete = false
        bulkForwardOpen = false
    }

    private func toggleSelection(_ messageId: Int64) {
        guard selection != nil, !bulkRunning else { return }
        bulkNotice = nil
        selection?.toggle(messageId)
    }

    /// The selected messages in the timeline's order, oldest first, over the
    /// rows the timeline draws now (a message that stopped being selectable
    /// since it was tapped is dropped rather than acted on).
    private var selectedMessagesOldestFirst: [ChatMessage] {
        guard let selection else { return [] }
        let drawn = viewModel.messages.filter { !ChatTimeline.isHiddenSystemRow($0) && isSelectable($0) }
        let ordered = selection.selectedInOrder(of: drawn.map(\.messageId))
        let byId = Dictionary(drawn.map { ($0.messageId, $0) }, uniquingKeysWith: { first, _ in first })
        return ordered.compactMap { byId[$0] }
    }

    /// Section 8 — Delete's own-only gate, read once for the whole selection.
    private var selectionIsAllOwn: Bool {
        selectedMessagesOldestFirst.allSatisfy { $0.direction == .outgoing }
    }

    /// The selection holds a message carrying a channel invitation card,
    /// which is never forwarded (maintainer, 2026-11-13).
    private var selectionHoldsInvitation: Bool {
        selectedMessagesOldestFirst.contains {
            $0.invitationLine(conversationIdHex: viewModel.groupIdHex) != nil
        }
    }

    /// Section 8 — the bar that takes the composer's slot: `Forward` and
    /// `Delete`, each with its icon and label, and the helper line under it
    /// when Delete is disabled for someone else's message (or the progress
    /// copy after a run stopped short).
    @ViewBuilder
    private func selectionActionBar(_ selection: MessageSelection) -> some View {
        let allOwn = selectionIsAllOwn
        // ADR-0092 — a selection holding a poll, a checklist or a card that
        // may not be shared cannot be forwarded as a whole; nor one holding a
        // channel invitation card (maintainer, 2026-11-13).
        let forwardEnabled = selection.forwardEnabled(holdsInvitation: selectionHoldsInvitation)
            && selection.forwardEnabled(
                allForwardable: selectedMessagesOldestFirst.allSatisfy(viewModel.isForwardable))
        let helper = bulkNotice ?? selection.deleteHelper(allOwn: allOwn)
        VStack(spacing: 6) {
            HStack(spacing: 0) {
                Button {
                    bulkNotice = nil
                    bulkForwardOpen = true
                } label: {
                    Label(l10n.t("chat.message.forward"), icon: .forward)
                        .font(.body.weight(.medium))
                        .frame(maxWidth: .infinity, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .foregroundStyle(Color.lakkoAccent)
                .disabled(!forwardEnabled || bulkRunning)
                .opacity(forwardEnabled && !bulkRunning ? 1 : 0.4)
                .accessibilityIdentifier("selection-forward")
                // ADR-0065 / UX section 2 — Save acts on the whole set.
                Button {
                    bulkNotice = nil
                    runBulkSave()
                } label: {
                    Label(l10n.t("chat.select.save"), icon: .bookmark)
                        .font(.body.weight(.medium))
                        .frame(maxWidth: .infinity, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .foregroundStyle(Color.lakkoAccent)
                .disabled(!selection.saveEnabled || bulkRunning)
                .opacity(selection.saveEnabled && !bulkRunning ? 1 : 0.4)
                .accessibilityIdentifier("selection-save")
                Button {
                    bulkNotice = nil
                    confirmBulkDelete = true
                } label: {
                    Label(l10n.t("common.delete"), icon: .trash)
                        .font(.body.weight(.medium))
                        .frame(maxWidth: .infinity, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .foregroundStyle(Color.lakkoDanger)
                .disabled(!selection.deleteEnabled(allOwn: allOwn) || bulkRunning)
                .opacity(selection.deleteEnabled(allOwn: allOwn) && !bulkRunning ? 1 : 0.4)
                .accessibilityIdentifier("selection-delete")
            }
            if let helper {
                Text(helper)
                    .font(.footnote)
                    .foregroundStyle(bulkNotice == nil ? Color.lakkoTextMuted : Color.lakkoDanger)
                    .frame(maxWidth: .infinity, alignment: .center)
                    .accessibilityIdentifier("selection-helper")
            }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
        .lakkoClearOfWindowCorners(.horizontal)
        .background(Color.lakkoSurface)
        .accessibilityIdentifier("selection-action-bar")
    }

    /// ADR-0065 — save the selected set in one go; on success leave the mode.
    private func runBulkSave() {
        let messages = selectedMessagesOldestFirst.filter { !$0.deleted }
        guard !messages.isEmpty, !bulkRunning else { return }
        bulkRunning = true
        Task { @MainActor in
            do {
                try await viewModel.saveMessagesAwaiting(messages)
                bulkRunning = false
                leaveSelection()
            } catch {
                bulkRunning = false
                bulkNotice = l10n.t("chat.error.save")
            }
        }
    }

    /// Section 8 — on confirmation, one delete per message, oldest first,
    /// stopping at the first failure with the unsent ones still selected;
    /// full success leaves the mode.
    private func runBulkDelete() {
        let messages = selectedMessagesOldestFirst
        guard !messages.isEmpty, !bulkRunning else { return }
        bulkRunning = true
        Task { @MainActor in
            let outcome = await viewModel.bulkDelete(messages)
            bulkRunning = false
            finish(outcome, kind: .delete, onSuccess: {})
        }
    }

    /// Section 8 — one forward per message, oldest first; on full success
    /// leave the mode and go to the target, where the forwards are the newest
    /// bubbles in their original order; on a failure stay here with the unsent
    /// ones still selected.
    private func runBulkForward(to targetGroupIdHex: String) {
        // A channel invitation card is never forwarded (maintainer,
        // 2026-11-13): Forward is disabled for such a selection; this is the
        // floor.
        guard !selectionHoldsInvitation else { return }
        let messages = selectedMessagesOldestFirst
        guard !messages.isEmpty, !bulkRunning else { return }
        bulkRunning = true
        Task { @MainActor in
            let outcome = await viewModel.bulkForward(messages, to: targetGroupIdHex)
            bulkRunning = false
            finish(outcome, kind: .forward, onSuccess: { onOpenConversation(targetGroupIdHex, nil) })
        }
    }

    private func finish(
        _ outcome: MessageSelection.BulkOutcome<ChatMessage>,
        kind: MessageSelection.BulkKind,
        onSuccess: () -> Void
    ) {
        if outcome.succeeded {
            leaveSelection()
            onSuccess()
        } else {
            selection = MessageSelection(remaining: outcome.remaining.map(\.messageId))
            bulkNotice = MessageSelection.progressLabel(
                kind: kind, done: outcome.done, total: outcome.total)
        }
    }

    /// ADR-0045 UX §6.2.5 — the composer is REPLACED, not disabled, once this
    /// device's membership has ended.
    ///
    /// §5.3 argues a pending row's `Remove` must stay visible-but-disabled,
    /// because hiding it would read as the permission having vanished when it
    /// is merely suspended. The permission here has vanished, permanently and
    /// by design, so the rule inverts: disable while the state is TRANSIENT,
    /// replace when it is TERMINAL. A disabled Send button on a group you will
    /// never be in again is a control promising a future it does not have.
    /// Section 13 — up to eight matching emoji above the composer while the
    /// caret ends `:` and two or more letters; a tap replaces `:word`.
    @ViewBuilder
    private var colonStrip: some View {
        if let hit = ColonQuery.find(in: viewModel.draft, caretUtf16: caret.utf16Range?.upperBound) {
            let picks = ColonQuery.suggestions(
                EmojiDataset.bundled, query: hit.query,
                recent: EmojiIndex.loadRecent(accountIdB64: AcceptedContactsStore.boundAccountIdB64))
            if !picks.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 4) {
                        ForEach(picks, id: \.self) { emoji in
                            Button {
                                let end = ColonQuery.replace(hit.range, in: &viewModel.draft, with: emoji)
                                caret.utf16Range = end..<end
                            } label: {
                                Text(emoji).font(.system(size: 26)).frame(width: 40, height: 40)
                            }
                            .buttonStyle(.plain)
                            .accessibilityLabel(EmojiDataset.bundled.byEmoji[emoji]?.name ?? emoji)
                        }
                    }
                    .padding(.horizontal, 8)
                }
                .background(Color.lakkoSurface, in: RoundedRectangle(cornerRadius: LakkoRadius.control))
                .accessibilityElement(children: .contain)
                .accessibilityLabel(l10n.t("chat.emoji.suggestions"))
            }
        }
    }

    @ViewBuilder
    private var composer: some View {
        // ADR-0099 step 3 — a suspended account sends nothing: one muted
        // line in the composer's slot, no send control.
        if accountSuspended {
            SuspendedComposerLine()
        // ADR-0099 / UX 1.2 — in the one-to-one with a blocked person the
        // banner replaces the composer.
        } else if let blocked = blocks.entries.isEmpty ? nil : viewModel.blockedOneToOnePeer {
            blockedBanner(blocked)
        } else {
            unblockedComposer
        }
    }

    /// UX 1.2 — in a group, a blocked person's message is one muted row
    /// (`blockVerdict(.groupMessage)` is `collapse`) until tapped.
    private func blockedCollapsed(_ message: ChatMessage) -> Bool {
        guard viewModel.presentsAsGroup, message.direction == .incoming,
              !revealedBlocked.contains(message.messageId), !blocks.entries.isEmpty else { return false }
        return blocks.verdict(.groupMessage, b64: message.authorKeyB64) == .collapse
    }

    private func collapsedBlockedRow(_ message: ChatMessage) -> some View {
        Button {
            revealedBlocked.insert(message.messageId)
        } label: {
            Text(l10n.t("block.group_row"))
                .font(.footnote)
                .foregroundStyle(Color.lakkoTextMuted)
                .padding(.horizontal, 12)
                .padding(.vertical, 6)
                .background(Capsule().fill(Color.lakkoSurfaceSunken))
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.horizontal, 12)
        }
        .buttonStyle(.plain)
    }

    /// ADR-0099 step 4 — the suspended peer's banner: inline, sunken, an
    /// icon and one sentence, no action (Block is on the card).
    private func suspendedPeerBanner(_ key: Data) -> some View {
        HStack(alignment: .top, spacing: 10) {
            LkIconView(.shieldExclamation, size: 20)
                .foregroundStyle(Color.lakkoTextMuted)
                .accessibilityHidden(true)
            Text(l10n.t("suspended.banner", texts: [
                "name": viewModel.personName(signatureKeyB64: base64Encode(key))
                    ?? ResolvedDisplayName.placeholderSomeone]))
                .font(.footnote)
                .foregroundStyle(Color.lakkoText)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(12)
        .background(Color.lakkoSurfaceSunken)
        .accessibilityElement(children: .combine)
    }

    private func blockedBanner(_ key: Data) -> some View {
        HStack(spacing: 12) {
            Text(l10n.t("block.banner", texts: [
                "name": viewModel.personName(signatureKeyB64: base64Encode(key))
                    ?? ResolvedDisplayName.placeholderSomeone]))
                .font(.footnote)
                .foregroundStyle(Color.lakkoTextMuted)
                .frame(maxWidth: .infinity, alignment: .leading)
            Button(l10n.t("block.unblock")) { BlockList.shared.unblock(key) }
                .foregroundStyle(Color.lakkoAccent)
        }
        .padding(12)
        .lakkoClearOfWindowCorners(.horizontal)
        .background(Color(.systemBackground))
    }

    @ViewBuilder
    private var unblockedComposer: some View {
        switch viewModel.composerSlot {
        case .composer:
            liveComposer
        case .withdrawn(let notice, let draft, let draftLabel):
            withdrawnComposer(notice: notice, draft: draft, draftLabel: draftLabel)
        }
    }

    /// The bar that occupies the composer's own slot so the layout does not
    /// jump. Static text inside that region rather than a live announcement, so
    /// a VoiceOver user reaching the place they type hears why they cannot,
    /// rather than discovering an absence.
    @ViewBuilder
    private func withdrawnComposer(
        notice: String,
        draft: String?,
        draftLabel: String?
    ) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            // The unsent draft, preserved because the commit can land
            // mid-sentence and silently discarding what the user typed is a
            // small data loss with no upside.
            //
            // `Text` + `.textSelection(.enabled)`, NEVER a disabled `TextField`:
            // this is the iOS expression of the cross-platform shape §6.2.5
            // specifies — SELECTABLE, non-editable text. A disabled SwiftUI
            // `TextField` is not selectable at all, so the user would see their
            // own words and be unable to copy them out, which is exactly why
            // the spec names a shape rather than a widget. The treatment
            // matches the invite-link row in the members sheet, which is
            // already selectable-not-editable for the same reason.
            if let draft, let draftLabel {
                VStack(alignment: .leading, spacing: 2) {
                    Text(draftLabel)
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                    Text(draft)
                        .font(.footnote)
                        .textSelection(.enabled)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
            }
            Text(notice)
                .font(.footnote)
                .foregroundStyle(.secondary)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(12)
        .background(Color(.systemBackground))
    }

    @ViewBuilder
    private var liveComposer: some View {
        VStack(spacing: 8) {
            // Reactions-and-emoji spec section 13 — `:word` suggestions.
            colonStrip
            if let err = viewModel.sendError ?? viewModel.tray.problem {
                Text(err.text)
                    .font(.footnote)
                    .foregroundStyle(Color.lakkoDanger)
                    .frame(maxWidth: .infinity, alignment: .leading)
            } else if media.sendLimited {
                // ADR-0065 / UX 4.2 — a media send stopped at the limit.
                Text(l10n.t("chat.attachment.limit.send"))
                    .font(.footnote)
                    .foregroundStyle(Color.lakkoDanger)
                    .frame(maxWidth: .infinity, alignment: .leading)
            } else if media.sendStorageFull {
                // UX storage-full — the server has no room for new files.
                Text(l10n.t("chat.attachment.full.send"))
                    .font(.footnote)
                    .foregroundStyle(Color.lakkoDanger)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            // ADR-0047 §6 — the permission-denied card, above the composer.
            if let denied = media.denied {
                MediaDeniedCard(resource: denied) { media.dismissDenied() }
            }
            if let hint = media.hint {
                Text(hint)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .transition(.opacity)
            }
            // ADR-0052 / `docs/ux/message-actions.md` section 3.1 — the reply
            // strip: what the recipient will see, taken when Reply was chosen.
            if let armed = viewModel.replyingTo {
                ReplyStrip(reply: armed.shown) { viewModel.cancelReply() }
            }
            // `docs/ux/media-messages.md` section 11 — the tray, directly
            // above the message field; hidden when empty.
            if !viewModel.tray.tray.isEmpty || viewModel.tray.limitNotice != nil {
                ComposerTrayView(
                    store: viewModel.tray, callActive: media.callActive,
                    fetchVideo: { [media] ref in try await media.mediaFile(for: ref) })
            }
            // UX spec section 5.2: attach, the growing field, the emoji / GIF
            // picker, then a trailing button that is the microphone with an
            // empty draft and the send arrow otherwise.
            HStack(alignment: .bottom, spacing: 4) {
                if showsRecordingBar {
                    // ADR-0047 §2 — the recording bar stands in for the text
                    // field (and its buttons) while a take is live.
                    RecordingBar(media: media)
                        .frame(maxWidth: .infinity, minHeight: 44)
                } else {
                    // Attach button — opens the Photo / File
                    // confirmationDialog wired at the body level.
                    Button {
                        attachActionSheetPresented = true
                    } label: {
                        composerIcon(.paperclip)
                    }
                    .buttonStyle(.plain)
                    .disabled(viewModel.sending)
                    .accessibilityLabel(l10n.t("chat.composer.attach"))
                    ComposerTextField(
                        text: $viewModel.draft, caret: caret, disabled: viewModel.sending,
                        onReturn: {
                            guard !media.recState.isCapturing else { return }
                            viewModel.onSendClicked()
                        },
                        focus: $composerFocused,
                        onPasteMedia: { openPastedMedia($0) })
                    // ADR-0047 §4 — the smiley opens the picker on Emoji.
                    Button {
                        picker = PickerRequest(mode: .compose, message: nil)
                    } label: {
                        composerIcon(.faceSmiling)
                    }
                    .buttonStyle(.plain)
                    .disabled(viewModel.sending)
                    .accessibilityLabel(l10n.t("chat.composer.emoji_gifs"))
                }
                composerTrailingButton
            }
        }
        .animation(.easeInOut(duration: 0.15), value: media.hint)
        .padding(.horizontal, 8)
        .padding(.vertical, 8)
        // The send / microphone button stays clear of the window's rounded
        // corner and resize grabber in an iPad window (the bar's background
        // still reaches the edge).
        .lakkoClearOfWindowCorners(.horizontal)
        // The bar spans the screen whatever its content measures.
        .frame(maxWidth: .infinity)
        .background(Color.lakkoSurface)
    }

    /// A composer icon button's face: 40 pt square, muted.
    private func composerIcon(_ icon: LkIcon) -> some View {
        LkIconView(icon, size: 20, relativeTo: nil)
            .foregroundStyle(Color.lakkoTextMuted)
            .frame(width: 40, height: 40)
            .contentShape(Rectangle())
    }

    /// The trailing button's send face: a 40 pt accent circle.
    private func sendFace<Content: View>(@ViewBuilder _ content: () -> Content) -> some View {
        ZStack {
            Circle().fill(Color.lakkoAccent)
            content()
                .foregroundStyle(Color.lakkoAccentForeground)
        }
        .frame(width: 40, height: 40)
        .padding(2)
    }

    /// ADR-0047 — the recording bar replaces the text field once a take is
    /// running, locked, finishing or in preview.
    private var showsRecordingBar: Bool {
        switch media.recState {
        // UX spec §3.1 — a press whose tap-or-hold verdict has not arrived
        // yet has started nothing, so the composer stays put: a tap must not
        // make the text field flicker out and back.
        case .idle, .pressing, .requesting: return false
        case .recording, .locked, .finalizing, .preview: return true
        }
    }

    /// ADR-0047 §1 — Send while the field or the tray has content, otherwise
    /// the hold-to-record button (mic or camera). While a take is locked the
    /// slot is Stop; in preview it is Send.
    @ViewBuilder
    private var composerTrailingButton: some View {
        switch media.recState {
        case .locked:
            Button { media.stopLocked() } label: {
                ZStack {
                    Circle().fill(Color.lakkoDanger)
                    LkIconView(.stopFill, size: 20)
                        .foregroundStyle(Color.white)
                }
                .frame(width: 40, height: 40)
                .padding(2)
            }
            .buttonStyle(.plain)
            .accessibilityLabel(l10n.t("chat.record.stop"))
        case .finalizing:
            ProgressView()
                .frame(width: 44, height: 44)
        case .preview:
            Button { media.sendPreview() } label: {
                sendFace { LkIconView(.sendFill, size: 20) }
            }
            .buttonStyle(.plain)
            .accessibilityLabel(l10n.t("chat.record.send"))
        // `.pressing` belongs here and nowhere else: SwiftUI drops a gesture
        // whose view leaves the hierarchy, so the button deciding tap from
        // hold has to be the same button throughout the press.
        case .idle, .pressing, .requesting, .recording:
            if composerHasContent, !media.recState.isCapturing {
                Button(action: viewModel.onSendClicked) {
                    sendFace {
                        if viewModel.sending {
                            ProgressView().controlSize(.small)
                                .tint(Color.lakkoAccentForeground)
                        } else {
                            LkIconView(.sendFill, size: 20)
                        }
                    }
                }
                .buttonStyle(.plain)
                .disabled(viewModel.sending || !viewModel.tray.tray.canSend(hasText: draftHasText, sendsUnfinished: true))
                .accessibilityLabel(l10n.t("chat.composer.send"))
            } else {
                RecordButton(media: media)
            }
        }
    }

    private var draftHasText: Bool {
        !viewModel.draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    private var composerHasContent: Bool {
        draftHasText || !viewModel.tray.tray.isEmpty
    }

    /// `docs/ux/attachments.md` section 2.5 — a pasted photo or video joins
    /// the composer tray, as a picked one does.
    private func openPastedMedia(_ providers: [NSItemProvider]) {
        let tray = viewModel.tray
        Task {
            for loaded in await PastedMedia.load(providers) {
                switch loaded {
                case .photo(let data): tray.add([.photo(data)])
                case .video(let url): tray.add([.video(url)])
                case .failed(let isVideo):
                    tray.report(
                        .key(isVideo ? "chat.attachment.error.open_video" : "chat.attachment.error.open_photo"))
                }
            }
        }
    }

    /// File-importer handoff — read the URL's bytes + sniff
    /// MIME from the security-scoped resource. The URL is
    /// granted to us with a coordinated access scope; we wrap
    /// the read in `startAccessingSecurityScopedResource()` so
    /// iCloud / file-provider paths work without an
    /// `NSFileCoordinator` ceremony.
    private func readFileURL(_ url: URL) -> AttachmentPayload? {
        let didStart = url.startAccessingSecurityScopedResource()
        defer { if didStart { url.stopAccessingSecurityScopedResource() } }
        guard let bytes = try? Data(contentsOf: url) else { return nil }
        // UTType from the path extension — iOS keeps the
        // canonical type registry mapping (e.g. `.txt` →
        // `public.plain-text`). `preferredMIMEType` then
        // returns `text/plain`.
        let utt = UTType(filenameExtension: url.pathExtension)
        let mime = utt?.preferredMIMEType
        let name = url.lastPathComponent
        return AttachmentPayload(bytes: bytes, mime: mime, name: name)
    }

    /// Trigger the download + decrypt flow for an incoming
    /// attachment chip's "Open" tap. Routes the bytes into
    /// `previewImageData` so the body-level `.sheet` modifier
    /// surfaces them inline.
    // MARK: - ADR-0092: the attachment menu and the content kinds

    /// Run the menu row picked, once the menu has gone (UX section 2.2).
    private func runPendingMenuItem() {
        guard let item = pendingMenuItem else { return }
        pendingMenuItem = nil
        switch item {
        case .photoOrVideo: photoPickerOpenRequested = true
        case .camera: contentScreen = .camera
        case .file: fileImporterPresented = true
        case .audio: audioImporterPresented = true
        case .poll: contentScreen = .poll
        case .checklist: contentScreen = .checklist(editing: nil)
        case .location: contentScreen = .location
        case .contact: contentScreen = .contact
        case .article: contentScreen = .article(editing: nil)
        }
    }

    @ViewBuilder
    private func contentScreenView(_ request: ContentScreenRequest) -> some View {
        switch request {
        case .poll:
            PollEditorScreen(anonymity: viewModel.pollAnonymityHere, onCreate: { draft in
                contentScreen = nil
                viewModel.sendContent(draft)
            }, onCancel: { contentScreen = nil })
        case .checklist(let editing):
            ChecklistEditorScreen(
                initial: editing.flatMap { ChecklistView.make(message: $0) }.map {
                    ChecklistBody(
                        title: $0.state.title, othersAdd: $0.state.othersAdd, othersMark: $0.state.othersMark,
                        items: $0.state.items.compactMap { item in
                            if case .author(let id) = item.item { return ChecklistItem(id: id, text: item.text) }
                            return nil
                        })
                },
                onDone: { body in
                    contentScreen = nil
                    if let editing {
                        viewModel.editChecklist(messageId: editing.messageId, body: body)
                    } else {
                        viewModel.sendContent(.checklist(body))
                    }
                },
                onCancel: { contentScreen = nil })
        case .location:
            LocationScreen(onSend: { location in
                contentScreen = nil
                viewModel.sendContent(.location(location))
            }, onCancel: { contentScreen = nil })
        case .contact:
            ContactCardPickerScreen(candidates: contactCandidates, onSend: { card in
                contentScreen = nil
                viewModel.sendContent(.contactCard(card))
            }, onCancel: { contentScreen = nil })
        case .article(let editing):
            ArticleEditorScreen(
                groupIdHex: viewModel.groupIdHex,
                editing: editing.flatMap { m in
                    m.content.flatMap(ContentModel.content).flatMap { content -> ArticleDraft? in
                        if case .article(let article) = content {
                            return ArticleDraft(article: article, attachments: m.attachments)
                        }
                        return nil
                    }
                },
                upload: { await viewModel.uploadArticleImage($0) },
                onPublish: { article, refs in
                    contentScreen = nil
                    if let editing {
                        viewModel.editArticle(messageId: editing.messageId, article: article, attachments: refs)
                    } else {
                        viewModel.sendContent(.article(article), attachments: refs)
                    }
                },
                onCancel: { contentScreen = nil })
        case .reader(let message):
            if let stored = message.content, case .article(let article)? = ContentModel.content(stored) {
                ArticleReaderScreen(
                    article: article, attachments: message.attachments,
                    author: message.authorKeyB64.flatMap { viewModel.personName(signatureKeyB64: $0) } ?? "",
                    date: message.createdAt,
                    onClose: { contentScreen = nil },
                    menu: { readerMenu(message: message, article: article) })
            }
        case .results(let message):
            if let view = PollView.make(
                message: message, ownAccountKey: viewModel.ownContentKey, registerChoice: nil,
                nowMs: ChatRepository.nowMs()) {
                PollResultsScreen(
                    view: view,
                    nameOf: { viewModel.personName(signatureKeyB64: $0.base64EncodedString()) ?? "" },
                    onClose: { contentScreen = nil })
            }
        case .camera:
            CameraCaptureScreen(onSend: { media in
                // `docs/ux/media-messages.md` section 11 — what was captured
                // joins the composer tray.
                contentScreen = nil
                viewModel.tray.add([ComposerTraySource.captured(media)])
            }, onClose: { contentScreen = nil })
        }
    }

    /// UX section 11.3 — the message menu from the reader's `…`: react,
    /// reply, forward, copy text, save, pin, as on the bubble. An action that
    /// opens something of its own closes the reader first.
    private func readerMenu(message: ChatMessage, article: Article) -> [LakkoMenuItem] {
        func leaving(_ run: @escaping () -> Void) -> () -> Void {
            {
                contentScreen = nil
                Task {
                    try? await Task.sleep(nanoseconds: 400_000_000)
                    run()
                }
            }
        }
        var items: [LakkoMenuItem] = []
        if viewModel.messageActionsAvailable, viewModel.sendActionsAvailable {
            items.append(.action(l10n.t("chat.message.react"), icon: .faceSmiling,
                                 perform: leaving { picker = PickerRequest(mode: .reaction, message: message) }))
            items.append(.action(MessageMenuAction.reply.title, icon: MessageMenuAction.reply.icon,
                                 perform: leaving { viewModel.beginReply(message) }))
        }
        items.append(.action(MessageMenuAction.forward.title, icon: MessageMenuAction.forward.icon,
                             perform: leaving { viewModel.beginForward(message) }))
        items.append(.action(MessageMenuAction.copy.title, icon: MessageMenuAction.copy.icon) {
            MessageClipboard.copy(ArticleReaderScreen.plainText(article))
        })
        switch viewModel.saveMenuState(for: message, saved: saved.entries) {
        case .save:
            items.append(.action(MessageMenuAction.save.title, icon: MessageMenuAction.save.icon) {
                viewModel.toggleSave(message)
            })
        case .unsave:
            items.append(.action(MessageMenuAction.unsave.title, icon: MessageMenuAction.unsave.icon) {
                viewModel.toggleSave(message)
            })
        case .unavailable:
            break
        }
        switch viewModel.pinMenuState(for: message) {
        case .pin:
            items.append(.action(MessageMenuAction.pin.title, icon: MessageMenuAction.pin.icon,
                                 perform: leaving { viewModel.beginPin(message) }))
        case .unpin:
            items.append(.action(MessageMenuAction.unpin.title, icon: MessageMenuAction.unpin.icon,
                                 perform: leaving { viewModel.beginPin(message) }))
        case .unavailable:
            break
        }
        return items
    }

    /// UX section 10.1 — the person's contacts, with the username their own
    /// profile carries (none = disabled).
    private var contactCandidates: [ContactCardCandidate] {
        // UX 16.11 — a contact whose account started over is not offered.
        StartedOverPicker.contacts(
            contacts.repositoryState.accepted, startedOverKeysB64: StartedOverPicker.startedOverKeysB64()
        ).map { c in
            ContactCardCandidate.make(
                accountKey: c.request.fromPubkey,
                name: viewModel.personName(signatureKeyB64: c.request.fromPubkey.base64EncodedString())
                    ?? c.displayLabel)
        }
        .sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
    }

    /// What a content bubble reaches back for.
    private var contentContext: ContentBubbleContext {
        ContentBubbleContext(
            groupIdHex: viewModel.groupIdHex,
            ownAccountKey: viewModel.ownContentKey,
            nameOf: { viewModel.personName(signatureKeyB64: $0.base64EncodedString()) },
            isOwnerOrAdmin: { viewModel.isOwnerOrAdmin($0) },
            vote: { viewModel.votePoll(messageId: $0, choices: $1) },
            tick: { viewModel.tickChecklist(messageId: $0, item: $1, done: $2) },
            addItem: { viewModel.addChecklistItem(messageId: $0, text: $1) },
            openArticle: { contentScreen = .reader($0) },
            openResults: { contentScreen = .results($0) },
            contactCardState: { card in
                let keyB64 = card.accountKey.base64EncodedString()
                if let shown = contactCardStates[keyB64] { return shown }
                if card.accountKey == viewModel.ownContentKey { return .thisIsYou }
                if contacts.contactMessageId(forPersonKey: card.accountKey) != nil { return .openChat }
                return .add
            },
            contactCardAction: { card, message in Task { await contactCardTapped(card, from: message) } })
    }

    /// UX section 10.2 — `Open chat`, or the lookup behind `Add contact`.
    private func contactCardTapped(_ card: SharedContactCard, from message: ChatMessage) async {
        let keyB64 = card.accountKey.base64EncodedString()
        if let messageId = contacts.contactMessageId(forPersonKey: card.accountKey),
           let contact = contacts.contact(messageId: messageId) {
            if let groupIdHex = await contacts.openOrStartChat(for: contact) {
                onOpenConversation(groupIdHex, nil)
            }
            return
        }
        contactCardStates[keyB64] = .working
        switch await contacts.addFromContactCard(username: card.username, accountKey: card.accountKey) {
        case .sent:
            contactCardStates[keyB64] = .notice(l10n.t("contact.request_sent"))
        case .otherKey:
            contactCardStates[keyB64] = .notice(l10n.t("contact.username_changed"))
        case .notFound:
            contactCardStates[keyB64] = .notice(l10n.t(
                "contact.not_findable", texts: ["name": card.name,
                         "sender": message.authorKeyB64.flatMap { viewModel.personName(signatureKeyB64: $0) } ?? ""]))
        case .failed:
            contactCardStates[keyB64] = nil
            viewModel.reportAttachmentProblem(.key("attach.error.not_sent"))
        }
    }

    /// ADR-0092 — the message-menu rows a content message adds (UX 7.3,
    /// 8.2, 9.3).
    private func contentMenuActions(_ message: ChatMessage) -> [MessageMenuAction] {
        guard message.messageId > 0, !message.deleted, let stored = message.content,
              let content = ContentModel.content(stored) else { return [] }
        let own = viewModel.ownContentKey
        let isAuthor = message.direction == .outgoing
        switch content {
        case .poll:
            guard let view = PollView.make(
                message: message, ownAccountKey: own,
                registerChoice: viewModel.registerChoice(messageId: message.messageId),
                nowMs: ChatRepository.nowMs()), !view.closed else { return [] }
            var actions: [MessageMenuAction] = []
            if view.ownChoices != nil { actions.append(.retractVote) }
            if isAuthor || (own.map(viewModel.isOwnerOrAdmin) ?? false) { actions.append(.closePoll) }
            return actions
        case .checklist:
            guard isAuthor, let view = ChecklistView.make(message: message), !view.closed else { return [] }
            return [.editChecklist, .closeChecklist]
        case .location:
            return [.copyCoordinates]
        default:
            return []
        }
    }

    private func performContentAction(_ action: MessageMenuAction, _ message: ChatMessage) {
        switch action {
        case .retractVote:
            viewModel.votePoll(messageId: message.messageId, choices: [])
        case .closePoll, .closeChecklist:
            closeConfirm = ContentCloseConfirm(message: message, isPoll: action == .closePoll)
        case .editChecklist:
            contentScreen = .checklist(editing: message)
        case .copyCoordinates:
            if let stored = message.content, case .location(let l)? = ContentModel.content(stored) {
                MessageClipboard.copy(LocationText.coordinates(latE7: l.latE7, lonE7: l.lonE7))
            }
        default:
            break
        }
    }

    fileprivate func openAttachmentPreview(_ ref: AttachmentRef) {
        // `docs/ux/connection-state.md` section 7.3 — not uploaded yet.
        guard !ref.blobId.isEmpty else { return }
        Task {
            do {
                let bytes = try await AttachmentBridge.downloadAndDecrypt(
                    ref: ref
                )
                previewImageData = bytes
            } catch {
                // Best-effort; the bubble has already shown the
                // chip, surface a console log + leave the UI
                // alone.
                print("preview download failed: \(error)")
            }
        }
    }
}

/// One picked-and-resolved attachment, ready to hand to the
/// view model.
private struct AttachmentPayload {
    let bytes: Data
    let mime: String?
    let name: String?
}

// MARK: - Message row

/// The timeline's scroll anchor for size changes (see its use in
/// `messagesColumn`). The role-specific anchor exists from iOS 18. iOS 17 has
/// only the anchor for every role, which also bottom-aligns a chat shorter
/// than the screen; that is taken there, since without an anchor the same chat
/// can stop answering.
private struct TimelineBottomAnchor: ViewModifier {
    func body(content: Content) -> some View {
        if #available(iOS 18.0, *) {
            content.defaultScrollAnchor(.bottom, for: .sizeChanges)
        } else {
            content.defaultScrollAnchor(.bottom)
        }
    }
}

/// A centred capsule opening a day: "Today", "Yesterday", "16 September".
struct DateSeparator: View {
    let label: String

#if DEBUG
    /// Set by ``ChatOpenFixture`` only: told where a separator is drawn on
    /// screen (its top, in screen points) at every layout, so a UI test can
    /// see a timeline that moves after first layout. `nil` everywhere else,
    /// where nothing is observed.
    @MainActor static var debugPositionProbe: ((CGFloat) -> Void)?
#endif

    var body: some View {
#if DEBUG
        if let probe = Self.debugPositionProbe {
            separator.onGeometryChange(for: CGFloat.self) { proxy in
                proxy.frame(in: .global).minY
            } action: { probe($0) }
        } else {
            separator
        }
#else
        separator
#endif
    }

    private var separator: some View {
        Text(label)
            .font(.caption)
            .fontWeight(.medium)
            .foregroundStyle(Color.lakkoTextMuted)
            .padding(.horizontal, 10)
            .padding(.vertical, 4)
            .background(Color.lakkoSurfaceSunken)
            .clipShape(Capsule())
            .frame(maxWidth: .infinity, alignment: .center)
            .padding(.vertical, 8)
            .accessibilityAddTraits(.isHeader)
            .accessibilityIdentifier("timeline-date-separator")
    }
}

/// One message in the timeline.
///
/// Internal rather than private so the DEBUG-only UI-test fixture
/// (`UiTestFixtures.swift`) can mount the shipping row instead of a copy of it.
/// Nothing else outside this file constructs one.
/// `docs/ux/message-actions.md` section 8 — a timeline row in selection mode:
/// the mark at the leading edge and the whole row as the tap target.
///
/// A wrapper around the production `MessageRow` rather than a branch inside it,
/// for the same reason the menu host wraps the conversation: the overlay that
/// takes the row's taps and long presses sits ABOVE the bubble's own controls,
/// so a play disc or a photo under the finger receives nothing while selecting
/// and the menu's long press never fires. Outside the mode it draws the row
/// unchanged, with no leading inset.
/// ADR-0087 section 12 — who is looking at a channel post.
enum ChannelPostRole: Equatable {
    case reader
    case publisher
}

/// What a timeline row draws for the selection mode.
enum SelectionRowState: Equatable {
    /// Not in selection mode: the row as it always was.
    case notSelecting
    /// In the mode, but this row cannot be acted on: no mark, no tap. The
    /// leading inset is kept so the bubbles stay in one column.
    case notSelectable
    case unselected
    case selected

    /// The mark's column: the glyph plus its breathing room.
    static let markColumnWidth: CGFloat = 40
}

struct SelectableMessageRow<Row: View>: View {

    typealias State = SelectionRowState

    let state: State
    /// Section 8 — the toggle is named by the message's text or kind.
    let accessibilityName: String
    let onToggle: () -> Void
    @ViewBuilder let row: () -> Row

    var body: some View {
        switch state {
        case .notSelecting:
            row()
        case .notSelectable:
            HStack(spacing: 0) {
                Color.clear.frame(width: SelectionRowState.markColumnWidth)
                row()
            }
            // Not acted on, not tapped: the row's own controls keep working,
            // but nothing here opens a menu (the row is told it is selecting).
        case .unselected, .selected:
            let selected = state == .selected
            HStack(alignment: .center, spacing: 0) {
                LkIconView(selected ? .checkmarkCircleFill : .circle, size: 26, relativeTo: nil)
                    .foregroundStyle(selected ? Color.lakkoAccent : Color.lakkoTextMuted)
                    .frame(width: SelectionRowState.markColumnWidth)
                    .accessibilityHidden(true)
                row()
            }
            .contentShape(Rectangle())
            // The overlay is what makes the WHOLE row the target and what
            // keeps the press from reaching the bubble's controls or the
            // menu: a hit-testable layer above the row, answering a tap and a
            // long press the same way (section 8, "a long press ... toggles
            // it like a tap").
            .overlay {
                Color.clear
                    .contentShape(Rectangle())
                    .onTapGesture { onToggle() }
                    .onLongPressGesture(minimumDuration: MessageLongPress.thresholdSeconds) {
                        onToggle()
                    }
            }
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(accessibilityName)
            .accessibilityValue(MessageSelection.accessibilityValue(selected: selected))
            .accessibilityAddTraits(.isButton)
            .accessibilityAction { onToggle() }
        }
    }
}

struct MessageRow: View {
    let message: ChatMessage
    /// ADR-0061 — observed so a language switch re-renders the row.
    @ObservedObject var l10n = Localization.shared
    /// ADR-0023 — the local member's IDENTITY (their signature key),
    /// used to highlight the reaction chips this user contributed. Never
    /// their MLS leaf: a leaf is reassigned to the next member added.
    let ownIdentity: MemberIdentity?
    /// ADR-0048 — the resolved name of an incoming message's author in a group,
    /// drawn above the first bubble of a run. `nil` for a 1x1, an outgoing
    /// row, or an author the receive path could not attribute.
    var authorName: String? = nil
    /// Whether the row reserves the avatar column (incoming rows in a group).
    var showsSenderColumn: Bool = false
    /// Whether this message opens a run (name + avatar are drawn on it).
    var startsRun: Bool = true
    /// The bubble-corner time, `nil` when the server time is unknown.
    var timeLabel: String? = nil
    /// The widest a bubble may grow (about 78 percent of the timeline).
    var maxBubbleWidth: CGFloat = .infinity
    /// The conversation the row is in (per-message state such as a channel
    /// invitation card is kept under it).
    var conversationIdHex: String? = nil
    /// `docs/ux/call-links.md` section 3.1 — per call link id, when the
    /// chat's earliest `call ended` message for it arrived (DS time).
    var callLinkEndedAtMs: [String: Int64] = [:]
    /// ADR-0048 — the resolved names of who reacted with an emoji.
    var reactorNames: (String) -> [String] = { _ in [] }
    /// ADR-0045 UX §6.2.5 — whether Edit / Delete / React are offered at all.
    /// `false` once this device's membership has ended: all three compose an
    /// application message, so all three are refused by the same core gate that
    /// refuses Send. Passed in rather than read here so the row stays a pure
    /// renderer of what `MembershipEnded.swift` decided.
    let actionsAvailable: Bool
    /// ADR-0098 — `false` in a one-to-one with a deleted account: Reply,
    /// React, Edit and Delete would each send to nobody. Copy, Save, Forward
    /// and Pin for me stay.
    var sendActionsAvailable: Bool = true
    /// Alignment item E (UX 16.11) — `false` in a one-to-one whose person
    /// started over: an unsent row stays `Not sent` with no Retry, since
    /// nothing sent there would arrive.
    var retryAvailable: Bool = true
    /// ADR-0098 — the message this one quotes was written by a deleted
    /// account: the quote names them `Deleted account`.
    var quotedAuthorDeleted: Bool = false
    /// ADR-0024 — read state for our OWN outgoing messages
    /// (sent / read). `nil` for incoming / system rows and
    /// pre-ack outgoing rows (no glyph rendered).
    let readState: OwnMessageReadState?
    /// Send this row again, by its client-side id. Only ever reached from a
    /// row whose send failed.
    var onRetrySend: (Int64) -> Void = { _ in }
    /// `docs/ux/connection-state.md` section 7.3 — the upload ring of this
    /// row while its upload runs (a media row not uploaded yet).
    var outboxProgress: Double? = nil
    /// 1.19c3 — bubble taps on attachment chips call into the
    /// screen's preview helper. `onPreview` opens the inline
    /// image sheet; Save is wired inline on the chip.
    let onPreview: (AttachmentRef) -> Void
    /// ADR-0023 — context-menu actions. Edit / Delete only on own
    /// outgoing messages (gated below); React on any message.
    let onEdit: () -> Void
    let onDelete: () -> Void
    /// ADR-0092 — set for a content message: what its bubble reaches back for.
    var contentContext: ContentBubbleContext? = nil
    /// ADR-0092 — the message-menu rows a content message adds.
    var contentActions: [MessageMenuAction] = []
    var onContentAction: (MessageMenuAction) -> Void = { _ in }
    let onReact: (String) -> Void
    /// ADR-0047 §4 — the reaction bar's trailing `+`: any single emoji.
    var onMoreReactions: () -> Void = {}
    /// Reactions-and-emoji spec section 5 — what the menu's row offers.
    var reactionRow: ReactionRowModel = .empty
    /// Section 7 — the chips under the bubble (the shared rule's answer).
    var chipRow: FfiChipRow = FfiChipRow(chips: [], overflowKinds: 0)
    /// Section 10 — the 3-reactions line shows under the chips.
    var showsCapLine: Bool = false
    /// Section 6 — a double tap on the bubble.
    var onQuickReact: () -> Void = {}
    /// Section 8 — open the reactions list on `emoji` (`nil` = All).
    var onShowReactors: (String?) -> Void = { _ in }
    /// `docs/ux/calls.md` section 6 — tapping a call row calls back, in the
    /// mode the row records.
    var onCallBack: (_ video: Bool) -> Void = { _ in }
    /// ADR-0052 — the menu's Reply: arm the composer with this message.
    var onReply: () -> Void = {}
    /// ADR-0052 / section 3.1 — the quote block was tapped; the argument is
    /// the quoted message's id. The screen decides whether it can jump.
    var onQuoteTap: (Int64) -> Void = { _ in }
    /// ADR-0052 decision 2 — the menu's Forward: open the picker for this
    /// message.
    var onForward: () -> Void = {}
    /// ADR-0052 decision 2 / section 5.1 — the "Forwarded from" line was
    /// tapped. The screen decides whether it leads anywhere.
    var onForwardTap: (ForwardRef) -> Void = { _ in }
    /// `docs/ux/call-links.md` section 3 — `Join` on a call invitation was
    /// pressed; the argument is the call's link.
    var onJoinCallInvite: (URL) -> Void = { _ in }
    /// `docs/ux/message-links.md` section 2 — a Lakko link in the text.
    var onOpenOwnLink: (URL) -> Void = { _ in }
    /// ADR-0052 decision 3 / section 4.1 — which word the card shows for this
    /// message (`Pin`, `Unpin`, or no row). Decided by the view model, which
    /// holds the two pin stores and this device's standing; the row is a pure
    /// renderer of it.
    var pinState: PinMenuState = .unavailable
    /// ADR-0052 decision 3 — the menu's `Pin` / `Unpin`: open the sheet, or
    /// act at once when there is only one way to unpin.
    var onPin: () -> Void = {}
    /// ADR-0065 — the menu's Save / Remove from saved, and the saved mark
    /// beside the time.
    var saveState: SaveMenuState = .unavailable
    var onToggleSave: () -> Void = {}
    /// `docs/ux/message-actions.md` section 8 — the screen is in selection
    /// mode: the reaction row and the action card do not open (the row's
    /// long press toggles the selection instead, handled by the wrapper).
    var selecting: Bool = false
    /// Section 8 — the menu's `Select`: enter the mode with this message.
    var onSelect: () -> Void = {}
    /// The reply's quoted message is this account's own (held here): the
    /// quote names it "You" on this device, whatever name the snapshot
    /// carries (`docs/ux/message-actions.md` section 3.1).
    var quotesOwnMessage: Bool = false
    /// ADR-0099 — the menu's Report; `nil` where it is not offered (an own
    /// message, a conversation this device cannot act in).
    var onReport: (() -> Void)? = nil
    /// ADR-0087 section 12 — this row is a channel post: it is drawn as an
    /// incoming bubble with no sender on every device, takes no reply and no
    /// selection, and offers Edit and Delete to the owner and publishers
    /// (`.publisher`) rather than to its author.
    var channelPost: ChannelPostRole? = nil

    /// The width of the column a media bubble sits in, when narrower.
    @Environment(\.mediaColumnWidth) private var mediaColumnWidth
    /// `docs/ux/message-actions.md` — where the menu goes when it opens, `nil`
    /// outside a ``MessageMenuHost``.
    @Environment(\.messageMenuPresenter) private var menuPresenter
    /// ADR-0099 step 3 — a suspended account's chips are not taps: a tap
    /// would send a reaction.
    @Environment(\.accountSuspended) private var accountSuspended
    /// ADR-0082 — the conversation this row belongs to, for translation and
    /// transcripts; `nil` outside a conversation screen.
    @Environment(\.translationConversation) private var translationConversation
    /// `docs/ux/text-size.md` — the chat text size factor.
    @Environment(\.chatTextScale) private var chatTextScale

    /// Where this row's bubble is on screen.
    ///
    /// A reference held in `@State` rather than a `CGRect` in `@State`, and the
    /// difference is not stylistic: the frame changes on every scroll tick, so a
    /// value in `@State` would invalidate this row's body on every one of them,
    /// for every visible row, to serve a gesture that happens once. `@State`
    /// keeps the same box across the row's re-creations; writing through it
    /// invalidates nothing.
    @State private var bubbleFrame = BubbleFrameBox()

    private static let avatarSize: CGFloat = 28

    /// ADR-0047 §3 — a message that is exactly one video note renders as the
    /// circle itself, with no bubble chrome.
    ///
    /// ADR-0052 — never for a reply: the quote block needs a bubble to sit in,
    /// so a video note sent as a reply draws inside one.
    ///
    /// Nor for a forward (ADR-0052 decision 2): the attribution line sits
    /// inside the bubble, above the content.
    private var isBareVideoNote: Bool {
        guard !message.deleted, message.reply == nil, message.forward == nil, message.text.isEmpty,
              message.attachments.count == 1,
              let ref = message.attachments.first else { return false }
        return InlineMedia.decision(for: ref).bubble == .videoNote
    }

    /// `docs/ux/media-messages.md` sections 10 and 11 — a message that is
    /// only photos and videos renders as the mosaic itself, the time in a
    /// pill on top of it.
    ///
    /// ADR-0052 — never for a reply, for the same reason as ``isBareVideoNote``.
    private var bareVisualMedia: [AttachmentRef]? {
        guard !message.deleted, message.unsupportedVersion == nil, message.content == nil,
              message.reply == nil, message.forward == nil, message.text.isEmpty,
              !message.attachments.isEmpty else { return nil }
        let media = mosaicItems(message.attachments)
        let allMedia = message.attachments.allSatisfy {
            let bubble = InlineMedia.decision(for: $0).bubble
            return bubble == .photo || bubble == .video
        }
        return allMedia && !media.isEmpty ? media : nil
    }

    /// Section 11 — the photos and videos a bubble draws as its mosaic.
    private var mosaicRefs: [AttachmentRef] {
        guard !message.deleted, message.unsupportedVersion == nil, message.content == nil else { return [] }
        return mosaicItems(message.attachments)
    }

    @ViewBuilder
    private func visualMedia(_ refs: [AttachmentRef]) -> some View {
        menuTarget(MediaMosaicView(refs: refs, rounded: true, overlay: AnyView(mediaMetaPill)))
    }

    /// The bare video note, which is the whole bubble for that kind of
    /// message: its time and ticks ride a pill inside the circle
    /// (`docs/ux/media-messages.md` section 3, 2026-11-22 — under the circle
    /// they read as loose text floating under a video, seen on an iPhone and
    /// a Pixel).
    ///
    /// One definition for both directions: it used to be written out twice, once
    /// in each arm of ``body``, and the menu now has to be attached to it — so a
    /// second copy would be a second place to forget.
    private func videoNoteColumn(alignment: HorizontalAlignment) -> some View {
        VStack(alignment: alignment, spacing: 2) {
            bareVideoNote
        }
    }

    /// Section 3 (2026-11-22) — the time, ticks, saved mark and edited marker
    /// handed to the video note for its pill; the circle draws the pill. Only
    /// a Retry in it takes a touch; the rest lets a tap reach the circle.
    private var noteMetaContent: AnyView {
        AnyView(metaContent.allowsHitTesting(message.ack == .failed || message.ack == .waiting))
    }

    /// Edit / Delete are offered only on our own outgoing
    /// messages that carry a server-assigned id and are not
    /// already deleted (the receive-side author gate is the real
    /// enforcement — this is just the affordance).
    /// `docs/ux/connection-state.md` section 7.3 — an own message that never
    /// went (waiting or `Not sent`) can be deleted; it is never edited.
    private var unsentDeletable: Bool {
        channelPost == nil && message.direction == .outgoing && message.messageId <= 0
            && message.localId != 0 && (message.ack == .failed || message.ack == .waiting)
    }

    private var canEditOrDelete: Bool {
        if unsentDeletable { return true }
        if let channelPost {
            return actionsAvailable && channelPost == .publisher && message.messageId > 0 && !message.deleted
        }
        return actionsAvailable
            && sendActionsAvailable
            && message.direction == .outgoing
            && message.messageId > 0
            && !message.deleted
    }

    /// React is offered on any non-system message with an id.
    private var canReact: Bool {
        readable && sendActionsAvailable
    }

    /// Not a system row, landed, not a tombstone, readable here: the facts
    /// React, Forward and Pin share (React additionally needs to be able to
    /// send).
    private var readable: Bool {
        actionsAvailable
            && message.direction != .system
            && message.messageId > 0
            && !message.deleted
            // ADR-0061 section 6 — a message from a newer wire version holds no
            // content in this build: no reply, forward or reaction, like a
            // tombstone (Android opens no menu on it either).
            && message.unsupportedVersion == nil
    }

    /// ADR-0052 / section 3.1 — Reply is offered on any message with an id,
    /// which is the same set React is: not a system row, landed, not a
    /// tombstone, and only while this device can still send.
    private var canReply: Bool { canReact && channelPost == nil }

    /// ADR-0052 decision 2 / section 5.1 — Forward is offered on any landed
    /// message that is not a tombstone, and only once its send is complete:
    /// a row still sending or one that failed has nothing on the server to
    /// forward yet.
    ///
    /// ADR-0061 section 6 — not on a message from a newer version: this build
    /// holds none of its content, so a forward would carry nothing.
    /// Landed, readable and not a tombstone: the gate Forward and Pin share
    /// (section 4.1).
    private var sendLanded: Bool {
        readable && message.ack == .sent && message.unsupportedVersion == nil
    }

    private var canForward: Bool {
        // Maintainer, 2026-11-13 — a message carrying a channel invitation
        // card is never forwarded (Pin still is offered on it).
        sendLanded && message.invitationLine(conversationIdHex: conversationIdHex) == nil
    }

    /// ADR-0092 (forwarding, amended 2026-11-18) — Forward itself is offered
    /// on that set minus what may not be forwarded: a poll or checklist, and
    /// a contact card whose person does not let others share it. The pin
    /// and Select gates keep ``canForward``.
    private var forwardOffered: Bool {
        canForward && ChatViewModel.isForwardable(message)
    }

    /// Section 8 — Select is offered on the rows the mode can select, which is
    /// the Forward gate (landed, not a tombstone, send complete).
    private var canSelect: Bool {
        channelPost == nil && MessageSelection.canSelect(
            actionsAvailable: actionsAvailable,
            isSystemRow: message.direction == .system,
            hasId: message.messageId > 0,
            deleted: message.deleted || message.unsupportedVersion != nil,
            sendComplete: message.ack == .sent)
    }

    private var isOutgoing: Bool { message.direction == .outgoing }

    var body: some View {
        switch message.direction {
        case .outgoing:
            HStack(alignment: .bottom, spacing: 0) {
                Spacer(minLength: 0)
                bubbleColumn(alignment: .trailing) {
                    if isBareVideoNote {
                        menuTarget(videoNoteColumn(alignment: .trailing))
                    } else if let refs = bareVisualMedia {
                        visualMedia(refs)
                    } else {
                        bubble
                    }
                }
                .frame(maxWidth: maxBubbleWidth, alignment: .trailing)
            }
        case .incoming:
            HStack(alignment: .top, spacing: 8) {
                if showsSenderColumn {
                    // The avatar once per run; the rows after it keep the column.
                    if startsRun {
                        InitialsAvatar(
                            name: authorName ?? "",
                            identity: message.authorKeyB64,
                            size: Self.avatarSize,
                            photo: message.authorKeyB64
                                .flatMap { Data(base64Encoded: $0) }.map(AvatarPhoto.person))
                    } else {
                        Color.clear.frame(width: Self.avatarSize, height: 1)
                    }
                }
                bubbleColumn(alignment: .leading) {
                    if startsRun, let authorName {
                        Text(authorName)
                            .chatFont(.caption1, weight: .medium)
                            .foregroundStyle(Color.lakkoAccent)
                            .lineLimit(1)
                            .padding(.leading, 4)
                    }
                    if isBareVideoNote {
                        menuTarget(videoNoteColumn(alignment: .leading))
                    } else if let refs = bareVisualMedia {
                        visualMedia(refs)
                    } else {
                        bubble
                    }
                }
                .frame(maxWidth: maxBubbleWidth, alignment: .leading)
                Spacer(minLength: 0)
            }
        case .system:
            if let call = ChatTimeline.callRow(message) {
                callRow(call)
            } else if CallLinkEnd.linkId(of: message) != nil {
                // `docs/ux/call-links.md` section 3.1 — a call ended whose
                // invitation this chat does not show: one small row, no
                // `Join`, no link (the screen draws only the earliest).
                Text(l10n.t("chat.call_invite.ended_at", texts: ["time": callEndedTimeText]))
                    .font(.caption)
                    .foregroundStyle(Color.lakkoTextMuted)
                    .multilineTextAlignment(.center)
                    .frame(maxWidth: .infinity, alignment: .center)
                    .padding(.vertical, 4)
            } else if ChatTimeline.reentryGapRow(message) != nil {
                // ADR-0091 phase 2, `docs/ux/conversation-rejoin.md` 2.4 —
                // styled as the date separators, local to this device.
                Text(ConversationReentryRules.gapSentence())
                    .font(.caption)
                    .foregroundStyle(Color.lakkoTextMuted)
                    .multilineTextAlignment(.center)
                    .frame(maxWidth: .infinity, alignment: .center)
                    .padding(.vertical, 4)
            } else if let membership = ChatTimeline.membershipRow(message) {
                // `docs/ux/second-device.md` section 4 — one sentence per
                // person, the name resolved now, never stored.
                Text(membership.sentences(name: {
                    guard let key = Data(base64Encoded: $0) else {
                        return ResolvedDisplayName.placeholderMember
                    }
                    return ProfileDirectory.shared.resolve(signatureKey: key).name
                }).joined(separator: "\n"))
                    .font(.caption)
                    .foregroundStyle(Color.lakkoTextMuted)
                    .multilineTextAlignment(.center)
                    .frame(maxWidth: .infinity, alignment: .center)
                    .padding(.vertical, 4)
            } else {
                // Small and centred (UX spec section 5.2).
                Text(message.text)
                    .font(.caption)
                    .foregroundStyle(Color.lakkoTextMuted)
                    .multilineTextAlignment(.center)
                    .frame(maxWidth: .infinity, alignment: .center)
                    .padding(.vertical, 4)
            }
        }
    }

    /// `docs/ux/call-links.md` section 3.1 — `{time}` of a standalone
    /// `call ended` row: its DS time, the time alone today.
    private var callEndedTimeText: String {
        guard let ms = ChatRepository.parseDsTimestampMs(message.createdAt) else { return timeLabel ?? "" }
        return CallLinkEnd.endedTimeLabel(
            ms: ms, nowMs: ChatRepository.nowMs(), calendar: .current, locale: l10n.locale)
    }

    /// `docs/ux/calls.md` section 6 — a finished call, centred like the other
    /// system rows but tappable: a tap calls back. The arrow says which way
    /// the call went, so the direction does not rest on the wording alone
    /// (section 8).
    @ViewBuilder
    private func callRow(_ call: CallTranscriptRow) -> some View {
        Button(action: { onCallBack(call.video) }) {
            HStack(spacing: 6) {
                LkIconView(glyph(for: call), size: 14, relativeTo: .caption2)
                Text(call.text)
                    .font(.caption)
                if let timeLabel {
                    Text(timeLabel)
                        .font(.caption2)
                        .foregroundStyle(Color.lakkoTextMuted)
                }
            }
            .foregroundStyle(tint(for: call))
            .padding(.horizontal, 12)
            .padding(.vertical, 6)
            .background(Color.lakkoSurfaceSunken)
            .clipShape(Capsule())
        }
        .buttonStyle(.plain)
        .frame(maxWidth: .infinity, alignment: .center)
        .padding(.vertical, 4)
        .accessibilityLabel(call.accessibilityLabel)
    }

    private func glyph(for call: CallTranscriptRow) -> LkIcon {
        switch call.outcome {
        case .answered:
            if call.video { return .video }
            return call.direction == .outgoing ? .phoneOutgoing : .phoneIncoming
        case .missed, .declined, .failed:
            return call.video ? .videoSlash : .phoneDown
        }
    }

    /// A missed call is the one outcome the reader may want to act on, so it
    /// carries the danger tint; everything else stays muted.
    private func tint(for call: CallTranscriptRow) -> Color {
        switch call.outcome {
        case .missed: return Color.lakkoDanger
        case .answered, .declined, .failed: return Color.lakkoTextMuted
        }
    }

    /// Wrap the bubble + the reaction-chip row in a vertical
    /// column aligned to the bubble's side, so chips sit just
    /// under their message.
    @ViewBuilder
    private func bubbleColumn<Content: View>(
        alignment: HorizontalAlignment,
        @ViewBuilder _ content: () -> Content
    ) -> some View {
        VStack(alignment: alignment, spacing: 4) {
            content()
            if !message.deleted, !chipRow.chips.isEmpty {
                reactionChips
            }
            if showsCapLine {
                Text(Localization.text("chat.reaction.cap_reached"))
                    .font(.caption)
                    .foregroundStyle(Color.lakkoTextMuted)
                    .accessibilityAddTraits(.updatesFrequently)
            }
        }
    }

    /// `docs/ux/message-actions.md` §3 — Copy, on "any message with text".
    ///
    /// A tombstone has no text left and a lone attachment never had any. Gated on
    /// `actionsAvailable` like the other two even though Copy composes nothing and
    /// sends nothing: ADR-0045 UX §6.2.5 withdraws the per-message menu WHOLESALE
    /// when this device's membership ends, and Copy lives in that menu. Offering a
    /// one-item menu on a dead group would quietly reinterpret "withdrawn", which
    /// is a decision for the spec and not for this row.
    private var canCopy: Bool {
        actionsAvailable
            && message.direction != .system
            && !message.deleted
            && copyText != nil
            // ADR-0073 R.5 — a row of an older group of the conversation is
            // read-only: its menu offers nothing but Unpin (below).
            && !isHistoryRow
    }

    /// ADR-0082 / UX 3.2 — Copy is "the text I see": a translation while it
    /// is shown, a transcript on a voice message with one.
    private var copyText: String? {
        // ADR-0087 section 14 — a bubble drawn as a channel invitation card
        // shows no text; its text is the `/g/` link with its secret.
        let cardDrawn = message.invitationLine(conversationIdHex: conversationIdHex) != nil
        // A bare `/g/` link (``BareGroupLink``): the card, or the words the
        // bubble shows in place of the link; never the secret.
        if !cardDrawn, let link = BareGroupLink.link(of: message.text) {
            switch BareGroupLinks.shared.openings[link] {
            case .channel?, .publisher?: return nil
            case let opening: if let words = BareGroupLink.bubbleWords(link: link, opening: opening) { return words }
            }
        }
        guard let conversation = translationConversation else {
            return InvitationCopy.copyText(message.text, cardDrawn: cardDrawn)
        }
        return InvitationCopy.copyText(
            MessageTranslationCenter.shared.copyText(conversation: conversation, message: message),
            cardDrawn: cardDrawn)
    }

    /// ADR-0082 / UX 3.1 — the `Translate` row, from the shared rule.
    private var translateState: MessageTranslationCenter.MenuState {
        guard let conversation = translationConversation, actionsAvailable,
              message.direction != .system, !message.deleted, message.messageId > 0,
              message.unsupportedVersion == nil, !isHistoryRow
        else { return .unavailable }
        return MessageTranslationCenter.shared.menuState(conversation: conversation, message: message)
    }

    /// ADR-0073 R.5 — whether this row belongs to an older segment of the
    /// conversation.
    private var isHistoryRow: Bool { LineageRules.isHistoryRowId(message.messageId) }

    /// `docs/ux/message-actions.md` §3 — the card's rows for THIS message.
    private var menuActions: [MessageMenuAction] {
        var actions = MessageMenuAction.offered(
            canReply: canReply, canForward: forwardOffered, canEditOrDelete: canEditOrDelete,
            hasText: canCopy,
            // Section 4.1 — on any message whose send is complete and that
            // is not deleted, which is the set Forward is offered on.
            // ADR-0073 R.5 — ...and on a pinned row of an older segment,
            // which offers Unpin alone (the view model decides).
            pin: (sendLanded || isHistoryRow) ? pinState : .unavailable,
            canSelect: canSelect,
            // UX section 2 — on any message that is not deleted.
            // An older segment's row may be saved too (round-6 rule).
            save: saveState,
            translate: translateState,
            canEdit: message.invitationLine(conversationIdHex: conversationIdHex) == nil && !unsentDeletable,
            canReport: canReport)
        // ADR-0092 / UX 7.3 — `Edit` is offered on an article only; a
        // checklist has `Edit checklist`, a poll none. The content rows sit
        // before Edit / Delete.
        if let stored = message.content {
            if case .article? = ContentModel.content(stored) {} else { actions.removeAll { $0 == .edit } }
        }
        let at = actions.firstIndex { $0 == .edit || $0 == .delete || $0 == .report } ?? actions.count
        actions.insert(contentsOf: contentActions, at: at)
        return actions
    }

    /// ADR-0099 / UX 2.1 — Report on someone else's landed message.
    private var canReport: Bool {
        onReport != nil && actionsAvailable && !isOutgoing && message.direction != .system
            && !message.deleted && message.messageId > 0 && !isHistoryRow
    }

    /// Make a bubble the thing the menu opens on.
    ///
    /// `client-redesign.md` — the gesture is a long press, it reaches the menu
    /// from anywhere on the bubble INCLUDING over the bubble's own controls, and
    /// once the menu has opened the control underneath receives nothing more
    /// from that press.
    ///
    /// `simultaneousGesture` is what buys the first half. A plain
    /// `.onLongPressGesture` here would lose SwiftUI's arbitration to whatever
    /// control the press started on — the play disc, the waveform, a photo — and
    /// the menu would then be reachable only through the padding no control
    /// covers, which is the exact defect `client-redesign.md` records Android
    /// having had. A simultaneous gesture is recognised alongside the control's
    /// own instead of competing with it.
    ///
    /// The second half is not here: it is `MessageMenuHost`'s `.disabled` plus
    /// each control's own rule about a press that outlives
    /// ``MessageLongPress/thresholdSeconds`` (``VoiceSeekGate``).
    ///
    /// `content` is captured for the menu WITHOUT these two modifiers, so the
    /// copy the menu draws neither reports its own frame over this row's nor
    /// carries a second long press.
    private func menuTarget<Content: View>(_ content: Content) -> some View {
        content
            .onGeometryChange(for: CGRect.self) { proxy in
                proxy.frame(in: .global)
            } action: { frame in
                bubbleFrame.frame = frame
            }
            .simultaneousGesture(
                LongPressGesture(minimumDuration: MessageLongPress.thresholdSeconds)
                    .onEnded { _ in openMenu(AnyView(content)) }
            )
            // Reactions-and-emoji spec section 6 — a double tap sends the
            // quick reaction. Lower priority than any control inside the
            // bubble, so a double tap that starts on a control is the
            // control's. With VoiceOver on, double tap is the system's
            // activate gesture; the same reaction is a named action.
            .onTapGesture(count: 2) {
                guard canReact, !selecting else { return }
                UIImpactFeedbackGenerator(style: .light).impactOccurred()
                onQuickReact()
            }
            .accessibilityAction(named: Localization.text(
                "chat.message.react_with", texts: ["emoji": QuickReactionSetting.shared.current])) {
                if canReact { onQuickReact() }
            }
    }

    private func openMenu(_ bubble: AnyView) {
        guard let menuPresenter else { return }
        // Section 8 — "the reaction row and the action card do not open while
        // selecting". The wrapper already takes the press; this is the row's
        // own half of the rule.
        guard !selecting else { return }
        let frame = bubbleFrame.frame
        // Nothing has reported a frame yet, so there is nowhere to draw the
        // menu. Opening it anyway would put the bubble copy at the window's
        // corner.
        guard frame != .zero else { return }
        let actions = menuActions
        // A menu with no reaction row and no actions is an empty card over a
        // dimmed screen. The case is real: a tombstone offers neither.
        guard (canReact && !reactionRow.emoji.isEmpty) || !actions.isEmpty else { return }
        menuPresenter.open(
            MessageMenuRequest(
                id: message.id,
                bubbleFrame: frame,
                isOutgoing: isOutgoing,
                actions: actions,
                canReact: canReact && !reactionRow.emoji.isEmpty,
                reactionRow: reactionRow,
                bubble: bubble,
                onReact: onReact,
                onMoreReactions: onMoreReactions,
                perform: { action in
                    switch action {
                    case .reply:
                        onReply()
                    case .forward:
                        onForward()
                    case .pin, .unpin:
                        onPin()
                    case .save, .unsave:
                        onToggleSave()
                    case .copy:
                        // Decided here because this is what knows which text the
                        // person can see (a translation while it is shown).
                        MessageClipboard.copy(copyText ?? message.text)
                    case .translate:
                        if let conversation = translationConversation {
                            MessageTranslationCenter.shared.translate(
                                conversation: conversation, message: message,
                                askLanguage: translateState == .translateAskLanguage)
                        }
                    case .showOriginal:
                        if let conversation = translationConversation {
                            MessageTranslationCenter.shared.showOriginal(conversation: conversation, message: message)
                        }
                    case .select:
                        onSelect()
                    case .edit:
                        onEdit()
                    case .delete:
                        onDelete()
                    case .ban:
                        // Channel comments only.
                        break
                    case .report:
                        onReport?()
                    case .retractVote, .closePoll, .editChecklist, .closeChecklist, .copyCoordinates:
                        onContentAction(action)
                    }
                }
            )
        )
    }

    /// The bubble: radius 18, incoming on the sunken surface, outgoing on the
    /// accent; the time (and the delivery glyph on own messages) sits in the
    /// lower trailing corner, beside the last line of text.
    @ViewBuilder
    private var bubble: some View {
        if largeEmojiCount > 0 {
            menuTarget(largeEmojiContent)
        } else {
            menuTarget(bubbleContent)
        }
    }

    /// Reactions-and-emoji spec section 13 — a message of one to three emoji
    /// and nothing else (no attachment, no quote, no forward line) is drawn
    /// large, without a bubble; the count is the shared rule's.
    private var largeEmojiCount: Int {
        guard !message.deleted, message.unsupportedVersion == nil, message.attachments.isEmpty,
              message.reply == nil, message.forward == nil, !message.text.isEmpty else { return 0 }
        return Int(emojiOnlyCount(text: message.text))
    }

    private var largeEmojiContent: some View {
        let size: CGFloat = largeEmojiCount == 1 ? 56 : (largeEmojiCount == 2 ? 44 : 36)
        return VStack(alignment: isOutgoing ? .trailing : .leading, spacing: 2) {
            Text(message.text.trimmingCharacters(in: .whitespaces))
                .font(.system(size: size))
            metaContent
                .foregroundStyle(Color.lakkoTextMuted)
                .padding(.horizontal, 6)
                .padding(.vertical, 2)
                .background(Capsule().fill(Color.lakkoSurfaceSunken))
        }
    }

    @ViewBuilder
    private var bubbleContent: some View {
        let mosaic = mosaicRefs
        if mosaic.isEmpty {
            plainBubbleContent
        } else {
            mosaicBubbleContent(mosaic)
        }
    }

    /// `docs/ux/media-messages.md` section 11 — one bubble, top to bottom:
    /// a forward or reply line, the mosaic (flush with the bubble's edges, so
    /// its outer corners are the bubble's), the file chips, the text. With
    /// text the time sits at the end of the text; without, in the pill on the
    /// mosaic.
    private func mosaicBubbleContent(_ mosaic: [AttachmentRef]) -> some View {
        let hasText = !message.text.isEmpty
        let others = message.attachments.contains {
            let bubble = InlineMedia.decision(for: $0).bubble
            return bubble != .photo && bubble != .video
        }
        return VStack(alignment: .leading, spacing: 0) {
            if message.forward != nil || message.reply != nil {
                VStack(alignment: .leading, spacing: 6) {
                    if let forward = message.forward {
                        ForwardedLine(forward: forward, outgoing: isOutgoing) {
                            onForwardTap(forward)
                        }
                    }
                    if let reply = message.reply {
                        ReplyQuoteBlock(
                            reply: quotesOwnMessage
                                ? ReplySnapshot.shownAsOwn(reply)
                                : quotedAuthorDeleted
                                    ? ReplyRef(target: reply.target, author: ResolvedDisplayName.deletedName,
                                               excerpt: reply.excerpt)
                                    : reply,
                            outgoing: isOutgoing
                        ) {
                            onQuoteTap(reply.target)
                        }
                    }
                }
                .padding(.horizontal, 12)
                .padding(.top, 8)
                .padding(.bottom, 6)
            }
            MediaMosaicView(refs: mosaic, overlay: hasText ? nil : AnyView(mediaMetaPill))
            if others {
                attachmentChips
                    .padding(.horizontal, 12)
                    .padding(.top, 8)
                    .padding(.bottom, hasText ? 0 : 8)
            }
            if hasText {
                HStack(alignment: .bottom, spacing: 8) {
                    TranslatableMessageText(
                        message: message,
                        outgoing: isOutgoing,
                        linkColor: isOutgoing ? Color.lakkoAccentForeground : Color.lakkoAccent,
                        onOwnLink: onOpenOwnLink
                    )
                    .frame(maxWidth: .infinity, alignment: .leading)
                    metaRow
                }
                .padding(.horizontal, 12)
                .padding(.top, 6)
                .padding(.bottom, 8)
            }
        }
        .frame(width: CGFloat(mosaicLayout(mosaic, column: mediaColumnWidth).width), alignment: .leading)
        .background(isOutgoing ? Color.lakkoAccent : Color.lakkoSurfaceSunken)
        .foregroundStyle(isOutgoing ? Color.lakkoAccentForeground : Color.lakkoText)
        .clipShape(RoundedRectangle(cornerRadius: LakkoRadius.bubble, style: .continuous))
    }

    @ViewBuilder
    private var plainBubbleContent: some View {
        // Beside short content the time sits on the last line; under a GIF,
        // photo or video it goes below, or the picture squeezed it into two
        // lines ("22:" / "04", seen on an iPhone 2026-11-10).
        let layout = hasVisualAttachment
            ? AnyLayout(VStackLayout(alignment: .trailing, spacing: 4))
            : AnyLayout(HStackLayout(alignment: .bottom, spacing: 8))
        layout {
            VStack(alignment: .leading, spacing: 6) {
                if message.deleted {
                    // Muted tombstone — no original text / attachments.
                    Label(l10n.t("chat.message.deleted"), icon: .trash)
                        .chatFont(.body, italic: true)
                        .opacity(0.7)
                } else if message.unsupportedVersion != nil {
                    // ADR-0061 section 6 — a message from a newer version of
                    // Lakko. The core hands no text; the sentence is ours.
                    Label(l10n.t("chat.message.unsupported"), icon: .arrowDownSquare)
                        .chatFont(.body, italic: true)
                        .opacity(0.7)
                } else {
                    // ADR-0052 decision 2 / section 5.1 — one line above the
                    // content: "Forwarded from <name>", drawn from what the
                    // envelope carried and dressed as nothing more than a
                    // label.
                    if let forward = message.forward {
                        ForwardedLine(forward: forward, outgoing: isOutgoing) {
                            onForwardTap(forward)
                        }
                    }
                    // ADR-0052 / section 3.1 — the quote block above the text,
                    // drawn from the snapshot the envelope carried and never
                    // from the quoted message itself.
                    if let reply = message.reply {
                        ReplyQuoteBlock(
                            reply: quotesOwnMessage
                                ? ReplySnapshot.shownAsOwn(reply)
                                : quotedAuthorDeleted
                                    ? ReplyRef(target: reply.target, author: ResolvedDisplayName.deletedName,
                                               excerpt: reply.excerpt)
                                    : reply,
                            outgoing: isOutgoing
                        ) {
                            onQuoteTap(reply.target)
                        }
                    }
                    if message.content != nil, let contentContext {
                        // ADR-0092 — a poll, checklist, location, contact card
                        // or article: its own card.
                        ContentBubble(message: message, context: contentContext)
                    } else if let channel = message.channelInvite(conversationIdHex: conversationIdHex) {
                        // ADR-0087 section 14 — a channel invitation: the card,
                        // with `Subscribe` (or `Open`), not its link.
                        ChannelInvitationCard(facts: channel, outgoing: isOutgoing)
                    } else if let publisher = message.coPublisherInvite(conversationIdHex: conversationIdHex) {
                        // Section 15.2 — an invitation to publish.
                        CoPublisherInvitationCard(facts: publisher, outgoing: isOutgoing)
                    } else if let link = BareGroupLink.link(of: message.text) {
                        // A bare `/g/` link with no card (an older message):
                        // the card once the ledger says it is a channel's,
                        // never the link's secret otherwise (``BareGroupLink``).
                        BareGroupLinkBubble(
                            link: link, outgoing: isOutgoing,
                            linkColor: isOutgoing ? Color.lakkoAccentForeground : Color.lakkoAccent,
                            onOwnLink: onOpenOwnLink)
                    } else if let invite = CallInviteLink.callInviteOf(
                        message.text, ownOrigin: CallInviteUrl.defaultOrigin) {
                        // `docs/ux/call-links.md` section 3 — a message whose
                        // whole text is one call link of this deployment is an
                        // invitation with a `Join` button, never a line of
                        // characters to copy.
                        // Section 3.1 — after the call ended, or once the
                        // link is too old, the card says so and has no `Join`.
                        CallInvitationCard(
                            outgoing: isOutgoing,
                            sentAtMs: ChatRepository.parseDsTimestampMs(message.createdAt),
                            endedAtMs: callLinkEndedAtMs[invite.slug]
                        ) {
                            onJoinCallInvite(invite.url)
                        }
                    } else if !message.text.isEmpty {
                        // No `.textSelection(.enabled)`. It installs UIKit's own
                        // long press for a selection loupe over the same pixels
                        // and the same duration as the gesture that opens the
                        // message menu, and `.contextMenu` used to be the thing
                        // that won that arbitration. With a custom presentation
                        // the two would both answer one press — a selection
                        // loupe under a menu. `docs/ux/message-actions.md` §3
                        // replaces what selection was being used for with Copy,
                        // which takes the whole message in one tap.
                        // ADR-0082 — the text or its translation, with the
                        // quiet line under it (UX 3.2). `docs/ux/message-links.md`
                        // — the accent is the background of an outgoing bubble,
                        // so a link there takes the bubble's own text colour.
                        TranslatableMessageText(
                            message: message,
                            outgoing: isOutgoing,
                            linkColor: isOutgoing ? Color.lakkoAccentForeground : Color.lakkoAccent,
                            onOwnLink: onOpenOwnLink
                        )
                    }
                    if !message.attachments.isEmpty, message.content == nil {
                        attachmentChips
                    }
                }
            }
            metaRow
        }
        .padding(.vertical, 8)
        .padding(.horizontal, 12)
        // ADR-0092 — a content card reads on the surface on both sides.
        .background(isOutgoing && message.content == nil ? Color.lakkoAccent : Color.lakkoSurfaceSunken)
        .foregroundStyle(isOutgoing && message.content == nil ? Color.lakkoAccentForeground : Color.lakkoText)
        .clipShape(RoundedRectangle(cornerRadius: LakkoRadius.bubble, style: .continuous))
    }

    /// The bubble holds a GIF drawn inline (photos and videos take the
    /// mosaic's layout).
    private var hasVisualAttachment: Bool {
        !message.deleted && message.attachments.contains { ref in
            InlineMedia.decision(for: ref).bubble == .gif
        }
    }

    /// "(edited)", the time, and — on own messages — the delivery glyph.
    @ViewBuilder
    private var metaRow: some View {
        metaContent
            .foregroundStyle(isOutgoing ? Color.lakkoAccentForeground : Color.lakkoTextMuted)
            .opacity(isOutgoing ? 0.85 : 1)
            .padding(.bottom, 1)
    }

    /// UX spec section 10 — the time, ticks and edited marker on a photo or
    /// video, in a small translucent pill.
    private var mediaMetaPill: some View {
        metaContent
            .foregroundStyle(Color.white)
            .padding(.horizontal, 6)
            .padding(.vertical, 2)
            .background(Capsule().fill(Color.black.opacity(0.5)))
            .padding(6)
    }

    @ViewBuilder
    private var metaContent: some View {
        HStack(spacing: 3) {
            // ADR-0065 / UX section 2 — the saved mark, seen by this person only.
            if saveState == .unsave {
                LkIconView(.bookmarkFill, size: 14, relativeTo: .caption2,
                           label: l10n.t("chat.message.saved_mark"))
            }
            if message.edited, !message.deleted {
                Text(l10n.t("chat.message.edited"))
                    .chatFont(.caption2)
            }
            if outboxMediaKey != nil {
                // Section 7.3 — the bubble itself shows the state.
                EmptyView()
            } else if message.ack == .waiting, let timeLabel {
                // `docs/ux/connection-state.md` section 7.1 — a clock and
                // "Waiting for network" where the time goes; a tap sends the
                // conversation's waiting messages now (section 7.2).
                Button { onRetrySend(message.localId) } label: {
                    HStack(spacing: 3) {
                        LkIconView(.clock, size: 12, relativeTo: .caption2, label: nil)
                        Text(timeLabel)
                            .chatFont(.caption2)
                    }
                    .lakkoTouchTarget()
                }
                .buttonStyle(.plain)
            } else if let timeLabel {
                Text(timeLabel)
                    .chatFont(.caption2, monospacedDigit: true)
            }
            // The action sits next to the message it belongs to, which is the
            // only place that can say WHICH message failed.
            if message.ack == .failed, outboxMediaKey == nil, retryAvailable {
                Button { onRetrySend(message.localId) } label: {
                    Text(l10n.t("common.retry")).lakkoTouchTarget()
                }
                .chatFont(.caption2)
                .buttonStyle(.plain)
                .underline()
            }
            if isOutgoing, !message.deleted {
                deliveryGlyph
            }
        }
    }

    @ViewBuilder
    private var attachmentChips: some View {
        VStack(alignment: .leading, spacing: 4) {
            ForEach(
                Array(message.attachments.enumerated()),
                id: \.offset
            ) { _, ref in
                // ADR-0047 — the bubble shape comes from `kind`, but only when
                // the core's MIME allowlist agrees on the media class; every
                // other ref (no kind, unknown kind, mismatched or refused MIME)
                // stays a file chip.
                let decision = InlineMedia.decision(for: ref)
                if decision.bubble == .photo || decision.bubble == .video {
                    // Section 11 — drawn in the mosaic above.
                    EmptyView()
                } else if ref.kind == "audio", decision.inline == .audio {
                    // ADR-0092 section 2 / UX section 6 — an audio file.
                    AudioBubble(ref: ref)
                } else if decision.bubble == .file {
                    AttachmentChip(
                        ref: ref,
                        direction: message.direction,
                        onPreview: { onPreview(ref) }
                    )
                } else if let outbox = outboxMediaKey {
                    // Section 7.3 — not uploaded yet: it plays from its
                    // prepared file and shows how far its send got.
                    MediaAttachmentView(
                        ref: ref,
                        bubble: decision.bubble,
                        mediaKey: outbox,
                        incoming: false,
                        upload: outboxUploadState,
                        localReady: message.outboxMedia.first?.fileId.isEmpty == false,
                        onRetry: { onRetrySend(message.localId) }
                    )
                } else {
                    MediaAttachmentView(
                        ref: ref,
                        bubble: decision.bubble,
                        mediaKey: ChatMediaController.key(for: ref),
                        incoming: message.direction == .incoming,
                        transcript: transcriptTarget
                    )
                }
            }
        }
    }

    /// ADR-0082 section 4 — a stored message can be transcribed; a row still
    /// sending has no id to keep a transcript under.
    private var transcriptTarget: TranscriptTarget? {
        message.messageId > 0 && !isHistoryRow
            ? TranscriptTarget(messageId: message.messageId, lastOpId: message.lastOpId ?? 0) : nil
    }

    /// Section 7.3 — the local key of a voice message, video note or GIF
    /// whose upload has not finished (its bubble plays the prepared file and
    /// shows the send's state itself), or `nil`. A message from the composer
    /// tray shows its state on the meta line instead.
    private var outboxMediaKey: String? {
        guard message.outboxMedia.count == 1, message.attachments.count == 1,
              let kind = message.outboxMedia.first?.kind, ["voice", "video_note", "gif"].contains(kind),
              let conversationIdHex else { return nil }
        return ChatRepository.outboxKey(groupIdHex: conversationIdHex, localId: message.localId)
    }

    /// Section 7.3 — what such a row's bubble shows: its upload ring while
    /// it is being sent, else waiting or `Not sent · Retry`.
    private var outboxUploadState: MediaUploadState {
        switch message.ack {
        case .failed: return .failed
        case .waiting: return .waiting
        default: return .uploading(outboxProgress ?? 0)
        }
    }

    @ViewBuilder
    private var bareVideoNote: some View {
        if let ref = message.attachments.first, let outbox = outboxMediaKey {
            MediaAttachmentView(
                ref: ref,
                bubble: .videoNote,
                mediaKey: outbox,
                incoming: false,
                upload: outboxUploadState,
                onRetry: { onRetrySend(message.localId) }
            )
        } else if let ref = message.attachments.first {
            MediaAttachmentView(
                ref: ref,
                bubble: .videoNote,
                mediaKey: ChatMediaController.key(for: ref),
                incoming: message.direction == .incoming,
                transcript: transcriptTarget,
                noteMeta: noteMetaContent
            )
        }
    }

    /// ADR-0023 — reaction chips under the bubble. Each chip is
    /// `emoji ×count`; tapping a chip the local user contributed
    /// toggles it back off (re-sends the same emoji op).
    ///
    /// ADR-0045 UX §6.2.5 — a chip carries BOTH a fact and an affordance, and
    /// the two separate here: the count is transcript, which §6.2.6 keeps
    /// whole, while tapping it is the React op, which dies with Send. So once
    /// the membership has ended the chip renders as static content rather than
    /// as a `Button`. Not `.disabled`, for the same reason the composer is
    /// replaced rather than disabled.
    @ViewBuilder
    private var reactionChips: some View {
        ReactionChipFlow(spacing: ReactionChipMetrics.chipSpacing * chatTextScale) {
            ForEach(chipRow.chips, id: \.emoji) { chip in
                if actionsAvailable && !accountSuspended {
                    // A tap reacts; a long press lists who reacted (Lakko's
                    // own sheet, never the system context menu). Not a
                    // `Button`: its tap would also fire when a long press
                    // ends.
                    chipLabel(chip)
                        .contentShape(Rectangle())
                        .onTapGesture { onReact(chip.emoji) }
                        .onLongPressGesture(minimumDuration: MessageLongPress.thresholdSeconds) {
                            onShowReactors(chip.emoji)
                        }
                        .accessibilityAddTraits(.isButton)
                        .accessibilityLabel(chipAccessibilityLabel(chip))
                        .accessibilityAction { onReact(chip.emoji) }
                        .accessibilityAction(named: Localization.text("chat.reaction.show_who_a11y")) {
                            onShowReactors(chip.emoji)
                        }
                        .accessibilityHint(reactedByLine(chip.emoji))
                } else {
                    chipLabel(chip)
                        .onLongPressGesture(minimumDuration: MessageLongPress.thresholdSeconds) {
                            onShowReactors(chip.emoji)
                        }
                        .accessibilityLabel(chipAccessibilityLabel(chip))
                        .accessibilityHint(reactedByLine(chip.emoji))
                }
            }
            if chipRow.overflowKinds > 0 {
                ReactionChipLabel(
                    emoji: nil,
                    content: .count("+\(Int(chipRow.overflowKinds).formatted(.number.locale(l10n.locale)))"))
                    .contentShape(Rectangle())
                    .onTapGesture { onShowReactors(nil) }
                    .accessibilityAddTraits(.isButton)
                    .accessibilityLabel(Localization.text("chat.reaction.show_who_a11y"))
            }
        }
    }

    /// Section 19 — "{emoji}, your reaction" / "{emoji}, {count} reactions".
    private func chipAccessibilityLabel(_ chip: FfiReactionChip) -> String {
        if chip.mine {
            return l10n.t("chat.reaction.chip_yours_a11y", texts: ["emoji": chip.emoji])
        }
        return l10n.t(
            "chat.reaction.chip_a11y", texts: ["emoji": chip.emoji], counts: ["count": UInt64(chip.count)])
    }

    /// ADR-0048 — "Reacted by Alice, Bob" for a chip, by resolved name.
    private func reactedByLine(_ emoji: String) -> String {
        let names = reactorNames(emoji)
        return names.isEmpty
            ? ""
            : l10n.t("chat.reaction.reacted_by", texts: ["names": Localization.joinList(names)])
    }

    /// The chip's content, shared by the interactive and the frozen arm so the
    /// two cannot come to look different (section 7: the face is the shared
    /// rule's — the emoji alone, a number, or up to three faces).
    private func chipLabel(_ chip: FfiReactionChip) -> some View {
        let content: ReactionChipContent
        switch chip.face {
        case .emojiOnly:
            content = .emojiOnly
        case .count(let count):
            content = .count(Int(count).formatted(.number.locale(l10n.locale)))
        case .avatars(let reactors):
            content = .avatars(reactors.prefix(ReactionChipMetrics.maxAvatars).map { key in
                let mine = key.base64EncodedString() == ownIdentity
                return (
                    name: reactorName(key), identity: key.base64EncodedString(),
                    photo: mine ? AvatarPhoto.own : AvatarPhoto.person(key))
            })
        }
        return ReactionChipLabel(emoji: chip.emoji, content: content, mine: chip.mine)
            .animation(.easeOut(duration: 0.15), value: chip.count)
    }

    /// A reactor's name for an avatar's initials. This person's own key
    /// resolves to no received profile (a device never receives its own), so
    /// it reads the own profile instead of the placeholder.
    private func reactorName(_ key: Data) -> String {
        let directory = ProfileDirectory.shared
        if key.base64EncodedString() == ownIdentity {
            let own = directory.ownProfile?.displayName?.trimmingCharacters(in: .whitespacesAndNewlines)
            if let own, !own.isEmpty { return own }
            if let username = directory.ownUsername, !username.isEmpty { return username }
        }
        return directory.resolve(signatureKey: key).name
    }

    /// ADR-0024 — the delivery glyph in an own bubble's corner (UX spec
    /// section 5.2): one check sent, two checks read. No word; the colour is
    /// the bubble's foreground token. `nil` read state renders nothing
    /// (pre-ack rows).
    @ViewBuilder
    private var deliveryGlyph: some View {
        switch readState {
        case .none:
            EmptyView()
        case .sent:
            LkIconView(.checkmark, size: 14, relativeTo: .caption2, label: l10n.t("chat.message.sent"))
        case .read:
            LkIconView(.checkmarkDouble, size: 14, relativeTo: .caption2, label: l10n.t("chat.message.read"))
        }
    }
}

/// ADR-0047 — an outgoing media message still in the send queue: the bubble
/// renders from the local take (voice / video note play before upload), with a
/// determinate upload ring, or `Not sent · Retry` after a failure.
private struct PendingMediaRow: View {
    let pending: ChatMediaController.PendingSend
    let onRetry: () -> Void

    var body: some View {
        let bubble = InlineMedia.decision(for: pending.ref).bubble
        let upload: MediaUploadState = pending.failed
            ? .failed : pending.waiting ? .waiting : .uploading(pending.progress)
        HStack {
            Spacer(minLength: 48)
            if bubble == .videoNote {
                MediaAttachmentView(
                    ref: pending.ref,
                    bubble: bubble,
                    mediaKey: pending.localKey,
                    incoming: false,
                    upload: upload,
                    localReady: pending.localReady,
                    onRetry: onRetry
                )
            } else {
                MediaAttachmentView(
                    ref: pending.ref,
                    bubble: bubble,
                    mediaKey: pending.localKey,
                    incoming: false,
                    upload: upload,
                    localReady: pending.localReady,
                    onRetry: onRetry
                )
                .padding(.vertical, 8)
                .padding(.horizontal, 12)
                .background(Color.lakkoAccent.opacity(pending.failed ? 0.55 : 1))
                .foregroundStyle(Color.lakkoAccentForeground)
                .clipShape(RoundedRectangle(cornerRadius: LakkoRadius.bubble, style: .continuous))
            }
        }
    }
}

/// ADR-0023 — the edit sheet. A small form pre-filled with the
/// message's current text; Save publishes the edit op + applies
/// it locally, Cancel discards.
/// The edit sheet: the message's text in a field that takes the keyboard as
/// soon as the sheet appears, with the caret at the end (base walk 2026-11-04:
/// typing must go into the field without tapping it first).
struct EditMessageSheet: View {
    @Binding var text: String
    let onCancel: () -> Void
    let onSave: () -> Void
    @ObservedObject private var l10n = Localization.shared
    @FocusState private var focused: Bool

    private var canSave: Bool { !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    var body: some View {
        NavigationStack {
            Form {
                Section(l10n.t("chat.composer.placeholder")) {
                    TextField(
                        l10n.t("chat.composer.placeholder"),
                        text: $text,
                        axis: .vertical
                    )
                    .lineLimit(1...6)
                    .focused($focused)
                    // Base scenario 10 — Return saves, Shift+Return breaks the line.
                    .submitOnHardwareReturn { if canSave { onSave() } }
                    .accessibilityIdentifier("edit-message-field")
                }
            }
            .navigationTitle(l10n.t("chat.edit.title"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button(l10n.t("common.cancel"), action: onCancel)
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button(l10n.t("common.save"), action: onSave)
                        .disabled(!canSave)
                }
            }
        }
        // Focused on appear. A field focused programmatically puts its caret at
        // the end of the text it holds.
        .onAppear { focused = true }
    }
}

/// Single attachment chip rendered inside a bubble. Hosts "Save"
/// (resolves the bytes to a temp file and hands it to the system's
/// save picker) and the "Open" tap that funnels to the
/// screen-level inline preview sheet (only on image MIMEs).
private struct AttachmentChip: View {
    let ref: AttachmentRef
    let direction: Direction
    let onPreview: () -> Void

    @State private var resolvedBytes: Data?
    @State private var resolving: Bool = false
    /// ADR-0065 — why the last open failed (gone / limited / failed).
    @State private var failure: MediaLoadFailure?
    /// The decrypted copy the system's save picker is up for.
    @State private var exporting: ExportedFile?
    @ObservedObject private var l10n = Localization.shared

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            chipRow
            switch failure {
            case .gone?: MediaGoneNotice()
            case .limited?: MediaLimitNotice(onRetry: save)
            case .failed?:
                Text(l10n.t("chat.attachment.error.download"))
                    .font(.caption2)
                    .foregroundStyle(Color.lakkoDanger)
            case nil: EmptyView()
            }
        }
        .fileExport($exporting)
        .padding(.horizontal, 8)
        .padding(.vertical, 6)
        .background(chipBackground)
        .clipShape(RoundedRectangle(cornerRadius: 10))
    }

    private var chipRow: some View {
        HStack(spacing: 6) {
            LkIconView(chipIcon, size: 14, relativeTo: .caption)
            VStack(alignment: .leading, spacing: 0) {
                Text(ref.name ?? l10n.t("chat.attachment.unnamed"))
                    .font(.caption)
                    .lineLimit(1)
                Text(AttachmentBridge.formatSize(ref.size))
                    .font(.caption2)
                    .opacity(0.75)
            }
            Spacer(minLength: 4)
            // "Open" surfaces only for image MIMEs; the
            // body-level `.sheet` does the actual rendering.
            if AttachmentBridge.isInlinePreviewable(ref) {
                Button(l10n.t("chat.attachment.open")) { onPreview() }
                    .font(.caption)
                    .buttonStyle(.borderless)
            }
            // "Save" — download + decrypt, write a temp copy, and
            // hand that to the system's save picker: the one place a
            // file can leave the app, and the narrowest one (it asks
            // where to put the file and offers nothing else). Not the
            // share sheet.
            if failure != .gone { saveControl }
        }
    }

    @ViewBuilder
    private var saveControl: some View {
        if resolving {
            ProgressView().controlSize(.small)
        } else {
            Button(l10n.t("common.save"), action: save)
                .font(.caption)
                .buttonStyle(.borderless)
        }
    }

    private func save() {
        Task {
            resolving = true
            failure = nil
            do {
                let bytes: Data
                if let resolvedBytes {
                    bytes = resolvedBytes
                } else {
                    bytes = try await AttachmentBridge.downloadAndDecrypt(ref: ref)
                    resolvedBytes = bytes
                }
                if let url = writeTempCopy(bytes: bytes, ref: ref) {
                    exporting = ExportedFile(url: url)
                }
            } catch {
                NSLog("attachment save failed: %@", String(describing: error))
                failure = MediaLoadFailure.of(error)
            }
            resolving = false
        }
    }

    private var chipIcon: LkIcon {
        if AttachmentBridge.isInlinePreviewable(ref) {
            return .photo
        }
        return .doc
    }

    private var chipBackground: Color {
        switch direction {
        case .outgoing:
            return Color.white.opacity(0.18)
        case .incoming, .system:
            return Color(.tertiarySystemBackground)
        }
    }

    /// Write `bytes` to a temp file with the ref's name (or a
    /// blob-id-derived fallback) so the save picker offers a
    /// meaningful filename.
    private func writeTempCopy(bytes: Data, ref: AttachmentRef) -> URL? {
        // `ref.name` is sender-controlled: sanitize it, and write into a fresh
        // per-share directory so no existing file can be overwritten.
        let baseName = AttachmentBridge.safeFileName(
            ref.name,
            fallback: "attachment-\(AttachmentBridge.hex(ref.blobId).prefix(8))"
        )
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("shared-attachments", isDirectory: true)
            .appendingPathComponent(UUID().uuidString, isDirectory: true)
        let url = dir.appendingPathComponent(baseName, isDirectory: false)
        do {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            try bytes.write(to: url, options: .atomic)
            return url
        } catch {
            return nil
        }
    }
}

/// A4 — the group-membership sheet: add a member by `@username` (G-4-verified)
/// and view / remove the live MLS roster. Names resolve through the accepted
/// contacts list (ADR-0021), falling back to a short key fingerprint.
/// ADR-0051 §3 — the `Group name` row of the members panel.
///
/// The draft is local to the row and re-seeded from the shared name whenever
/// it changes underneath (an envelope from another admin arriving while the
/// panel is open), unless the user is mid-edit — then their text stays and
/// Save decides, with the newer stamp winning on every device. An empty Save
/// clears the name (the title falls back to the members). The title only
/// changes after the send succeeded; a failed send shows the error line and
/// leaves the draft in place.
private struct GroupNameSection: View {
    @ObservedObject var viewModel: ChatViewModel
    @ObservedObject private var l10n = Localization.shared

    /// Whether the row is editable rather than read-only — `InfoSection.renameGroup`,
    /// passed in rather than re-read here.
    ///
    /// The row used to ask `viewModel.canRenameGroup` itself, which made this
    /// view the second place deciding who may rename a group. It is handed the
    /// shared rule's answer now, for the same reason every other block in the
    /// panel is: one copy of a rule cannot diverge from itself.
    let canRename: Bool

    @State private var draft: String = ""
    @State private var seededFrom: String? = nil
    @State private var busy = false
    @State private var error: UiText?
    @FocusState private var focused: Bool

    /// UX spec §2 — one line, at most 64 characters.
    private static let maxLength = 64

    private var dirty: Bool {
        draft.trimmingCharacters(in: .whitespacesAndNewlines) != (viewModel.groupName ?? "")
    }

    var body: some View {
        Section(l10n.t("chat.group_name.label")) {
            if canRename {
                HStack {
                    TextField(l10n.t("chat.group_name.label"), text: $draft)
                        .focused($focused)
                        .disabled(busy)
                        .onChange(of: draft) { _, value in
                            if value.count > Self.maxLength {
                                draft = String(value.prefix(Self.maxLength))
                            }
                            if value.contains(where: \.isNewline) {
                                draft = value.filter { !$0.isNewline }
                            }
                        }
                    Button(l10n.t(busy ? "common.saving" : "common.save")) {
                        Task { await save() }
                    }
                    .disabled(busy || !dirty)
                }
                if let error {
                    Text(error.text)
                        .font(.footnote)
                        .foregroundStyle(.red)
                }
            } else {
                Text(viewModel.groupName ?? l10n.t("chat.group_name.empty"))
                    .foregroundStyle(viewModel.groupName == nil ? Color.lakkoTextMuted : Color.lakkoText)
                    .accessibilityLabel(l10n.t("chat.group_name.label"))
                    .accessibilityValue(viewModel.groupName ?? l10n.t("chat.group_name.empty"))
            }
        }
        .onAppear { reseedIfIdle() }
        .onChange(of: viewModel.groupName) { _, _ in reseedIfIdle() }
    }

    /// Seed the draft from the shared name unless the user is editing a
    /// different value than the one this row last seeded from.
    private func reseedIfIdle() {
        let shared = viewModel.groupName ?? ""
        if !focused || draft == (seededFrom ?? "") {
            draft = shared
        }
        seededFrom = shared
    }

    private func save() async {
        if busy { return }
        busy = true
        error = nil
        defer { busy = false }
        // A stale control: the role can change while the panel is open. The
        // core's peers would refuse the envelope anyway; say why here.
        guard viewModel.canRenameGroup else {
            error = .key("chat.group_name.only_admins")
            return
        }
        if let message = await viewModel.saveGroupName(draft) {
            error = message
        } else {
            focused = false
            reseedIfIdle()
        }
    }
}

/// The group's info (`docs/ux/conversation-info.md` section 2.2): the shared
/// name, the roster with roles and add / remove, the invite link, transfer
/// ownership and `Leave group`.
///
/// A screen pushed over the conversation on the tab's stack (section 3,
/// amended 2026-10-29), with the system back returning to the conversation as
/// it was left. It used to be a sheet with a Done button. Reached only for a
/// group: a chat between two people opens the person.
struct GroupInfoScreen: View {
    @ObservedObject var viewModel: ChatViewModel
    /// The contacts, read to know which members open a contact screen.
    @ObservedObject var contacts: ContactsViewModel
    /// Section 2.4 — push the Add members screen over this one.
    var onAddMembers: () -> Void = {}
    /// Section 2.2 — push a member's contact screen over this one.
    var onOpenContact: (Int64) -> Void = { _ in }
    /// ADR-0061 — observed so a language switch re-renders the panel.
    @ObservedObject var l10n = Localization.shared
    /// ADR-0099 step 4 — the member list's suspension markers.
    @ObservedObject private var suspensions = SuspensionMarks.shared
    /// ADR-0099 step 3 — a suspended account adds and invites nobody.
    @Environment(\.accountSuspended) private var accountSuspended

    /// ADR-0045 (UX §6) — the `Leave group` confirmation. Local to the sheet:
    /// it is a presentation concern with no bearing on the request, and nothing
    /// outside this view may open it.
    @State private var leaveConfirmPresented = false

    /// ADR-0045 (UX §6) — the `Remove this member?` confirmation, holding the
    /// leaf awaiting it. A nullable leaf rather than a `Bool` beside a
    /// separately-stored target, because the confirmation names WHICH member:
    /// two pieces of state that must agree is how a confirmation ends up
    /// removing somebody the user did not look at.

    /// ADR-0045 UX §6.2.4 — the `Delete this chat` confirmation. Separate state
    /// from the leave confirmation rather than a shared flag, because the two
    /// controls are never offered at the same time and sharing one would make
    /// that an assumption rather than a fact.
    @State private var deleteConfirmPresented = false

    /// Push a screen over the info (a route on the tab's path): the
    /// `Reactions` screen (reactions-and-emoji spec section 9), `Group type`
    /// (UX 4.1), the invite links (UX section 14.2), the ownership transfer.
    var onOpenSubscreen: (GroupInfoSubscreen) -> Void = { _ in }
    /// Close a screen pushed over the info.
    var onCloseSubscreen: (GroupInfoSubscreen) -> Void = { _ in }
    /// UX section 8 — the `Reject all requests?` confirmation.
    @State private var rejectAllConfirm = false
    /// ADR-0087 section 11 — the `Delete this group?` confirmation.
    @State private var deleteGroupConfirm = false
    /// ADR-0099 / UX 2.1 — the report sheet for the group.
    @State private var reportRequest: ReportRequest?

    /// What the screen does after the chat is gone: the row it was reached from
    /// no longer exists, so staying on it would leave the user looking at a
    /// thread the registry has forgotten. Supplied by the navigation (the info
    /// and the conversation under it both go).
    var onDeleted: () -> Void = {}

    /// Which blocks this panel holds — `docs/ux/conversation-info.md` section
    /// 2.2, answered by the shared rule in `crates/lakko-ui-rules` rather than
    /// by this view.
    ///
    /// Every field is a capability this client already computed; none is
    /// re-derived here, and the rule never re-derives one either. The panel
    /// used to branch on those capabilities directly at each block, which is
    /// how the same paragraph of the same spec came to be answered three
    /// different ways on three clients.
    ///
    /// `canRename` and `canMintInvite` are fed the reads this client already
    /// made for exactly those two questions — `canRenameGroup` is a live
    /// `ownRole` read and `canManageMembers` a published one, and handing each
    /// block its own existing read is what keeps this a routing change rather
    /// than a behaviour change.
    ///
    /// `canLeave` is the same pair of conditions ``ChatViewModel/exitBlockState``
    /// hides the whole exit block on: ADR-0045's member exit is a `Leave`
    /// PROPOSAL, so a group carrying no ADR-0022 role table has nothing for the
    /// control to do, and a torn own-leaf read is not a licence to offer an
    /// exit either.
    private var groupSections: [InfoSection] {
        // ADR-0087 / UX section 18 — the one rule over one capability record,
        // `conversationInfoSections`, while this device is in the group. A
        // membership that ended here (a retired leaf, ADR-0050) is outside
        // what that record expresses and keeps the older rule.
        if !viewModel.membershipHasEnded {
            return conversationInfoSections(caps: ConversationInfoCapabilities(
                kind: .group,
                role: {
                    switch viewModel.ownRole {
                    case .owner?: return .owner
                    case .admin?: return .admin
                    default: return .member
                    }
                }(),
                alone: viewModel.isAloneInGroup,
                canTransfer: viewModel.isOwner && !viewModel.isAloneInGroup,
                canLeave: viewModel.usesProposalPath && viewModel.ownLeafIndex != nil,
                hasHandle: viewModel.groupHandle != nil))
        }
        return groupInfoSections(
            caps: GroupInfoCapabilities(
                canManageMembers: viewModel.canManageMembers,
                canRename: viewModel.canRenameGroup,
                canMintInvite: viewModel.canManageMembers,
                isOwner: viewModel.isOwner,
                canLeave: viewModel.usesProposalPath && viewModel.ownLeafIndex != nil,
                membershipEnded: viewModel.membershipHasEnded,
                hasHandle: viewModel.groupHandle != nil))
    }

    var body: some View {
        // Once per render, never per row: this crosses the FFI, and the
        // roster below is a `ForEach` that asks about `.roles` on every member.
        let sections = SuspendedInfo.withoutSending(groupSections, suspended: accountSuspended)
        return ScrollViewReader { joinRequestsProxy in List {
                // ADR-0087 section 18 / UX 4.5.2 — the header photo.
                // One row, no separator: as two rows the List drew its row
                // separator between the photo and the line, a thin grey rule
                // that read as an empty field.
                Section {
                    VStack(spacing: 8) {
                        GroupPhotoHeader(viewModel: viewModel)
                        // ADR-0087 section 4 — what this is, in one line.
                        Text(viewModel.groupHeaderLine)
                            .font(.footnote)
                            .foregroundStyle(Color.lakkoTextMuted)
                            .frame(maxWidth: .infinity, alignment: .center)
                    }
                    .listRowBackground(Color.clear)
                    .listRowSeparator(.hidden)
                }
                // Section 4.4 — the owner of a group with no @name.
                if sections.contains(.groupType), viewModel.groupHandle == nil {
                    Section {
                        Text(l10n.t("group_info.handle.lapsed")).font(.footnote)
                        Button(l10n.t("group_info.handle.choose")) { onOpenSubscreen(.groupType) }
                            .foregroundStyle(Color.lakkoAccent)
                    }
                }
                // Section 4.1 — the owner's `Who can join` row, opening Group type.
                if sections.contains(.groupType) {
                    Section {
                        Button { onOpenSubscreen(.groupType) } label: {
                            HStack {
                                Text(l10n.t("group_type.who_can_join")).foregroundStyle(Color.lakkoText)
                                Spacer()
                                Text(l10n.t(viewModel.groupHandle?.isPublic == true
                                            ? "group_type.public" : "group_type.private"))
                                    .foregroundStyle(Color.lakkoTextMuted)
                                LkIconView(.chevronForward, size: 14, relativeTo: .footnote)
                                    .foregroundStyle(Color.lakkoTextMuted)
                            }
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                    }
                }
                // Section 4 — the @name row with Copy (no system share sheet).
                if sections.contains(.handle) || !viewModel.membershipHasEnded, let handle = viewModel.groupHandle {
                    Section {
                        HStack {
                            Text("@" + handle.handle)
                                .environment(\.layoutDirection, .leftToRight)
                                .foregroundStyle(Color.lakkoText)
                            Spacer()
                            Button {
                                MessageClipboard.copy("@" + handle.handle)
                            } label: {
                                LkIconView(.copy, size: 20)
                            }
                            .buttonStyle(.plain)
                            .foregroundStyle(Color.lakkoAccent)
                            .accessibilityLabel(l10n.t("group_info.handle.copy_a11y"))
                        }
                    } header: {
                        Text(l10n.t("group_type.handle"))
                    }
                }
                // ADR-0045 UX §6.1.9 — tell the new owner, best-effort and
                // fail-open. Nothing on the wire announces a transfer, so this
                // is an inference from an observed role-table change and can
                // never fire on a device that first sees the table already
                // naming it owner. It must therefore never be the only way a
                // user learns their role — the panel's affordances stay the
                // primary signal, exactly as they are for admin today.
                //
                // §8 argues AGAINST telling someone they hold the committer
                // duty, because it cannot be discharged. That argument does not
                // carry here, and the difference is the whole reason: ownership
                // CAN be discharged, by the flow directly below.
                if let banner = viewModel.newOwnerBanner {
                    Section {
                        Text(banner.headline).font(.footnote)
                        // The second line names the exit deliberately: it is the
                        // one sentence that stops the new owner from arriving
                        // where the old one was.
                        Text(banner.body)
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                        Button(banner.dismiss) { viewModel.dismissNewOwnerNotice() }
                    }
                    // UX §13 asks for a POLITE, non-interrupting announcement.
                    // SwiftUI has no `aria-live="polite"` equivalent: the only
                    // announcement API is `AccessibilityNotification.Announcement`,
                    // which speaks over whatever the user is reading — exactly
                    // what §13 forbids. So the honest treatment is the one the
                    // pending notice above already gets: a grouped container the
                    // reader reaches in order, whose children stay individually
                    // focusable so `Dismiss` is still a real button. Nothing
                    // here claims a mechanism the platform does not have.
                    .accessibilityElement(children: .contain)
                }
                // ADR-0051 §3 — the shared group name: `.groupName` decides the
                // row, `.renameGroup` decides whether it is editable with Save
                // or read-only.
                //
                // The gate used to be `presentsAsGroup || groupName != nil`,
                // which is unconditionally true HERE: this panel is reached
                // only through the header's `.group` destination, and that is
                // `infoTarget(.group)`. So `.groupName` is the
                // same answer, asked of the rule that owns it — and it also
                // stays true once the membership has ended, which is right:
                // the name is still what the group was called.
                if sections.contains(.groupName) {
                    GroupNameSection(
                        viewModel: viewModel,
                        canRename: sections.contains(.renameGroup))
                }
                // Reactions-and-emoji spec section 9 — owner and admins only,
                // with the current value on the right.
                if sections.contains(.reactions) {
                    Section {
                        Button { onOpenSubscreen(.reactions) } label: {
                            HStack {
                                Label(l10n.t("group_reactions.title"), icon: .faceSmiling)
                                    .foregroundStyle(Color.lakkoText)
                                Spacer()
                                Text(viewModel.allowedReactionsSummary)
                                    .foregroundStyle(Color.lakkoTextMuted)
                                LkIconView(.chevronForward, size: 14, relativeTo: .footnote)
                                    .foregroundStyle(Color.lakkoTextMuted)
                            }
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                    }

                }
                // `docs/ux/who-can-find-me.md` section 5 — present only while
                // the setting includes groups at all.
                // Not over a group that went from under the screen (UX 9.1):
                // a setting for a group that is no longer held does nothing.
                if !viewModel.endedUnderScreen {
                    MembersCanFindMeSection(groupIdHex: viewModel.groupIdHex)
                    // ADR-0082 / UX 3.7 — a setting of this device only.
                    Section { AutoTranslateToggle(conversation: viewModel.groupIdHex) }
                }
                // ADR-0045 (UX §14) — the membership error/notice slot is
                // UNGATED, and that is a fix rather than a layout choice. It
                // used to live inside the `canManageMembers` `Add member`
                // section, so a plain member's membership error was invisible.
                // That was tolerable only while a plain member had no membership
                // action at all; `Leave group` is one, so the old placement
                // would have swallowed exactly the errors belonging to the users
                // who can now act.
                if viewModel.membershipError != nil || viewModel.membershipNotice != nil {
                    Section {
                        if let err = viewModel.membershipError {
                            Text(err.text)
                                .font(.footnote)
                                .foregroundStyle(.red)
                        }
                        if let notice = viewModel.membershipNotice {
                            Text(notice.text)
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        }
                    }
                }
                // ADR-0028 (G-3), UX section 14.2 — owner/admin `Invite link`:
                // the invite-link screen (a new link with a label, expiry and
                // use limit; the account's live links from any device; Copy
                // link and Revoke). A non-member opens a link to ask to join,
                // approved via the pending list.
                if sections.contains(.inviteLink) {
                    Section {
                        Button { onOpenSubscreen(.inviteLinks) } label: {
                            HStack {
                                Label(l10n.t("chat.invite_link.label"), icon: .link)
                                    .foregroundStyle(Color.lakkoText)
                                Spacer()
                                LkIconView(.chevronForward, size: 14, relativeTo: .footnote)
                                    .foregroundStyle(Color.lakkoTextMuted)
                            }
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .disabled(viewModel.membershipBusy)
                    }
                }
                // ADR-0027 (G-3) — pending external-join requests. Owner/admin
                // only (same gate as add/remove); hidden when there are none.
                // Approve publishes the role-gated `Add` proposal (the sweep then
                // sends the Welcome to the joiner's mailbox); Reject drops the
                // retained proposal. Requests arrive as knocks (ADR-0053).
                if viewModel.canManageMembers,
                    !viewModel.pendingJoins.isEmpty || viewModel.unkeptJoinRequest
                {
                    Section {
                        // UX section 8 — at 64 the list stops growing.
                        if viewModel.pendingJoins.count >= 64 {
                            Text(l10n.t("chat.members.join.more_waiting"))
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                        // ADR-0027 / UX §7.1 — a request the quarantine turned
                        // away. It is in no row below, because the core never
                        // kept it, and it gets no Approve for the same reason:
                        // there is nothing to approve. Informational only,
                        // which is the most `externalJoinAffordance` allows.
                        if viewModel.unkeptJoinRequest {
                            Text(joinRequestNotKeptMessage)
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                        ForEach(viewModel.pendingJoins, id: \.self) { ref in
                            HStack {
                                InitialsAvatar(
                                    name: viewModel.pendingJoinLabel(ref), identity: base64Encode(ref),
                                    size: 32, placeholderIcon: .personFill,
                                    photo: .person(viewModel.pendingJoinPhotoKey(ref)))
                                VStack(alignment: .leading, spacing: 2) {
                                    // ADR-0048 — the one resolver: a contact's
                                    // rename or profile name when known, else the
                                    // fingerprint without `@`.
                                    // ADR-0053 — resolved through the joiner's
                                    // account key, so a contact is named.
                                    Text(viewModel.pendingJoinLabel(ref))
                                        .font(.footnote)
                                    // ADR-0028 OQ2 — which member's link this
                                    // request arrived on + whether they are still
                                    // in the roster (advisory).
                                    if let line = viewModel.pendingJoinLine(ref) {
                                        Text(line)
                                            .font(.caption2)
                                            .foregroundColor(.secondary)
                                    } else if let attr = viewModel.joinAttributions[ref] {
                                        Text(
                                            l10n.t(
                                                attr.issuerInRoster
                                                    ? "chat.members.join.via_member"
                                                    : "chat.members.join.via_former",
                                                texts: ["name": attr.issuerFingerprint])
                                        )
                                        .font(.caption2)
                                        .foregroundColor(attr.issuerInRoster ? .secondary : .red)
                                    }
                                }
                                Spacer()
                                Button(l10n.t("chat.members.join.approve")) {
                                    viewModel.onApproveJoin(proposalRef: ref)
                                }
                                .buttonStyle(.borderless)
                                .disabled(viewModel.membershipBusy)
                                Button(role: .destructive) {
                                    viewModel.onRejectJoin(proposalRef: ref)
                                } label: {
                                    Text(l10n.t("chat.members.join.reject"))
                                }
                                .buttonStyle(.borderless)
                                .disabled(viewModel.membershipBusy)
                            }
                        }
                    } header: {
                        HStack {
                            Text(viewModel.pendingJoins.count >= 64
                                ? l10n.t("chat.members.join.heading_full")
                                : l10n.t("chat.members.join.heading",
                                    texts: ["count": viewModel.pendingJoins.count.formatted(.number.locale(Localization.currentLocale))]))
                            Spacer()
                            // UX section 8 — `Reject all` when two or more wait.
                            if viewModel.pendingJoins.count >= 2 {
                                Button(l10n.t("chat.members.join.reject_all")) { rejectAllConfirm = true }
                                    .font(.footnote)
                                    .foregroundStyle(Color.lakkoDanger)
                                    .disabled(viewModel.membershipBusy)
                            }
                        }
                    }
                    .lakkoDialog(
                        isPresented: $rejectAllConfirm,
                        title: l10n.t("chat.members.join.reject_all_title"),
                        message: l10n.t("chat.members.join.reject_all_body")
                    ) {
                        [.danger(l10n.t("chat.members.join.reject_all")) { viewModel.onRejectAllJoins() }, .cancel()]
                    }
                    .id(Self.joinRequestsAnchor)
                }
                // ADR-0045 S4a (UX §5.1) — the pending notice. One line, and it
                // states INACTION rather than a deadline: decision 2 gives a
                // waiting request no expiry, so there is no moment at which the
                // client learns something new to say. Rendered only past the
                // quiet window, because the common case — the owner sweeping its
                // own request — lands before anyone could look, and a notice
                // that appears and vanishes teaches the user that membership is
                // slow when it is not.
                if let notice = viewModel.pendingNoticeText {
                    Section {
                        Text(notice.count).font(.footnote)
                        Text(notice.liveness)
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                    }
                }
                // ADR-0045 S4a — a requested member is NOT a member and must not
                // appear in the roster below. Their own section says exactly
                // what is true: they are waiting to be added.
                if !viewModel.waitingToBeAddedRequests.isEmpty {
                    Section(
                        l10n.t(
                            "chat.members.pending.adds_heading",
                            texts: ["count": viewModel.waitingToBeAddedRequests.count.formatted(.number.locale(Localization.currentLocale))])
                    ) {
                        ForEach(viewModel.waitingToBeAddedRequests) { request in
                            HStack {
                                InitialsAvatar(
                                    name: Self.initialsName(keyB64: request.addSignatureKeyB64),
                                    identity: request.addSignatureKeyB64 ?? "",
                                    size: 32, placeholderIcon: .personFill,
                                    photo: request.addSignatureKeyB64
                                        .flatMap(base64Decode).map(AvatarPhoto.person))
                                Text(Self.pendingAddLabel(request))
                                    .font(.system(.footnote, design: .monospaced))
                                    .foregroundStyle(.secondary)
                            }
                        }
                    }
                }
                // ADR-0045 S7 residual 1 — `Not applied ({n})`.
                //
                // A sweep does not necessarily carry everything it finds, and an
                // excluded request used to vanish without a trace: OpenMLS
                // empties the proposal store on every merged commit whether or
                // not the commit carried the proposal. For an approved join it
                // is worse, because a successful approve CONSUMED the retained
                // request — the admin cannot even re-approve.
                //
                // This section says the one thing that is knowable, and no more:
                // the request did not apply. The core reports no reason for an
                // exclusion (`CreateCommitError` names no proposal), so neither
                // does the copy. Sits directly under `Waiting to be added`,
                // because it is where those rows go when they stop waiting.
                //
                // ADR-0050 2.5a — a dropped own request is re-requested
                // silently first; a row appears here only when that stops
                // (the authority it needs is gone, or an approved join whose
                // material only the joiner holds), and it may now be a
                // removal, a role change or a leave as well as an add.
                if !viewModel.unappliedAddRows.isEmpty {
                    Section(unappliedHeading(viewModel.unappliedAddRows.count)) {
                        Text(unappliedExplanation)
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                        ForEach(viewModel.unappliedAddRows, id: \.rowKey) { item in
                            HStack {
                                InitialsAvatar(
                                    name: Self.initialsName(keyB64: item.addSignatureKeyB64), identity: item.addSignatureKeyB64,
                                    size: 32, placeholderIcon: .personFill,
                                    photo: base64Decode(item.addSignatureKeyB64).map(AvatarPhoto.person))
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(Self.unappliedLabel(item))
                                        .font(.system(.footnote, design: .monospaced))
                                    Text(unappliedLine(item))
                                        .font(.caption2)
                                        .foregroundStyle(.secondary)
                                }
                                Spacer()
                                Button(l10n.t("common.dismiss")) {
                                    viewModel.onDismissUnapplied(rowKey: item.rowKey)
                                }
                                .buttonStyle(.borderless)
                            }
                        }
                    }
                }
                // ADR-0045 UX §6.2.7 — the roster stays, READ-ONLY, and carries
                // one line saying so.
                //
                // It stays because it is the last thing you knew about who you
                // were in a group with, it is genuinely informative next to a
                // frozen transcript, and it is still readable: `members()` is a
                // plain read of the public group with no state gate.
                //
                // The line is a statement about the LIST, not about any row in
                // it, and that is load-bearing rather than stylistic. A
                // `Remove` rewrites no `GroupContext`, so the role table is
                // untouched and a removed admin's frozen roster still names
                // them an admin — nothing here may present that as a live role.
                // "Stopped updating" is the literal truth (the local view is
                // frozen at the removing epoch and never moves again) rather
                // than a euphemism for it, and it is deliberately neutral
                // between having left and having been removed.
                if viewModel.membershipHasEnded {
                    Section {
                        Text(frozenRosterHeader)
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                    }
                }
                // `docs/ux/conversation-info.md` §2.2 — the roster. On a group
                // the rule always returns it, ended membership included (the
                // read-only line above says so); asking anyway is what keeps
                // this panel's blocks one list rather than one list and an
                // exception.
                if sections.contains(.memberList) {
                    Section(memberCountLabel) {
                        // Section 2.4 — Add members is the FIRST row of the
                        // list, for whoever may add (ADR-0022: the owner and
                        // admins; anyone in a group with no role table). It is
                        // the only way in: the typed `@username` form is gone.
                        if sections.contains(.addMember) {
                            Button(action: onAddMembers) {
                                Label {
                                    Text(l10n.t("chat.members.add.action"))
                                        .foregroundStyle(Color.lakkoAccent)
                                } icon: {
                                    LkIconView(.personPlus, size: 20)
                                        .foregroundStyle(Color.lakkoAccent)
                                }
                            }
                            .accessibilityIdentifier("group-info-add-members")
                        }
                        ForEach(viewModel.members, id: \.leafIndex) { member in
                            HStack {
                                memberIdentity(member)
                                    // ADR-0099 step 4 — ask about the rows on
                                    // screen.
                                    .task(id: member.signaturePublicKey) {
                                        if viewModel.ownLeafIndex != member.leafIndex {
                                            suspensions.check([member.signaturePublicKey])
                                        }
                                    }
                                Spacer()
                                // ADR-0022 — the promote / demote toggle. The rule
                                // makes `.roles` OWNER-only, not owner-or-admin:
                                // a role-table change is owner-only and every peer
                                // refuses an admin's, so an admin offered this
                                // would be offered a button whose every press is
                                // rejected.
                                //
                                // The section rule answers whether this reader
                                // gets the control at all; which ROW carries one
                                // is ``MemberRowActions``: never the owner's row,
                                // never our own.
                                let rowActions = viewModel.memberRowActions(member)
                                if sections.contains(.roles), let toggle = rowActions.adminToggle {
                                    let isAdmin = toggle == .take
                                    Button {
                                        viewModel.onToggleAdmin(
                                            member: member,
                                            makeAdmin: !isAdmin
                                        )
                                    } label: {
                                        Text(l10n.t(isAdmin ? "chat.members.admin.remove" : "chat.members.admin.make"))
                                            .lakkoTouchTarget()
                                    }
                                    .buttonStyle(.borderless)
                                    .disabled(viewModel.membershipBusy)
                                }
                                // Remove: the owner on anyone else, an admin on
                                // plain members only, a member on nobody, anyone
                                // in an open group (``MemberRowActions``; seen
                                // live 2026-11-22: an admin had it on the owner's
                                // row).
                                //
                                // NOT routed through `sections`: the shared rule
                                // has no section for removing a member. `.addMember`
                                // names adding somebody and nothing else, and
                                // borrowing it here would assert an equivalence
                                // the rule does not make. The capability is the
                                // same one `.addMember` was computed from, read
                                // directly, which is what the rule expects of a
                                // control it does not name.
                                if viewModel.canManageMembers, rowActions.remove {
                                    Button(role: .destructive) {
                                        // `proposal-based-membership.md` section
                                        // 6, "No confirmation" (2026-11-04): an
                                        // owner or admin decides, so Remove acts
                                        // on the tap; the row's `Waiting to be
                                        // removed.` says when it waits.
                                        viewModel.onRemoveMember(leafIndex: member.leafIndex)
                                    } label: {
                                        Text(l10n.t("common.remove")).lakkoTouchTarget()
                                    }
                                    .buttonStyle(.borderless)
                                    // UX 5.3 / 16.3 — visible but disabled while
                                    // this member's removal is pending.
                                    .disabled(
                                        viewModel.membershipBusy
                                            || viewModel.pendingAnnotation(member) != nil)
                                }
                            }
                        }
                    }
                }
                // ADR-0045 (UX §5 item 6 / §6.1.1) — THE EXIT BLOCK: bottom of
                // the panel, one block whose meaning is *the exit*, with two
                // ROLE-DISJOINT controls of which exactly one is ever live.
                //
                // The owner's `Leave group` used to be HIDDEN, and this reverses
                // that — not because the old argument (a control that always
                // refuses is worse than no control) was wrong, but because it
                // was right only while transfer was unreachable. A disabled
                // control whose reason names the action directly above it is a
                // signposted route, and it is the same visible-but-disabled
                // pattern §5.3 already uses for a pending row's `Remove`. Hiding
                // it now would leave an owner looking for the exit finding
                // nothing at all about leaving.
                //
                // `.hidden` only on the proposal path: a legacy group's core has
                // no self-remove route and no owner to transfer from.
                //
                // ## Why `sections` is NOT the gate here, alone in this panel
                //
                // Every other block above asks `groupInfoSections` whether it
                // belongs. This one does not, and the reason is arithmetic
                // rather than taste: `group_info_sections` returns `.deleteChat`
                // on every ended membership and `.leaveGroup` on every live path
                // where `canLeave` holds — and `canLeave` is fed the SAME pair of
                // conditions `exitBlock` hides on. So wrapping this `switch` in
                // a test of those sections would be a condition true on exactly
                // the inputs that already reach a non-`.hidden` arm: a gate in
                // shape only, reading as protection it does not provide.
                //
                // Per-arm gating adds nothing either, because the two agree arm
                // for arm. `.ended` fires on the `membershipEnded` that produces
                // `.deleteChat`. `.owner` fires on the `isOwner` that produces
                // `.transferOwnership` — and cannot fire without a role table,
                // since `ownRole` and `usesProposalPath` are the same
                // `groupRoles()` read, so `isOwner && !usesProposalPath` cannot
                // hold. `.hidden` fires on exactly `!canLeave`, where the rule
                // returns neither control.
                //
                // What the machine decides ON TOP of that — which of the two
                // role-disjoint controls is live, and the sentence explaining
                // why the other is not — the section list says nothing about,
                // and that is the whole of ADR-0045 UX §6.1. It stays here.
                // ADR-0059 section 6 — share the listed channels this person
                // follows with this group. Not a block of the shared info rule
                // (`lakko-ui-rules`), as on web: shown in every group this
                // device is still a member of.
                if !viewModel.membershipHasEnded {
                    ShareChannelsSection(
                        hub: viewModel.sharedChannelsHub, groupIdHex: viewModel.groupIdHex)
                }
                // ADR-0099 / UX 2.1 — Report the group, by its `@name`, for
                // anyone but the owner (the shared rule decides).
                if sections.contains(.report), viewModel.groupHandle != nil {
                    Section {
                        Button(role: .destructive) {
                            reportRequest = viewModel.groupReportRequest()
                        } label: {
                            Label(l10n.t("report.action"), icon: .flag)
                                .foregroundStyle(Color.lakkoDanger)
                        }
                    }
                }
                switch viewModel.exitBlockState {
                case .hidden:
                    EmptyView()
                // ADR-0045 UX §6.2.4 / §6.2.7 — once the membership has ended,
                // both of the other controls are gone (one names a group the
                // reader is not in, the other is owner-only and they are not)
                // and the block holds `Delete this chat` instead.
                //
                // This slot is the right home by §6.1.1's own argument: the
                // block's meaning is *the exit*, and once you are out the only
                // exit-shaped action left is closing the door behind you. A
                // permanently dead row with no action available is its own
                // defect — everything else about this state is "you cannot",
                // and this is the one thing they still can.
                //
                // It is also the ONE control in this whole design that destroys
                // user data on request. Everything else in §6.2 removes a claim
                // the UI should not have been making; this removes a transcript
                // that exists nowhere else, on one confirmation, with no undo
                // and no export. The confirmation says so in as many words, and
                // that is the only protection there is.
                case .ended:
                    Section {
                        Button(role: .destructive) {
                            deleteConfirmPresented = true
                        } label: {
                            Text(deleteChatControl)
                        }
                        .disabled(viewModel.membershipBusy)
                    }
                case .owner where viewModel.isAloneInGroup || sections.contains(.deleteGroup):
                    // ADR-0087 sections 10 and 11 — an owner alone: `Delete
                    // group` instead of `Transfer ownership` and `Leave group`.
                    Section {
                        Button(role: .destructive) {
                            deleteGroupConfirm = true
                        } label: {
                            Text(l10n.t("group_delete.action"))
                        }
                        .disabled(viewModel.membershipBusy)
                    }
                    .lakkoDialog(
                        isPresented: $deleteGroupConfirm,
                        title: l10n.t("group_delete.title"),
                        message: l10n.t(
                            "group_delete.body",
                            texts: ["name": viewModel.groupHandle?.handle ?? viewModel.conversationTitle])
                    ) {
                        [
                            .danger(l10n.t("group_delete.confirm")) {
                                viewModel.onDeleteAloneGroup(onDone: onDeleted)
                            },
                            .cancel(),
                        ]
                    }
                case .owner(let transfer, let leave):
                    Section {
                        // NOT destructive-styled at rest. Red would file it with
                        // `Remove` and `Leave group`, and an owner scanning for
                        // a way out should not have to read a warning colour to
                        // find one. Transfer is not a destruction; it is a
                        // handover that happens to be final, and finality is a
                        // property of the step below, not of the control that
                        // opens it.
                        Button(l10n.t("chat.transfer.action")) { viewModel.openTransferStep() }
                            .disabled(viewModel.membershipBusy || !transfer.enabled)
                        if let reason = transfer.disabledReason {
                            Text(reason)
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                        Button(role: .destructive) {
                            // Unreachable — the control is disabled for as long
                            // as this device is the owner. The action is left
                            // wired rather than stubbed so the two arms of this
                            // switch stay the same control in the same slot.
                            leaveConfirmPresented = true
                        } label: {
                            Text(l10n.t("chat.leave.action"))
                        }
                        .disabled(true)
                        // The reason is adjacent TEXT rather than a decoration:
                        // a VoiceOver reader who cannot see the greyed control
                        // must still hear why (UX §13).
                        if let reason = leave.disabledReason {
                            Text(reason)
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                    }
                case .member(let leave):
                    Section {
                        Button(role: .destructive) {
                            leaveConfirmPresented = true
                        } label: {
                            Text(l10n.t("chat.leave.action"))
                        }
                        // UX §5.3 — visible but disabled once we have asked.
                        // Hiding it then would read as the permission having
                        // vanished, where our own row's `Waiting to leave.`
                        // annotation explains a disabled control.
                        .disabled(viewModel.membershipBusy || !leave.enabled)
                        if let reason = leave.disabledReason {
                            Text(reason)
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                    }
                }
            }
            // ADR-0045 UX §6.1.11 / §14 — the transfer step is a further push
            // on the same stack, never a sheet: one surface owns the whole
            // choice, because splitting it would put the warning and the button
            // on different screens.
            // Reactions-and-emoji spec section 9 / UX 4.1 — pushed screens.
            // The pushed screens are routes on the tab's path
            // (``GroupInfoSubscreen``). The transfer step is opened and closed
            // by the view model; the path follows it.
            .onChange(of: viewModel.transferStepOpen) { _, open in
                if open { onOpenSubscreen(.transferOwnership) } else { onCloseSubscreen(.transferOwnership) }
            }
            // UX §3 / §6 — the confirmation is the LAST EXIT, not a courtesy: a
            // published request cannot be withdrawn (there is no wire withdraw,
            // and evicting it locally would leave it live in every peer's
            // store). The body carries the one fact the user needs — that they
            // remain in the group, receiving messages, until someone applies it.
            .lakkoDialog(
                isPresented: $leaveConfirmPresented,
                title: l10n.t("chat.leave.title"),
                message: l10n.t("chat.leave.body")
            ) {
                [.danger(l10n.t("chat.leave.confirm")) { viewModel.onLeaveGroup() }, .cancel()]
            }
            // ADR-0099 / UX 2.3 — `Leave the group`, when checked, goes with
            // the report.
            .reportSheet($reportRequest) { follow in
                if follow == .leave { viewModel.onLeaveGroup() }
            }
            // ADR-0045 UX §6.2.4 — reached only by a device whose own leaf was
            // retired (ADR-0087 section 9).
            .lakkoDialog(
                isPresented: $deleteConfirmPresented,
                title: deleteChatTitle,
                message: deleteChatBody
            ) {[
                .danger(l10n.t("common.delete")) {
                    // Close the sheet and leave the thread only when the delete
                    // actually landed; a refusal leaves the panel open with the
                    // error slot filled, rather than dropping the user out of a
                    // chat that is still there.
                    if viewModel.onDeleteChat() {
                        onDeleted()
                    }
                },
                .cancel(),
            ]}
            // Section 2.2 — the panel is the group's info, not only its
            // roster, and it is now only ever opened for a group.
            .navigationTitle(l10n.t("chat.info.group"))
            .navigationBarTitleDisplayMode(.inline)
            // Section 3 — the system back returns to the conversation; there
            // is no Done any more.
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    if viewModel.membershipBusy {
                        ProgressView().controlSize(.small)
                    }
                }
            }
            .onAppear { viewModel.groupInfoAppeared() }
            .onDisappear { viewModel.groupInfoDisappeared() }
            // The conversation's receive loop is a `.task` of the chat screen,
            // which this screen covers, so it stops while the info is up. It
            // runs here too: a membership change made on this screen (remove,
            // make admin) is applied by the owner's sweep only once the poll
            // has read the proposal back, and without a poll it waited until
            // the chat was opened again (seen on an iPhone 2026-11-10: "2
            // membership changes are waiting to apply" on the owner's device).
            .task {
                // Waits while the membership has ended, as the chat's loop does.
                while !Task.isCancelled {
                    if !viewModel.pollLoopShouldContinue {
                        await viewModel.waitUntilMembershipResumes()
                        continue
                    }
                    await viewModel.pollOnceLongPoll()
                    await Task.yield()
                }
            }
            // UX 9.1 — the dialog over whichever screen of the conversation is
            // up; a cover cannot be presented from a screen under this one.
            .modifier(EndDialogPresenter(viewModel: viewModel, active: viewModel.conversationInfoOpen))
            // UX 9.1 — `OK`, then Chats: the info and the conversation under
            // it both go. The conversation's own screen is covered here, and a
            // covered screen in the stack does not see the change.
            .onChange(of: viewModel.conversationGone) { _, gone in
                if gone { onDeleted() }
            }
            // `docs/ux/group-and-channel-privacy.md` section 8.1 — `Review`
            // on the requests bar, or a request notification, opens this
            // screen at `Join requests`.
            .onChange(of: viewModel.scrollToJoinRequests, initial: true) { _, _ in
                scrollToJoinRequestsIfAsked(joinRequestsProxy)
            }
            .onChange(of: viewModel.pendingJoins.count) { _, _ in
                scrollToJoinRequestsIfAsked(joinRequestsProxy)
            }
        }
    }

    /// The `Join requests` section's scroll id.
    static let joinRequestsAnchor = "group-info.join-requests"

    /// Section 8.1 — scroll to `Join requests` once it is on screen, then
    /// drop the request.
    private func scrollToJoinRequestsIfAsked(_ proxy: ScrollViewProxy) {
        guard viewModel.scrollToJoinRequests else { return }
        guard viewModel.canManageMembers, !viewModel.pendingJoins.isEmpty else { return }
        viewModel.scrollToJoinRequests = false
        DispatchQueue.main.async {
            withAnimation { proxy.scrollTo(Self.joinRequestsAnchor, anchor: .top) }
        }
    }

    /// A member's avatar, name and pending annotation. A member who is a
    /// contact (never this account) opens their contact screen (section 2.2),
    /// whose back returns here; anyone else is not tappable.
    @ViewBuilder
    private func memberIdentity(_ member: GroupMember) -> some View {
        let rowText = viewModel.memberRowText(member)
        let content = HStack {
            InitialsAvatar(
                name: viewModel.memberInitialsName(member),
                identity: base64Encode(member.signaturePublicKey),
                size: 32, placeholderIcon: .personFill,
                photo: viewModel.memberPhoto(member))
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 6) {
                    Text(rowText.title)
                        .foregroundStyle(Color.lakkoText)
                    // Section 2.2 — "Owner" / "Admin" after the name, muted.
                    if let mark = viewModel.memberRowActions(member).mark {
                        Text(l10n.t(mark == .owner ? "chat.members.owner.marker" : "chat.members.admin.marker"))
                            .font(.footnote)
                            .foregroundStyle(Color.lakkoTextMuted)
                    }
                    // ADR-0099 step 4 — a suspended member: a muted marker
                    // after the name. The remove control stays as it is.
                    if SuspensionMarkRules.showsMemberMarker(
                        isOwnRow: viewModel.ownLeafIndex == member.leafIndex,
                        suspended: suspensions.isSuspended(member.signaturePublicKey)) {
                        Text(l10n.t("suspended.member"))
                            .font(.footnote)
                            .foregroundStyle(Color.lakkoTextMuted)
                    }
                }
                // `docs/ux/profile-names.md` section 3 — the verified username
                // under the name, once.
                if let subtitle = rowText.subtitle {
                    Text(subtitle)
                        .font(.subheadline)
                        .foregroundStyle(Color.lakkoTextMuted)
                }
                // ADR-0045 S4a — NO optimistic update: a member with a pending
                // removal stays in the roster and is annotated. Dropping the row
                // would assert they are gone while they are still in the group
                // and still decrypting every message.
                if let annotation = viewModel.pendingAnnotation(member) {
                    Text(annotation)
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
            }
        }
        // ADR-0098 section 2 — a visible member row asks whether the account
        // still exists, when a check is due (never for this device's own row).
        .checksAccountExists(
            personKey: viewModel.ownLeafIndex == member.leafIndex ? nil : PersonKey.of(member))
        if viewModel.ownLeafIndex != member.leafIndex,
           let messageId = contacts.contactMessageId(forPersonKey: member.signaturePublicKey) {
            Button { onOpenContact(messageId) } label: { content.contentShape(Rectangle()) }
                .buttonStyle(.borderless)
                .accessibilityIdentifier("group-info-member-contact")
        } else {
            content
        }
    }

    /// A prospective member has no roster row yet, so the label comes from the
    /// one resolver over the signature key the request carries (ADR-0048): a
    /// rename or a profile already known for that key, else the fingerprint
    /// without `@`.
    @MainActor
    private static func pendingAddLabel(_ request: PendingRequest) -> String {
        listLabel(request)
    }

    /// The bare name a row's initials are taken from, or nothing.
    @MainActor
    private static func initialsName(keyB64: String?) -> String {
        guard let keyB64, let bytes = base64Decode(keyB64) else { return "" }
        let resolved = ProfileDirectory.shared.resolve(signatureKey: bytes)
        return resolved.isPlaceholder ? "" : resolved.name
    }

    @MainActor
    private static func listLabel(_ request: PendingRequest) -> String {
        guard let b64 = request.addSignatureKeyB64,
              let bytes = base64Decode(b64) else { return Localization.text("chat.members.unnamed") }
        return ProfileDirectory.shared.resolve(signatureKey: bytes).listLabel
    }

    /// The same identity treatment as ``pendingAddLabel(_:)``, reachable from a
    /// bare signature key — a `Not applied` row has left the pending set, so it
    /// no longer has a `PendingRequest` to carry it.
    @MainActor
    private static func unappliedLabel(_ item: UnappliedAdd) -> String {
        guard let bytes = base64Decode(item.addSignatureKeyB64) else {
            return Localization.text("chat.members.unnamed")
        }
        return ProfileDirectory.shared.resolve(signatureKey: bytes).listLabel
    }

    private var memberCountLabel: String {
        let n = viewModel.members.count
        return l10n.t("chat.members.heading", texts: ["count": n.formatted(.number.locale(l10n.locale))])
    }

}

/// ADR-0045 UX §6.1.4 / §6.1.5 — the ownership-transfer step.
///
/// **There is NO second dialog behind this, and that is the design rather than a
/// shortcut**: this step IS the confirmation, which happens to require two
/// choices to be well-formed. Stacking an `Are you sure?` on a surface that
/// already asked two questions buys friction of the kind that gets dismissed
/// reflexively, and a sheet over a sheet is idiomatic on none of the three
/// platforms. What replaces it is friction that cannot be discharged without
/// reading — the action names the person, is disabled until one is picked, and
/// uses the picked row's label verbatim.
///
/// **Ordering inside the step is load-bearing**: the irreversibility statement
/// sits ABOVE the role choice. Below it, the pre-selected option would read as
/// the safe one and the warning would read as being about the other one. It is
/// also what puts *"This cannot be undone"* ahead of the control that does it in
/// VoiceOver's focus order (UX §13).
struct TransferOwnershipStep: View {
    @ObservedObject var viewModel: ChatViewModel
    @ObservedObject private var l10n = Localization.shared

    var body: some View {
        List {
            Section {
                Text(transferIrreversibleHeadline)
                    .font(.footnote.weight(.semibold))
                Text(transferIrreversibleBody)
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            // §6.1.3 — every member except the owner, in the roster's own order,
            // with a muted `Admin` MARKER rather than a filter. An admins-only
            // picker is EMPTY in the commonest small group (owner plus one
            // member, no admins ever appointed) — the exact dead end this
            // feature exists to close, reappearing as a UI rule. The selection
            // VALUE is the 32-byte signature key, never the leaf: OpenMLS hands
            // a vacated leaf to the next Add.
            Section(l10n.t("chat.transfer.new_owner_legend")) {
                ForEach(viewModel.transferPickerRows) { row in
                    Button {
                        viewModel.transferPick = row.signatureKeyB64
                    } label: {
                        HStack {
                            // The members list's own two lines (§6.1.3).
                            VStack(alignment: .leading, spacing: 2) {
                                HStack(spacing: 6) {
                                    Text(row.label)
                                    if row.isAdmin {
                                        Text(l10n.t("chat.members.admin.marker"))
                                            .font(.caption2)
                                            .foregroundStyle(.secondary)
                                    }
                                }
                                if let line = row.usernameLine {
                                    Text(line)
                                        .font(.subheadline)
                                        .foregroundStyle(Color.lakkoTextMuted)
                                }
                            }
                            Spacer()
                            if viewModel.transferPick == row.signatureKeyB64 {
                                LkIconView(.checkmark, size: 20)
                            }
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    // A single-select GROUP, not a list of buttons, and the row
                    // announces the roster label plus `, admin` where the marker
                    // shows (UX §13).
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel(
                        row.isAdmin
                            ? l10n.t("chat.transfer.candidate_admin", texts: ["name": row.label])
                            : row.label)
                    .accessibilityAddTraits(
                        viewModel.transferPick == row.signatureKeyB64
                            ? [.isButton, .isSelected] : .isButton)
                }
            }
            // §6.1.4 — a real decision, pre-selected but never defaulted. A
            // single-select control, NEVER a checkbox: a checkbox has an
            // unstated default state and this has none. The core refuses to
            // default it because either silent choice is wrong in one direction,
            // and the UI must not undo with a layout choice what the core
            // protected with a type.
            Section(l10n.t("chat.transfer.role_legend")) {
                ForEach(outgoingOwnerOptions) { option in
                    Button {
                        viewModel.transferOutgoing = option.value
                    } label: {
                        HStack(alignment: .top) {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(option.label)
                                Text(option.consequence)
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                            }
                            Spacer()
                            if viewModel.transferOutgoing == option.value {
                                LkIconView(.checkmark, size: 20)
                            }
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel(option.label)
                    .accessibilityHint(option.consequence)
                    .accessibilityAddTraits(
                        viewModel.transferOutgoing == option.value
                            ? [.isButton, .isSelected] : .isButton)
                }
            }
            Section {
                // Note APPLIED, not NOW: the transfer is a proposal, and
                // asserting the exit is open before the commit lands would be
                // the optimistic update §3 forbids.
                Text(transferUnlocksLeaveMessage)
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                Button(role: .destructive) {
                    viewModel.onTransferOwnership()
                } label: {
                    Text(viewModel.transferActionState.label)
                }
                .disabled(viewModel.membershipBusy || !viewModel.transferActionState.enabled)
                if let err = viewModel.membershipError {
                    Text(err.text)
                        .font(.footnote)
                        .foregroundStyle(.red)
                }
            }
        }
        .navigationTitle(l10n.t("chat.transfer.action"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarLeading) {
                if viewModel.membershipBusy {
                    // §14's busy convention on this platform: a spinner plus
                    // `disabled`, never an `-ing…` label in the button.
                    ProgressView().controlSize(.small)
                }
            }
            ToolbarItem(placement: .topBarTrailing) {
                // `Cancel` is a PRE-PUBLISH exit, and it is the last one.
                // Nothing here is a withdraw: once the proposal is published it
                // is in every member's store and dies only when some commit
                // lands, so no client may offer a cancel afterwards —
                // including, and especially, for a transfer.
                Button(l10n.t("common.cancel")) { viewModel.cancelTransferStep() }
                    .disabled(viewModel.membershipBusy)
            }
        }
    }
}

/// The chat header's principal item (UX spec section 5.2): a small avatar,
/// the name, and one muted line under it.
private struct ChatTitleView: View {
    let title: String
    let subtitle: String?
    /// Hashed for the avatar tint only; never shown.
    let identity: String
    let isGroup: Bool
    /// ADR-0084 — the other person of a one-to-one, for their photo.
    var personKey: Data? = nil

    /// The bar item's height, fixed on purpose. As a `.principal` toolbar
    /// item this view is measured by the navigation bar at a fitting width,
    /// and a height that depends on that width (two truncating lines beside
    /// an avatar) gives the bar something to re-measure on every layout pass.
    /// That re-measuring was one leg of the layout feedback loop the toolbar
    /// call buttons describe (the `TimelineView`s inside bar items were the
    /// driver; removing them ended the loop on every chat). The fixed size is
    /// kept so the bar has nothing width-dependent to measure here at all.
    static let barHeight: CGFloat = 36
    /// The most the two text lines may take. With the width capped here and
    /// the whole item sized to its own ideal (`fixedSize` below), the bar's
    /// proposals cannot change the item's size.
    static let maxTextWidth: CGFloat = 170

    var body: some View {
        HStack(spacing: 8) {
            InitialsAvatar(
                name: title, identity: personKey?.base64EncodedString() ?? identity, size: 32, isGroup: isGroup,
                photo: personKey.map(AvatarPhoto.person) ?? (isGroup ? AvatarPhoto.group(identity) : nil),
                // UX profile-screen section 7: the chat header plays the
                // video always on a touch platform.
                playsVideo: true)
            VStack(alignment: .leading, spacing: 0) {
                Text(title)
                    .font(.headline)
                    .lineLimit(1)
                if let subtitle {
                    Text(subtitle)
                        .font(.caption)
                        .foregroundStyle(Color.lakkoTextMuted)
                        .lineLimit(1)
                }
            }
            .frame(maxWidth: Self.maxTextWidth, alignment: .leading)
        }
        .frame(height: Self.barHeight)
        .fixedSize()
        .accessibilityElement(children: .combine)
    }
}

/// UX 9.1 — "You are no longer in {name}.", over the conversation. One button,
/// then Chats. Dismissing it any other way means the same.
private struct EndDialogPresenter: ViewModifier {
    @ObservedObject var viewModel: ChatViewModel
    /// Whether this screen is the one on top.
    let active: Bool

    func body(content: Content) -> some View {
        content.lakkoDialog(
            item: Binding(
                get: { active ? viewModel.endDialog : nil },
                set: { if $0 == nil { viewModel.endDialogClosed() } })
        ) { dialog in
            LakkoDialogContent(
                title: Localization.text("chat.ended.notice", texts: ["name": dialog.name]),
                message: Localization.text("chat.ended.notice_body"),
                detail: dialog.draft.map {
                    LakkoDialogDetail(
                        label: Localization.text("chat.ended.unsent_draft"),
                        text: $0,
                        copyTitle: Localization.text("common.copy"))
                },
                actions: [.primary(Localization.text("common.ok")) {}])
        }
    }
}

// MARK: - ADR-0092 helpers

/// The editor or reader the chat screen presents (UX sections 5, 7-11).
enum ContentScreenRequest: Identifiable {
    case poll
    case checklist(editing: ChatMessage?)
    case location
    case contact
    case article(editing: ChatMessage?)
    case reader(ChatMessage)
    case results(ChatMessage)
    case camera

    var id: String {
        switch self {
        case .poll: return "poll"
        case .checklist(let m): return "checklist-\(m?.messageId ?? 0)"
        case .location: return "location"
        case .contact: return "contact"
        case .article(let m): return "article-\(m?.messageId ?? 0)"
        case .reader(let m): return "reader-\(m.messageId)"
        case .results(let m): return "results-\(m.messageId)"
        case .camera: return "camera"
        }
    }
}

/// `Close this poll?` / `Close this checklist?` for one message.
struct ContentCloseConfirm: Identifiable {
    let message: ChatMessage
    let isPoll: Bool
    var id: Int64 { message.messageId }
}

/// UX section 2.4 — what this device has.
enum ContentDevice {
    static var hasCamera: Bool { UIImagePickerController.isSourceTypeAvailable(.camera) }
    /// Every iPhone and iPad has a location service; whether it may be used
    /// is the location screen's question (UX section 9.4).
    static let hasLocation = true
}
