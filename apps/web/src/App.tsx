// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * Lakko web client root component.
 *
 * 1.16a was a single page that ran a "Hello core" probe inline.
 * 1.16b moves to a real shell:
 *
 *   - `<AuthProvider>` exposes the session state to every route.
 *   - `<MemoryRouter>` from @solidjs/router over `originHistory` serves the
 *     routes defined in
 *     `routes/routes.tsx`. Public pages (`/login`, `/signup`) and
 *     protected pages (`/`, `/contacts`, `/chat/:id`, `/dev`) are
 *     gated by `<RequireAnonymous>` / `<RequireSession>` guards,
 *     respectively.
 *   - The original "core probe" lives at `/dev` (DevProbe.tsx) and
 *     stays as a smoke surface — real users never land there.
 *
 * ## Provider order
 *
 * `<ChatProvider>` MUST wrap `<AuthProvider>`, not the other way
 * round. `AuthProvider`'s body synchronously calls `useChats()`
 * (it owns the canonical `WasmIdentity` and clears MLS state on
 * logout / forgetDevice — see 1.16e5 / 1.16e6c1), so the chat
 * context has to be in scope when AuthProvider mounts.
 *
 * No business logic in this file on purpose: every screen lives in
 * its own module so swapping a route is a single import change.
 */
import { FolderEditorHost } from "./chat/folders/FolderEditor";
import { Show, type Component } from "solid-js";
import { isDesktop } from "./platform";
import { DesktopBridge } from "./platform/DesktopBridge";
import { OpenInApp } from "./platform/OpenInApp";
import { MemoryRouter, type RouteSectionProps } from "@solidjs/router";
import { originHistory } from "./routes/origin-history";
import { AuthProvider } from "./auth/AuthContext";
import { ChatProvider } from "./chat/ChatContext";
import { BackgroundReceiveProvider } from "./chat/BackgroundReceiveContext";
import { UnsentOutboxProvider } from "./chat/UnsentOutboxContext";
import { TranslationProvider } from "./translation/TranslationContext";
import { CallActionListener } from "./calls/CallActionListener";
import { CallHostProvider, CallHostView } from "./calls/CallHostContext";
import { ChannelsHydration } from "./channels/ChannelsHydration";
import { ChannelSubscriptionSync } from "./channels/ChannelSubscriptionSync";
import { ChannelPostSync } from "./feed/ChannelPostSync";
import { ChannelPostNotifier } from "./feed/ChannelPostNotifier";
import { JoinRequestNotifier } from "./chat/JoinRequestNotifier";
import { ChannelPublisherLoops } from "./channels/ChannelPublisherLoops";
import { OwnMemberCardsRuntime } from "./channels/own-member-card";
import { ChannelFeedbackRuntime } from "./channels/ChannelFeedbackRuntime";
import { DeviceGroupSyncProvider } from "./devices/sync/DeviceGroupSyncContext";
import {
  MailboxJoinFailureBanner,
  MailboxProvider,
} from "./contacts/MailboxContext";
import { OneToOneContactAdoption } from "./contacts/OneToOneContactAdoption";
import { ProfileProvider } from "./profile/ProfileContext";
import { ReachProvider } from "./reach/ReachProvider";
import { ScopedDiscoveryRuntime } from "./reach/ScopedDiscoveryRuntime";
import { OwedDeviceRemovals } from "./devices/OwedDeviceRemovals";
import { OwedKeyRotation } from "./devices/OwedKeyRotation";
import { AccountNotices } from "./auth/protect/AccountNotices";
import { RenameResume } from "./auth/rename-runtime";
import { GroupHandleRuntime } from "./chat/GroupHandleRuntime";
import { ConversationRejoinRuntime } from "./chat/ConversationRejoinRuntime";
import { PersonStatusRuntime } from "./people/PersonStatusRuntime";
import { BlobAccessRuntime } from "./storage/BlobAccessRuntime";
import { AttachRuntime } from "./attach/AttachRuntime";
import { GroupClosedProvider } from "./chat/GroupClosedContext";
import { GroupNameProvider } from "./chat/GroupNameContext";
import { JournalOwnershipProvider } from "./ds/JournalOwnershipContext";
import { PinProvider } from "./chat/PinContext";
import { SharedChannelsProvider } from "./discover/SharedChannelsContext";
import { ReadWatermarkProvider } from "./chat/ReadWatermarkContext";
import { CallLogProvider } from "./calls/CallLogContext";
import { MembershipEndProvider } from "./chat/MembershipEndContext";
import { MembershipEndToast } from "./chat/MembershipEndNotices";
import { WakeNavigator } from "./push/WakeNavigator";
import { routes } from "./routes/routes";
import { SwUpdateBanner } from "./sw/SwUpdateBanner";
import { ConfirmDialog } from "./ui/ConfirmDialog";
import { ReportSheetHost } from "./moderation/ReportSheet";
import { UsernamePrompt } from "./auth/UsernamePrompt";

/**
 * Router-level layout (G-36). Renders the active route unchanged and
 * mounts the push notification-tap reader alongside it.
 *
 * The reader has to live INSIDE `<Router>` (it calls `useNavigate`)
 * but OUTSIDE any individual route, so that a tap captured on a cold
 * `/?wake=…` open survives the `/` -> `/login` -> `/` bounce a
 * password re-entry performs. `<Router root>` is exactly that slot.
 *
 * The call UI (`CallHostView`) lives here for the same reason: inside the
 * router (its banners link to routes) and outside every route, including the
 * public `/c/` call-link landing, so no route change hides a ringing call or
 * unmounts a live one of any kind. It renders nothing without a call.
 */
const RootLayout: Component<RouteSectionProps> = (props) => (
  <>
    <WakeNavigator />
    {/*
     * Accept / Decline pressed on a ringing background notification. Here for
     * the same reason as the reader above — it must survive the cold-open
     * login bounce, because on that path the user pressed Accept before the
     * app existed and the call has not reached the slot yet.
     */}
    <CallActionListener />
    {/*
     * ADR-0085 section 4 - the desktop host's badge, quit question, Settings
     * menu item and keyboard shortcuts. Inside the router (it navigates);
     * the browser build never mounts it.
     */}
    <Show when={isDesktop()} fallback={<OpenInApp />}>
      <DesktopBridge />
    </Show>
    {/*
     * docs/ux/channel-notifications.md - a new channel post this device
     * read raises a notification. Inside the router: a tap opens the channel.
     */}
    <ChannelPostNotifier />
    {/*
     * docs/ux/group-and-channel-privacy.md section 8.1 - a request to join a
     * group this account owns or administers raises a notification. Inside
     * the router: a tap opens the group's info at Join requests.
     */}
    <JoinRequestNotifier />
    {props.children}
    <CallHostView />
    {/*
     * ADR-0099 section 2 - the one report sheet. In the router (Add messages
     * opens a conversation) and outside every route, so a report started on
     * one screen survives the trip to another.
     */}
    <ReportSheetHost />
  </>
);

/**
 * Provider order rationale:
 *
 *   <ChatProvider> — AuthProvider's body synchronously calls
 *     `useChats()` (chat state is cleared on logout / forgetDevice).
 *     Has to be in scope before AuthProvider mounts.
 *
 *   <AuthProvider> — exposes session state. Owns the canonical
 *     export-key-derived Identity.
 *
 *   <DeviceGroupSyncProvider> — Phase 2a3e2b. Reads
 *     `useAuth().state()` to know when to bootstrap a per-session
 *     DeviceGroup handle + poll loop. MUST be inside AuthProvider
 *     so the auth-state subscription resolves.
 *
 *   <ReachProvider> — ADR-0060 scoped discovery: the session's reach keys
 *     and the "who can find me" setting, synced to the account mailbox.
 *     Above ProfileProvider, which reads the grants a profile carries.
 *   <ProfileProvider> — ADR-0048 profile names: the own profile, the
 *     received-profile store, username verification, publishing into groups
 *     and the one display resolver. Inside Auth + Chat (it reads the session
 *     and publishes through the canonical identity) and ABOVE the mailbox,
 *     whose Welcome joins and contact requests feed it.
 *
 *   <JournalOwnershipProvider> — ADR-0057 journal ownership: which journals
 *     this account owns (root), the registrar seeds other owners handed it,
 *     and the owner's appointment of registrars. Inside the profile provider
 *     (it reads the account ids profiles carry) and ABOVE every receive loop,
 *     which hands it registrar-seed envelopes.
 *
 *   <GroupNameProvider> — ADR-0051 shared group names: the per-group store,
 *     the role-gated receive and the growth re-send. Inside Auth + Chat for
 *     the same reasons, and ABOVE the mailbox, whose Welcome joins title
 *     from it.
 *
 *   <GroupClosedProvider> — ADR-0073 R.6 successor claims: the per-group
 *     claim state and the receive rule (first eligible claim wins). No
 *     surface: nothing reads it to draw anything.
 *     Beside the group-name provider, for the same reasons.
 *
 *   <PinProvider> — ADR-0052 decision 3 pinned messages: the per-conversation
 *     store of shared and personal pins, the role-gated receive and the
 *     growth re-send. Beside the group-name provider, for the same reasons.
 *
 *   <SharedChannelsProvider> — ADR-0059 section 6: the channels members
 *     share inside a group, the per-group "Share my channels" switch and its
 *     send, receive and growth re-send. Beside the pin provider, for the
 *     same reasons (both receive paths feed it).
 *
 *   <MailboxProvider> — the identity-mailbox receive loop (contact
 *     requests, acks, Welcomes) for the whole signed-in session, and
 *     the pending-request list the Contacts route renders. Inside
 *     AuthProvider for the same reason, and above the router so the
 *     loop does not stop when the user leaves the Contacts route.
 *
 *   <CallHostProvider> — the one call slot (a 1x1, group or call-link call)
 *     and the one call-signaling queue for every chat, so a call rings on
 *     any screen and survives a route change. Its UI (`CallHostView`) is
 *     rendered by the router's root layout, inside the router (and so inside
 *     the background receive, which its group-call banner reads); its state
 *     lives here, above it.
 *
 *   <ReadWatermarkProvider> — ADR-0024 read receipts: the durable
 *     per-group watermark store both receive paths feed, so "Read" survives
 *     a reload and a receipt applied while the chat was closed is kept.
 *
 *   <MembershipEndProvider> — ADR-0087 section 9: the end of a membership.
 *     Below every per-group store it wipes, above what reports to it (the
 *     mailbox's Welcomes, the call host, the background receive).
 *   <CallLogProvider> — docs/ux/calls.md section 6: the durable per-group
 *     record of the calls this device was in, so a finished call leaves a
 *     row in the conversation. ABOVE the call host, which writes to it: a
 *     call can end on any screen, and the row must be recorded there rather
 *     than only where the chat happens to be open.
 *
 *   <BackgroundReceiveProvider> — receives every joined group whose chat
 *     view is not open, feeding the call host and the message log. Inside
 *     the call host, which it hands call signaling to.
 */
const App: Component = () => (
  <ChatProvider>
    <AuthProvider>
      <DeviceGroupSyncProvider>
        <ReachProvider>
        <ProfileProvider>
        <JournalOwnershipProvider>
        <GroupNameProvider>
        <GroupClosedProvider>
        <PinProvider>
        <SharedChannelsProvider>
        <ReadWatermarkProvider>
        <CallLogProvider>
        {/* ADR-0082 — on-device translation and transcription: one
            controller per session, plus the pack dialog and the language
            picker it can raise from any conversation. Above the membership
            end, whose wipe of a conversation deletes its results too. */}
        <TranslationProvider>
        <MembershipEndProvider>
        <MailboxProvider>
        <CallHostProvider>
        <BackgroundReceiveProvider>
        {/* docs/ux/connection-state.md section 7.3 — the outbox: unsent
            messages read back at the landing and sent by the app when the
            servers answer, open conversation or not. */}
        <UnsentOutboxProvider>
          {/*
           * The address bar shows the origin only: the router's paths live in
           * `history.state` (`routes/origin-history.ts`), never in the URL.
           */}
          <MemoryRouter root={RootLayout} history={originHistory}>{routes}</MemoryRouter>
          {/*
           * Per-session hydration of the channel list / subscriber seeds /
           * publisher keys from the encrypted channel log, and the restore of
           * the PublisherGroup provider it carries. Whole-session for the
           * same reason as the receivers above: the list must exist before
           * the Channels route mounts, and the restore must precede any
           * PublisherGroup open.
           */}
          <ChannelsHydration />
          {/*
           * 2026-11-13: the account's channel subscriptions reach every
           * device of the account (and a leave on one drops the channel on
           * the others), through its synced-state registers.
           */}
          <ChannelSubscriptionSync />
          {/*
           * ADR-0063 section 4: while the app is in front, channel posts are
           * fetched and filed into the log the Feed ranks.
           */}
          <ChannelPostSync />
          {/*
           * ADR-0059 section 4 / ADR-0087 section 12: a channel this device
           * publishes to works whether or not anyone opens it - rotation,
           * public seeds, letting subscribers in, co-publisher requests -
           * while the app is open, whatever screen is showing.
           */}
          <ChannelPublisherLoops />
          {/* 2026-11-29: the member card of every channel this device reads,
              not only of the one whose screen is open. */}
          <OwnMemberCardsRuntime />
          {/* UX section 9: the short notice of an end, anywhere in the app. */}
          <MembershipEndToast />
          {/*
           * docs/ux/identity-recovery.md section 8b: a session that landed
           * with no username (a passkey sign-in on a new device) learns it
           * from the backup, or asks once.
           */}
          <UsernamePrompt />
          {/* ADR-0087 section 13a: kept ban lists and waiting reactions. */}
          <ChannelFeedbackRuntime />
          {/*
           * ADR-0060 — what this account publishes to be found by (the
           * Everyone publication, the contacts-of-contacts record and the
           * relayed bundle). Whole-session, like the receivers above.
           */}
          <ScopedDiscoveryRuntime />
          {/*
           * ADR-0074 section 2.3 — a device removal whose later steps are
           * still owed is finished at every landing, whatever screen shows.
           */}
          <OwedDeviceRemovals />
          <OwedKeyRotation />
          {/*
           * ADR-0075 section 9 - how the account is protected is read at
           * every landing, and what happened to the account (its password
           * changed by email, a recovery email added) is shown once on each
           * of its devices.
           */}
          <AccountNotices />
          {/* ADR-0076 - changing a username, and finishing one left undone. */}
          <RenameResume />
          {/* ADR-0065 - blob passes, owed deletes and the keep tick. */}
          <BlobAccessRuntime />
          {/* ADR-0092 - the poll and checklist store and the anonymous
              ballot queue, bound to the account. */}
          <AttachRuntime />
          {/* ADR-0087 sections 3 to 5 - owed @name writes, lease renewal,
              and the public record published again when the knock key moves. */}
          <GroupHandleRuntime />
          {/* ADR-0091 phase 2 - a device that fell behind a conversation
              asks to come back, and this device brings back another. */}
          <ConversationRejoinRuntime />
          {/* ADR-0098 - a deleted account: statements, directory answers, the
              on-screen check and the group removal. Renders nothing. */}
          <PersonStatusRuntime />
          {/*
           * A Welcome this device could not open. Top level for the same
           * reason as the update banner below: it is received for the whole
           * session, and the user is rarely on Contacts when it arrives.
           */}
          <MailboxJoinFailureBanner />
          {/*
           * A person this account has a one-to-one conversation with IS a
           * contact. Whole-session: the conversation arrives on any route (a
           * Welcome, a second device's admission) and the Contacts list must
           * hold the person before it is first opened.
           */}
          <OneToOneContactAdoption />
          {/*
           * 1.18f — "new version available" toast. Mounted at
           * the top level so it overlays every route (auth shell
           * + main app shell + invite landing). No route knows
           * it exists; it self-subscribes to the SW_UPDATE_EVENT
           * dispatched by `sw/register.ts`.
           */}
          <SwUpdateBanner />
          {/*
           * ADR-0045 UX §14 — the in-page confirmation that replaced
           * `window.confirm`. Mounted here, beside the update banner and for
           * the same reason: it must overlay every route (auth shell + main
           * app shell + invite landing) and no route knows it exists. Callers
           * reach it through `requestConfirm`; with no host mounted every
           * request resolves `false`, so this mount is what makes the
           * destructive controls live at all.
           */}
          {/*
           * docs/ux/chat-folders.md section 3 - the one folder editor, opened
           * from the folder bar, a row menu and Settings. Before the
           * confirmation dialog so "Discard changes?" and "Delete folder?"
           * draw over it.
           */}
          <FolderEditorHost />
          <ConfirmDialog />
        </UnsentOutboxProvider>
        </BackgroundReceiveProvider>
        </CallHostProvider>
        </MailboxProvider>
        </MembershipEndProvider>
        </TranslationProvider>
        </CallLogProvider>
        </ReadWatermarkProvider>
        </SharedChannelsProvider>
        </PinProvider>
        </GroupClosedProvider>
        </GroupNameProvider>
        </JournalOwnershipProvider>
        </ProfileProvider>
        </ReachProvider>
      </DeviceGroupSyncProvider>
    </AuthProvider>
  </ChatProvider>
);

export default App;
