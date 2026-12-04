<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- SPDX-FileCopyrightText: 2026 Lakko Contributors -->

# Notifications: what this device shows, plays and rings

Status: decided 2026-12-04 (maintainer, section 10); nothing built. Written for the
maintainer's question of 2026-12-03: "why is there no setting to turn
notifications off on the device?". Replaces section 4 of
[`channel-notifications.md`](channel-notifications.md) ("no new switch for
channels") and gives a home to the "previews" setting that
[`desktop.md`](desktop.md) section 4 and `channel-notifications.md` section 1
already refer to but that no client has. Applies to web, desktop, iOS and
Android. Settings section order is unchanged ([`settings.md`](settings.md)
section 1: Notifications is fifth).

## 0. What exists today (read in the code on 2026-12-03, not walked)

- **One switch, Reactions**, on every client, stored on the device: web
  `localStorage` `lakko.notify.reactions.off`, mirrored to the service worker
  through the cached notification words; iOS App Group defaults
  (`ReactionNotificationPreference`), read by the notification extension;
  Android `SharedPreferences` `lakko-reaction-notify`.
- **"Turn on notifications"** (`settings.notifications.off.*`) when the
  system has notifications off: Android only. iOS, web and desktop have no
  such row; desktop.md section 4 asks for one.
- **Desktop** adds Keep running and Open at login to the section
  (desktop.md 3.1). These two stay where they are (section 2, last card).
- **Per-conversation mute** (the synced flags register, ADR-0058) is read on
  the push paths for **calls** (ring or quiet, `lakko_ui_rules::ring`) and for
  **reactions**, and on desktop for messages. **The background paths of web
  (service worker), iOS (notification extension) and Android (messaging
  service) do not read it for an ordinary message**: a message in a muted
  conversation shows a full notification with sound. That contradicts
  desktop.md section 4, `group-and-channel-privacy.md` ("a muted group raises
  no notification") and every messenger's meaning of mute; it is a defect,
  fixed by this spec (section 6.1).
- **No preview choice** on any client: a decrypted notification always shows
  the sender and the text.
- **Sound**: Android posts every message, post and reaction to one channel
  `lakko-messages-v1` at high importance; iOS uses the default sound and, with
  the app open, presents a banner with sound; web uses the browser's default;
  the desktop host always asks for the default sound.

## 1. Decisions

1. **The settings belong to the device and do not sync.** They describe a
   place, not a person: a laptop on a desk and a phone in a pocket are meant
   to behave differently, and turning the laptop quiet must not silence the
   phone. Per-conversation mute keeps syncing, because it describes the
   conversation. Not in the backup, not in the pairing bundle; kept on Log out
   (a device preference), wiped by Forget this device with everything else.
   Syncing them would not reveal them to a server (they would ride the
   end-to-end encrypted device group), so privacy is not the argument; the
   argument is that a synced switch does the wrong thing on the other device.
2. **There is a switch "Notifications" for the whole device**, beside the
   system's own switch. It is not redundant:
   - it is the only control that makes this device **stop receiving push
     wakes** (section 5.3): the platform's push service no longer learns when
     this device is woken, and the battery is not spent decrypting messages
     that will not be shown. The system switch leaves wakes arriving;
   - on iOS an alert push cannot be dropped by the extension (section 5.1), so
     a quiet device has to stop the wakes to be quiet at all;
   - on the web the browser's permission is hard to find and to give back;
   - a shared or work computer can be made quiet from inside Lakko.
3. **Each kind has its own switch**: private chats, groups, channels,
   reactions, and calls ringing. Plus **Mentions and replies**, which lets a
   mention of the person or a reply to their message through a muted group
   (decided 2026-12-04, section 10).
4. **Message preview** is one choice for the whole device: **Name and
   message**, **Name only**, **Nothing**. It covers message notifications
   (messages, reactions, channel posts, contact and join requests). An
   incoming call always shows the caller's name (decided 2026-12-04,
   section 10).
5. **Sound is per kind.** iOS, web and desktop: a Sound switch on the kind's
   page. Android 8+ (Lakko's minimum is 8.0): the system owns sound and
   vibration per notification channel, so Lakko gets one channel per kind and
   the kind's page opens that channel's system page.
6. **The decision is made where the notification is shown**: the iOS
   notification extension, the Android messaging service and call ringer, the
   web service worker, the desktop page, and each app's foreground path. No
   server learns any of these settings (invariant #5): wakes arrive as they do
   today and a switched-off kind is simply not shown. The one server-visible
   effect is section 5.3: a device with the whole-device switch off removes
   its push subscriptions, which push-gw cannot tell apart from leaving a group
   or signing out.
7. **One rule, written once in Rust** (section 7), asked by every path above;
   no client writes the decision by hand.

## 2. Settings > Notifications

No line under the section's title ([`settings.md`](settings.md), note of
2026-12-03). That the settings belong to this device is said on the
whole-device switch's own line instead.

From top to bottom:

1. **Turn on notifications** — only while the system blocks Lakko's
   notifications (section 4). Existing row and keys, now on every client.
2. A card with no title: switch **Notifications**, line "On this device.
   Your other devices keep their own." Off: the line reads "This device
   stays quiet. Messages and calls still arrive in Lakko." and the cards 3
   to 5 are shown dimmed and disabled (not hidden: the person sees what
   comes back when it is on).
3. Card **Messages**:
   - **Private chats** ›, trailing value **On**, **No sound** or **Off**;
   - **Groups** ›, same;
   - **Channels** ›, same;
   - **Reactions**, switch, line "When someone reacts to your messages"
     (the existing row, moved here unchanged);
   - **Mentions and replies**, switch, line "Even in muted groups, when
     someone mentions you or replies to you".
4. Card **Calls**:
   - **Ring for calls**, switch, line "When this is off, calls show in Lakko
     without ringing.";
   - Android only: **Ringtone and vibration** ›, opens the system page of the
     calls channel.
5. Card **Message preview**, three selection rows (one checkmark, the
   Language list pattern):
   - **Name and message**
   - **Name only**
   - **Nothing**
   and under the card: "Applies to message notifications on this device,
   including the lock screen. Calls always show who is calling."
6. Desktop only, last card as today: **Keep running when the window is
   closed**, **Open Lakko when I sign in to this computer**
   (desktop.md 3.1).

### 2.1 A kind's page (Private chats, Groups, Channels)

Opened from the row, with the back control "‹ Notifications" (settings.md
section 7 rule). Title is the kind's name.

- **Show notifications**, switch.
- iOS, web, desktop: **Sound**, switch, disabled while Show notifications is
  off. Web only, line under it: "Some browsers play no sound for
  notifications."
- Android: **Sound and vibration** ›, line "Set in your phone's settings",
  opens the system page of that kind's channel.
- A line at the end: "Muted chats stay silent. Mute a chat from its info."
  (Groups: "Muted groups stay silent…", Channels: "Muted channels stay
  silent…"; one key with the kind's noun is not used, because the sentence
  does not translate as a template in every language.)

The row's trailing value on the Notifications page: **Off** when Show is
off; **No sound** when Show is on and Sound is off (iOS, web, desktop) or the
system channel has no sound (Android, where it can be read); **On** otherwise.

### 2.2 What each switch does

| Switch off | Effect on this device |
|---|---|
| Notifications | Nothing from Lakko is shown, played or rung while Lakko is not in front. Push subscriptions removed (section 5.3). Inside an open Lakko, a call is offered on the quiet surfaces of a muted conversation (calls.md 2.1.1); messages appear in the list as always. |
| Private chats | No notification for a one-to-one message, nor for a contact request. |
| Groups | No notification for a group message, nor for a request to join a group the person administers. A mention or reply still notifies while Mentions and replies is on. |
| Channels | No notification for a channel post (channel-notifications.md rules still decide which posts are new). |
| Reactions | No notification for a reaction to the person's message (as today). |
| Mentions and replies | A mention or reply follows its group's switch and mute like any other message. |
| Ring for calls | Every call is offered as a muted conversation's call is (calls.md 2.1.1): no sound, no vibration, no screen that takes over; offered inside the app; recorded, and missed when unanswered. |

A **Sound** switch off (or a silent Android channel) shows the notification
without sound or vibration.

### 2.3 Not switchable

- **"A device was added to your account"** (identity-recovery.md 17.5) is a
  security notice and is shown whatever these switches say, as long as the
  system allows Lakko to notify. It does not ring and is not affected by the
  preview choice beyond what it already shows (no message content).
- The app icon's unread badge follows the system's badge setting, not these
  switches. With the whole-device switch off, no wake arrives, so the badge
  updates the next time Lakko runs.

## 3. Message preview

| Choice | Message (one-to-one) | Message (group) | Reaction | Channel post |
|---|---|---|---|---|
| Name and message | title: person; body: text (or the attachment word); picture where it has one | title: group; body "Sender: text" | "{name} reacted ❤️ to your message" | title: channel; body: post |
| Name only | title: person; body "New message" | title: group; body "{sender} sent a message" | "{name} reacted to your message" | title: channel; body "New post" |
| Nothing | title "Lakko"; body "New message" | same | "New reaction" | "New post" with title "Lakko" |

- No picture (ADR-0047 micro thumbnail) except with Name and message.
- **Nothing** groups every notification of the device in one stack (iOS
  thread, Android group, one web tag, one desktop tag), so the number of
  stacks does not say how many people wrote. The other two choices keep the
  per-conversation grouping of today.
- **Calls are outside the preview choice** (decided 2026-12-04). Whatever
  is chosen, an incoming call shows the caller's name and Voice call / Video
  call, on CallKit, the Android full-screen call, the web and desktop call
  notifications and in the app, exactly as today: a person must be able to
  decide whether to answer without unlocking. A missed call's notice follows
  the same rule.
- The system's own lock-screen hiding (iOS Show Previews, Android "hide
  sensitive content") still applies on top of this choice.
- The decision does not depend on the background read succeeding: when the
  read could not decrypt anything, the generic "New message" is shown, as
  today, which never says more than any choice allows.

## 4. States

- **System notifications off for Lakko.** The "Turn on notifications" row
  (existing keys) above everything, on every client:
  - Android: as today, opens the app's system notification page;
  - iOS: when `UNUserNotificationCenter` reports denied, opens the app's page
    in Settings; when never asked, the row asks;
  - web: permission `default`: the row asks the browser; `denied`: the line
    reads "Notifications are blocked for Lakko in this browser. Allow them in
    the site settings, then come back." with no button (no browser lets a page
    open its own site settings);
  - desktop: when the host reports the system has Lakko's notifications off,
    the row opens the system's notification settings where the OS has a link
    (macOS, Windows); Linux shows the line only.
  The switches below stay usable: they apply as soon as the system allows.
- **Android, one kind's channel blocked in the system.** That kind's row
  reads **Off** with the line "Turned off in your phone's settings." and its
  page shows the same line and **Open settings** (the channel's page). The
  in-app switch keeps its value; nothing is shown until both allow it.
- **Whole-device switch off.** As section 2, item 2.
- **Whole-device switch turned on again.** The switch flips at once; the
  push subscriptions are re-made in the background (section 5.3). No error is
  shown for a subscription that fails: the existing retry of push
  subscriptions owns it.
- **Settings could not be read** (a broken store on a background path): the
  defaults apply, except the preview, which reads as **Nothing** (section
  7.3). A background path never shows more than the person chose because a
  file did not open, and never swallows a notification for the same reason.

## 5. How each platform enforces it

The rule of section 7 is asked with the same facts on every path. "Not shown"
means: nothing posted where the platform allows that, otherwise the quietest
thing it allows.

### 5.1 iOS

- **Notification extension** (`apps/ios/LakkoNotificationService`): reads the
  stored settings from the App Group defaults (mirrored by the app on every
  change, like the Reactions switch today), the conversation's mute flag (its
  existing mirror), and asks the rule for every message, reaction and post it
  would preview. Show: title, body and picture by the preview level; `sound`
  set or `nil` by the rule; thread by the preview level (section 3).
- **An alert push cannot be dropped** by the extension without Apple's
  notification-filtering entitlement
  (`com.apple.developer.usernotifications.filtering`), which Lakko does not
  hold (the extension's own comments say so). Until it is granted, "not
  shown" is delivered as today's quiet notification: no sound, `.passive`
  (no banner, no lit screen, no Focus break-through), the generic line, marked
  so the app removes it the next time it runs. It still sits in Notification
  Center until then.
- **Both cases are supported by the code** (decided 2026-12-04: Lakko applies
  for the entitlement, section 10). Whether the build holds it is a build
  fact, not a runtime guess: when the signed extension carries the
  entitlement, its Info.plist carries `LakkoNotificationFiltering = YES` (set
  by the same build configuration that adds the entitlement), and a "not
  shown" is delivered as empty content, which drops it. Without the key, the
  quiet `.passive` delivery above. The rule is the same in both; only the
  last step differs. The same applies to the wakes the extension already
  cannot drop today: this device's own messages, service traffic, and a wake
  for a subscription of an account no longer signed in on the device.
- **Calls**: the VoIP path (`IncomingCallWake`) and the extension's fallback
  ring ask the call rule (section 7.2) instead of the bare mute flag; Ring
  for calls off reads like a muted conversation. The caller's name is shown
  whatever the preview choice (section 3).
- **App open** (`PushAppDelegate.willPresent`): the rule with the facts
  "app on screen" and "this conversation on screen": nothing for the open
  conversation; a banner without sound for another.
- The extension's hand copy of the ring rule (`nseRingVerdict`) is retired:
  the rule is exported on the extension surface (section 7.4).

### 5.2 Android

- **Channels, one per kind** (all created at first use, names in the
  interface language): Private chats, Groups, Channels, Reactions, plus the
  existing Calls, ongoing call and new-device channels. The single
  `lakko-messages-v1` is deleted (no production data, no migration). Default
  importance: high for the three message kinds, default (no heads-up) for
  Reactions, Reactions without sound (section 8).
- **Messaging service** (`LakkoMessagingService` + `PushPreviewDecrypt`):
  asks the rule; Show posts to the kind's channel with the preview level;
  "not shown" posts nothing (Android allows it). A Show with `sound = false`
  (the app on screen) uses `setSilent(true)`.
- **Calls**: `IncomingCallRinger` asks the call rule; Ring for calls off is a
  muted conversation's call. The caller's name is shown whatever the preview
  choice.
- **Channel blocked**: read with
  `NotificationManager.getNotificationChannel(id).importance`; shown as in
  section 4.

### 5.3 Whole device off: stop the wakes

When **Notifications** is turned off, the device removes every push
subscription it holds (`POST /push/unsubscribe` per subscription id, as a
group removal does today) and keeps its routing secrets and routes locally;
turning it on again re-subscribes every group (each subscription spends one
`push-register` token, as today). On iOS the VoIP registration is kept but
no subscription seals its token, so no call wake reaches it either.

Why stop the wakes instead of dropping them on arrival:
- **privacy**: Apple, Google or the browser's push service stop seeing when
  this device is woken, which tells them when its owner's groups are active;
- **battery**: no background decrypt of messages that will not be shown;
- **iOS**: without the filtering entitlement a dropped alert push still
  leaves a line in Notification Center (5.1).

Why only for the whole device, not per kind: a wake does not say whether it
is a message in a muted conversation, a group or a call until it is
decrypted on the device, and teaching push-gw to filter by kind would tell
the server the setting. So a device with some kinds off still receives every
wake of its groups and decides on the device.

Cost stated: with the switch off, a message reaches this device only when
Lakko runs; turning it back on can take a while on a device in very many
groups while the tokens to re-subscribe refill.

### 5.4 Web

- **Service worker** (`public/sw.js` + `sw-push-decrypt.js`): reads the
  stored settings from the same cached blob it reads the notification words
  from today (the page writes both); asks the rule for each preview; Show
  passes `silent: !sound` and the preview level; "not shown" posts nothing
  (the existing path for this device's own messages: a browser may then show
  its own "updated in the background" notice, which names no account and
  carries no content). The muted read it already does for calls is used for
  messages too.
- **Calls**: the call notification asks the call rule; Ring for calls off
  takes the existing silent-call path (`callSilentNotification`).
- **Open tab**: as today, a visible tab running the conversation shows
  nothing; another conversation gets the notification without sound.
- **Whole device off**: the push subscription is removed as in 5.3; the
  browser's permission is left as it is.

### 5.5 Desktop

- The page decides (`platform/desktop-notifications.ts`, the channel and
  join-request notifiers): the rule replaces the inline `muted` check and
  adds the kind switches, mentions, preview and the open-conversation rule.
- The host (`src-tauri/src/notify.rs`) gains a `sound` field on the request
  and asks the system for the default sound only when it is true; it decides
  nothing else.
- The desktop has no push subscription, so the whole-device switch only
  stops the notifications.

## 6. Exceptions and their order

The rule applies these in order (the first that answers wins):

1. The whole-device switch is off: not shown (calls: offered quietly in an
   open app).
2. The conversation is open and on screen: not shown (today's rule on every
   client).
3. A group message that mentions the person (`@username`, by
   `lakko_feed::mentions_username`) or replies to a message of theirs, with
   Mentions and replies on: shown, whatever the group's switch and mute say.
4. The conversation is muted: not shown. Calls follow calls.md 2.1.1.
5. The kind's switch is off: not shown. Calls: offered quietly.
6. Otherwise shown; sound by the kind's Sound, never while Lakko is on
   screen.

Rules that already decide before this one and are unchanged: a blocked
person never notifies (ADR-0099 section 6), this account's own messages and
other devices' never notify, a channel post is new only by
channel-notifications.md section 2, a deleted message withdraws its
notification.

### 6.1 The mute defect

Rule 4 closes the defect of section 0: the three background paths read the
mute flag for every message, reaction and post, not only for calls. The
existing reads already fail toward ringing for a call (calls.md 2.1, "when
mute cannot be read, ring"); for a message the same direction applies: an
unreadable mute flag shows the notification.

### 6.2 Calls and the switches together

| Conversation | Ring for calls | Whole device | Result |
|---|---|---|---|
| not muted | on | on | rings (calls.md 2.1) |
| muted | on | on | offered quietly (2.1.1) |
| any | off | on | offered quietly |
| any | any | off | outside the app nothing; inside an open app offered quietly; missed when unanswered |

Do Not Disturb and Focus stay the system's: Lakko does not ask to break
through them for messages; calls keep today's platform behaviour.

## 7. The shared rule and the stored settings

### 7.1 Where it lives

A new crate with no dependencies, `lakko-notify-rules`, so the iOS
notification extension can link it without the interface-language tables
that `lakko-ui-rules` carries. It holds this rule and the call ring rule,
moved from `lakko_ui_rules::ring` (re-exported from `lakko-ui-rules`, so the
existing FFI names `ringDecision` / `callRingWindowMs` stay).

### 7.2 The rule

```
enum NotifyKind { PrivateMessage, GroupMessage, ChannelPost, Reaction,
                  ContactRequest, JoinRequest }
enum OnScreen { Closed, AppOpen, ConversationOpen }
struct NotifyFacts { kind, muted: bool, addressed_to_me: bool, on_screen }
enum PreviewLevel { Full, NameOnly, Hidden }
enum NotificationDecision { Show { preview: PreviewLevel, sound: bool }, NotShown }

fn notification_decision(facts, settings) -> NotificationDecision
fn call_ring_decision(muted, settings, offer_age_ms) -> RingDecision
    // muted || !ring_for_calls || !enabled reads as muted; window as today
fn push_subscriptions_wanted(settings) -> bool   // = enabled
```

`addressed_to_me` is the client's fact: the message's text mentions the
person's canonical username, or its `reply_to` names a message this account
wrote (the client reads its own message log; the background paths can read
it today). It is false for anything but a group message. A contact request
has no conversation and is never muted; a join request follows its group's
mute and the Groups switch.

### 7.3 Stored settings

Device-local, canonical, four bytes:

`version(1) = 1 ‖ flags(2, big-endian) ‖ preview(1)`

Flag bits: 0 whole device, 1 private show, 2 private sound, 3 groups show,
4 groups sound, 5 channels show, 6 channels sound, 7 reactions show,
8 reactions sound, 9 mentions and replies, 10 ring for calls; 11 to 15 must
be zero. Preview: 0 Name and message, 1 Name only, 2 Nothing.

`encode_notification_settings`, `decode_notification_settings` (exact
length, known version, no unknown bit or value), and two fallbacks:
`notification_settings_or_default(None)` (never set: the defaults) and
`notification_settings_unreadable()` (a store that exists but cannot be
read: the defaults with preview Nothing). Same shape as the auto-download
settings (`lakko_ui_rules::auto_download`). Android sound bits are stored
and ignored on Android (the channel decides). The old Reactions keys of the
three clients are dropped; nothing is migrated (no production data).

Where it is stored: web `localStorage` key `lakko.notify.settings`
(base64url) plus the service worker's cached blob; iOS App Group defaults key
`lakko.notify.settings` (data); Android `SharedPreferences` `lakko-notify`,
key `settings` (base64).

### 7.4 FFI

UniFFI and wasm: a `NotificationSettings` record / class (fields as above),
the encode / decode / fallbacks, `notificationDecision`, `callRingDecision`,
`pushSubscriptionsWanted`. The iOS extension surface
(`lakko-ffi-extension`): decode, fallbacks, `notificationDecision`,
`callRingDecision`, and `mentionsUsername` (from
`lakko-feed`; the crate count it adds to the extension is to be measured
before it is added).

Tests: the rule's order (section 6) as a table, a proptest that whole-device
off is never Show, that Show never carries a preview richer than the stored
one, that a decoded form re-encodes byte for byte; fuzz target
`notification_settings_decode`; a module spec `notify.sc.md`.

## 8. Defaults (all chosen, not measured)

| Setting | Default |
|---|---|
| Notifications (whole device) | on |
| Private chats | on, sound |
| Groups | on, sound |
| Channels | on, sound (channel-notifications.md: posts notify by default) |
| Reactions | on, no sound |
| Mentions and replies | on |
| Ring for calls | on |
| Message preview | Name and message (today's behaviour) |
| While Lakko is open | notification for another conversation, no sound; nothing for the open one (fixed, no switch) |

## 9. Catalog keys (proposed)

| Key | English | Comment |
|---|---|---|
| `settings.notifications.device` | Notifications | Whole-device switch in Settings > Notifications. |
| `settings.notifications.device_sub` | On this device. Your other devices keep their own. | Line under the whole-device switch while it is on. |
| `settings.notifications.device_sub_off` | This device stays quiet. Messages and calls still arrive in Lakko. | Line under the whole-device switch while it is off. |
| `settings.notifications.messages` | Messages | Card title in Settings > Notifications. |
| `settings.notifications.private` | Private chats | Row and page title: one-to-one chat notifications. |
| `settings.notifications.groups` | Groups | Row and page title: group notifications. |
| `settings.notifications.channels` | Channels | Row and page title: channel post notifications. |
| `settings.notifications.value.no_sound` | No sound | Trailing value of a kind's row: shown without sound. |
| `settings.notifications.mentions` | Mentions and replies | Switch in Settings > Notifications. |
| `settings.notifications.mentions_sub` | Even in muted groups, when someone mentions you or replies to you | Line under Mentions and replies. |
| `settings.notifications.calls` | Calls | Card title in Settings > Notifications. |
| `settings.notifications.ring` | Ring for calls | Switch: whether calls ring on this device. |
| `settings.notifications.ring_sub` | When this is off, calls show in Lakko without ringing. | Line under Ring for calls. |
| `settings.notifications.ringtone` | Ringtone and vibration | Android row opening the system page of the calls channel. |
| `settings.notifications.preview` | Message preview | Card title. |
| `settings.notifications.preview.full` | Name and message | Preview choice. |
| `settings.notifications.preview.name` | Name only | Preview choice. |
| `settings.notifications.preview.none` | Nothing | Preview choice: no name and no text. |
| `settings.notifications.preview.note` | Applies to message notifications on this device, including the lock screen. Calls always show who is calling. | Line under the preview choices. |
| `settings.notifications.kind.show` | Show notifications | Switch on a kind's page. |
| `settings.notifications.kind.sound` | Sound | Switch on a kind's page (iOS, web, desktop). |
| `settings.notifications.kind.sound_browser` | Some browsers play no sound for notifications. | Web only, line under Sound. |
| `settings.notifications.kind.sound_system` | Sound and vibration | Android row on a kind's page; opens the system channel page. |
| `settings.notifications.kind.sound_system_sub` | Set in your phone's settings | Line under Sound and vibration (Android). |
| `settings.notifications.kind.blocked` | Turned off in your phone's settings. | Android: the kind's channel is blocked in the system. |
| `settings.notifications.kind.open_system` | Open settings | Android: opens the blocked channel's system page. |
| `settings.notifications.kind.muted_private` | Muted chats stay silent. Mute a chat from its info. | Last line of the Private chats page. |
| `settings.notifications.kind.muted_groups` | Muted groups stay silent. Mute a group from its info. | Last line of the Groups page. |
| `settings.notifications.kind.muted_channels` | Muted channels stay silent. Mute a channel from its info. | Last line of the Channels page. |
| `settings.notifications.off.body_browser` | Notifications are blocked for Lakko in this browser. Allow them in the site settings, then come back. | Web, permission denied. |
| `notification.preview.group_name_only` | {sender} sent a message | Group notification body with preview Name only. |
| `notification.reaction.name_only` | {name} reacted to your message | Reaction notification body with preview Name only. |
| `notification.reaction.hidden` | New reaction | Reaction notification body with preview Nothing. |
| `notification.post.new` | New post | Channel post notification body with preview Name only or Nothing. |
| `notification.channel.private` | Private chats | Android notification channel name. |
| `notification.channel.groups` | Groups | Android notification channel name. |
| `notification.channel.channels` | Channels | Android notification channel name. |
| `notification.channel.reactions` | Reactions | Android notification channel name. |

Existing keys reused: `settings.notifications.reactions` / `_sub`,
`settings.notifications.off.*`, `notification.message.new`, the incoming
call word, `common.on` / `common.off`. Removed with the single Android
channel: `notification.channel.messages` / `_desc`.

## 10. Decided (maintainer, 2026-12-04)

1. **Mentions and replies break through a muted group**, behind the
   **Mentions and replies** switch, on by default (section 6, rule 3).
2. **Lakko applies to Apple for the notification-filtering entitlement**
   (`com.apple.developer.usernotifications.filtering`). The code supports
   both cases, with and without it (section 5.1).
3. **Preview "Nothing" does not hide the caller's name** on an incoming
   call. The preview choice covers message notifications only; calls show
   who is calling as today (section 3).

## 11. Not in this spec

Per-conversation sound or notification exceptions beyond mute, custom
sounds, quiet hours inside Lakko (the system's Focus / Do Not Disturb covers
it), reply from the notification, and comment notifications in channels.
