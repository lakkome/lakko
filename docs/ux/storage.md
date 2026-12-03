<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- SPDX-FileCopyrightText: 2026 Lakko Contributors -->

# UX spec: what Lakko keeps on this device

Owner: [ADR-0064](../adr/0064-conversation-backup-and-device-re-entry.md)
(saved history) and [ADR-0065](../adr/0065-attachment-lifetime-and-access.md)
(how long files are kept). Status: proposed 2026-12-03, after the
maintainer's decision of that day to finish ADR-0064 and to keep an active
person's phone from filling up; its three open choices were decided the same
day (section 12). Nothing in this spec is built. Applies to web,
the desktop app, iOS and Android identically.

Companion specs: [`conversation-backup.md`](conversation-backup.md) (a new or
restored device), [`saved-messages-and-file-lifetime.md`](saved-messages-and-file-lifetime.md)
(Save, the year-long file rule, the "no longer available" state),
[`media-messages.md`](media-messages.md) section 10 (what loads by itself),
[`settings.md`](settings.md) (where the Storage page sits).

## 1. User goal and entry points

"Lakko should not fill my phone, and I should not lose my chats."

Two promises, one model:

- **Every chat is saved, encrypted, and only the person's own devices or
  recovery phrase open it.** This is the saved history of ADR-0064. It is
  always on; there is no setting.
- **The device keeps what is recent and what was opened lately.** Older
  messages come back from the saved history when the person scrolls up;
  photos, videos and files come back from Lakko's server when they are
  opened again, for as long as the server still has them.

Entry points: scrolling up in any conversation (section 3); opening a photo,
video, voice message, video note or file (section 5); Settings > Media >
Storage (section 6). The person does nothing to make saving happen.

## 2. The one model

| What | On this device | Comes back from |
|---|---|---|
| Recent messages of a chat | always (section 3.1) | - |
| Older messages of a chat | while being read, then let go | the saved history (section 3.2) |
| Photos, videos, voice and video messages, files, GIFs, thumbnails | a cache with a size limit (section 5.2) | Lakko's server, while the file is still there |
| Profile, group and channel photos | the existing 64 MiB photo store, as today | Lakko's server |
| Keys, contacts, settings, unsent messages and their files | always, never cleared by this spec | - |

Nothing in the conversation list, on a row or in a chat says which part is
local. A message looks the same whether it was kept on the device or brought
back from the saved history.

## 3. Messages

### 3.1 What the device keeps

For every conversation the device keeps the **newest 1,000 messages**
(chosen, not measured). Older rows are let go once the saved history holds
them. Never let go, whatever their age:

- a message the saved history does not hold yet (section 4);
- a message waiting to be sent, held, or failed with Retry;
- a message pinned in the conversation, for everyone or for me (the pinned
  bar draws it);
- anything in a conversation whose history cannot be saved at all (the
  account's saved history for it is full, section 4.3).

Letting go of a row changes nothing the person sees: the unread count, the
unread boundary and the list preview stay right (section 8 says what the
device must keep to draw them).

Older messages a person scrolled back to are kept while the conversation is
open and let go again at the next tidy-up (when the app goes to the
background or starts).

### 3.2 Scrolling up

Scrolling past the oldest message the device holds loads the next step of
earlier messages from the saved history, newest step first. One quiet row at
the top of the timeline stands for the step that is on its way. States of
that row, and nothing else on screen:

| State | Row | Action |
|---|---|---|
| Loading | spinner + "Loading earlier messages" | none |
| Offline | "Earlier messages will load when you're online." | none; loads by itself when the connection returns |
| Failed | "Earlier messages could not be loaded." | **Try again** |
| A step could not be read (damaged or missing in the saved history) | the existing gap line "Some messages are not available." (ADR-0091) in its place, and loading continues with the next step | none |
| Nothing older | no row; the timeline begins | - |

No counter, no percentage, no progress bar (as
[`conversation-backup.md`](conversation-backup.md) 2.1). The rows of a step
appear together; the scroll position stays on the message the person was
reading.

### 3.3 Jumping to an older message

Tapping a reply quote, a pinned message, a Saved row, a search result (when
message search exists) or a forward's origin opens the conversation at that
message; so does opening a conversation whose first unread message is older
than the rows held. When the device does not hold it, the conversation opens at its
newest messages with the loading row of 3.2 at the top while the step that
holds the message is fetched, then scrolls to it and highlights it as a jump
already does. Offline and failed are the 3.2 states; the person stays where
the conversation opened.

### 3.4 Search

Message search does not exist yet ([`navigation.md`](navigation.md) 7). When
it is built it searches what this device holds; it does not fetch the saved
history to search it. The search screen will say so in one line ("Searches
messages on this device."). Recorded here so the keep window of 3.1 is chosen
with that in mind; the chat list's local filter is unaffected.

### 3.5 Edits, deletions and reactions to older messages

Someone may edit, delete or react to a message this device has let go. The
change is applied to the saved history (and to the row when the step holding
it is next read), so a scrolled-back message always shows its latest state. A
message deleted for everyone is removed from the saved history as it is from
the device. Nothing is shown about this.

### 3.6 Channels

A channel the person subscribes to follows the same rules: the newest 1,000
posts on the device, older posts from the channel's saved history. A post
older than the channel service keeps (30 days) is still readable from the
saved history once a device of the account saved it.

## 4. Saving

### 4.1 When

Any device of the account saves a conversation that changed, in batches,
never message by message (ADR-0064 section 2):

- every 10 minutes while the app is open (chosen, not measured);
- when the app goes to the background;
- before a tidy-up lets rows go (section 3.1);
- when the device adds another device (ADR-0064 section 3).

The device spreads the conversations of one batch over a minute or so rather
than sending them at once (ADR-0064 section 1). A device that has just signed
in reads a conversation's saved history before it writes to it.

### 4.2 Failure

A save that fails is tried again at the next batch; nothing is lost, because
rows are let go only after the saved history holds them. The person sees
nothing in the chat list or in a chat.

One line on the Storage page (section 6), muted, only while some
conversation has had a message unsaved for more than 24 hours (chosen):

> Some recent messages are not saved yet. Lakko keeps trying.

It goes by itself once they are saved. It says nothing about why and offers
no button: there is nothing the person can do but stay online.

### 4.3 A conversation whose saved history is full

The saved history of one conversation has a size limit on the server. When a
conversation reaches it, its newer messages stay on the device (3.1) and the
line of 4.2 shows. This is expected to be rare and is a server limit to
raise, not a state for the person (section 8, "Server").

### 4.4 A new device

Unchanged from [`conversation-backup.md`](conversation-backup.md): the list
fills from the saved history, most recently active first; each conversation
holds its newest messages and loads older ones by section 3.2. A new device
does not fetch whole histories up front.

## 5. Photos, videos and files

### 5.1 What downloads by itself

Decided 2026-12-03 (maintainer): a setting, by kind and by network, as
Telegram has. It replaces the fixed rule of
[`media-messages.md`](media-messages.md) section 10 ("photos load
automatically, videos only on tap"), which gets a dated note pointing here.

**When.** "Automatic" means: when the message's bubble comes on screen in an
open conversation (or in the Feed). Nothing downloads in the background, in a
notification, or for a conversation that is not on screen, as before. So the
cache still grows only with what the person scrolled past.

**Always, whatever the setting:** thumbnails (a photo's, a video's poster, a
video message's poster, a GIF's still) and profile, group and channel photos.
They are what draws the bubble at its size; without them a chat is a column
of grey boxes.

#### 5.1.1 Kinds

Five, the same as the Storage page's kinds:

| Kind | What it covers | Size limit |
|---|---|---|
| Photos | photos and photo albums | none |
| Videos | videos | "Up to" a size |
| Voice and video messages | voice messages and round video messages | none |
| Files | everything shown as a file chip | "Up to" a size |
| GIFs | GIFs from the picker or as files with the GIF kind | none |

"Up to" choices: 1 MB, 5 MB, 15 MB, Any size (the largest file Lakko sends
is 50 MB). A video or file above the chosen size waits for a tap.

#### 5.1.2 Networks

Three settings pages, one per network, each with the five kinds:

- **On Wi-Fi**: a network the system does not call expensive or metered
  (Wi-Fi, a cable).
- **On mobile data**: cellular, a personal hotspot, or any network the
  system calls expensive or metered.
- **When roaming**: shown only where the platform tells roaming apart
  (Android; see the table). Elsewhere roaming counts as mobile data.

What each platform can tell, and what the rule is given. Each API is to be
confirmed in the build; where a platform does not tell, the fallback column
decides:

| Platform | Wi-Fi vs mobile | Roaming | Low data | Nothing known |
|---|---|---|---|---|
| iOS / iPadOS | `NWPathMonitor`: `isExpensive` (cellular, hotspot) | not offered to apps; never "roaming" | `isConstrained` (Low Data Mode) | mobile data |
| Android | `ConnectivityManager` network capabilities: not metered vs metered, cellular transport | cellular without the not-roaming capability | Data Saver on for Lakko (`getRestrictBackgroundStatus` enabled) | mobile data |
| Web in a phone or tablet browser | `navigator.connection.type` where present (Chromium on Android) | no | `navigator.connection.saveData` | mobile data |
| Web in a computer browser | `navigator.connection.type` where present; most computer browsers have none | no | `saveData` where present | Wi-Fi |
| Desktop app | the host asks the operating system where it can (macOS `NWPathMonitor` `isExpensive` / `isConstrained`; Windows connection cost "metered"; Linux the network manager's "metered") | no | as in the previous column | Wi-Fi |

"Phone or tablet" vs "computer" for web is the same test the web client
already uses to tell a phone browser apart (ADR-0100).

**Low Data Mode and Data Saver.** When the system says the person wants to
save data (iOS Low Data Mode, Android Data Saver for Lakko, a browser's
Save-Data), only the always-kinds above load by themselves, whatever the
three pages say. The person can still tap anything. Nothing in Lakko's
settings mentions the system mode; it simply takes precedence. Lakko adds no
low-data switch of its own.

**The network changes.** The rule is asked again when a bubble comes on
screen. A download that started on Wi-Fi finishes after a switch to mobile
data; nothing is started again because of a switch.

#### 5.1.3 Defaults (chosen, not measured; modelled on Telegram's, not copied)

| Kind | On Wi-Fi | On mobile data | When roaming |
|---|---|---|---|
| Photos | on | on | off |
| Videos | on, up to 15 MB | on, up to 1 MB | off |
| Voice and video messages | on | on | off |
| Files | on, up to 5 MB | off | off |
| GIFs | on | on | off |

When a kind is switched on with no size chosen before, its "Up to" starts at
5 MB.

#### 5.1.4 A file that did not load by itself

No new error state. The bubble has its final size from the start (as today),
draws its thumbnail, and shows a download control with the size:

| Kind | Before the tap | Tap |
|---|---|---|
| Photo | thumbnail, lightly blurred, a round download button in the centre, the size under it ("1.2 MB") | downloads with a progress ring on the button; tapping the ring cancels |
| Video | poster with the play button and the size (as today) | downloads with the ring, then opens the player |
| Voice message | the bubble with its waveform and duration; the play button shows a download glyph and the size | downloads, then plays |
| Video message | the round poster with a download glyph and the duration | downloads, then plays |
| File | the file chip with its name, size and a download glyph | downloads, then opens as today |
| GIF | the still with a "GIF" badge and a download glyph | downloads and plays |

Once downloaded it is an ordinary cached file (5.2). Failure is the existing
"Couldn't load ..." with tap to retry; a file the server no longer has is the
"no longer available" state (5.3). Autoplay video notes plays a video
message by itself only when Voice and video messages loads by itself on the
current network; otherwise it shows the poster as in the table.

#### 5.1.5 Where the setting is

Settings > Media, a card **Automatic download** directly under the Storage
row (6.1): rows "On Wi-Fi", "On mobile data" and, on Android, "When
roaming", each with a short summary on the end side naming what is on
("Photos, Videos, Voice, Files, GIFs"; "Nothing" when all five are off). Each
row opens a page (‹ Media) with:

- one switch per kind, in the order of 5.1.1;
- under Videos and under Files, when the switch is on, a `LakkoPicker`
  "Up to" with the choices of 5.1.1;
- a line under the page title: "Lakko downloads these when they come on
  screen. Thumbnails always load."

Under the card, on iOS when Low Data Mode is on, on Android when Data Saver
is on, and on web when Save-Data is on, one muted line: "Your device is
saving data, so only thumbnails load by themselves." It is not shown
otherwise.

The setting is this device's, like the theme and the cache size: not carried
to the account's other devices.

### 5.2 The cache

Everything downloaded or sent from this device is kept in one cache, sealed
on the device like the messages are. It has a **maximum size**, chosen by the
person on the Storage page (section 6.3). When it is full, the files opened
longest ago are removed first; files of the person's **Saved** messages are
removed only after every other file. A file being shown or played is never
removed while it is on screen.

What counts as "opened": shown in a bubble (a photo, a thumbnail, a GIF),
played, or opened in the viewer or with Save.

What is never in the cache and never removed by it: a file of a message not
sent yet (the composer's unsent files), the chat background photo, call
background photos, translation language packs (web and desktop; listed with
their own Remove in Settings > Language).

### 5.3 A removed file opened again

It loads as any file that is not on the device: the thumbnail first when the
message has one, then the file, with the existing loading states. When the
server no longer has it, the bubble shows the existing state of
[`saved-messages-and-file-lifetime.md`](saved-messages-and-file-lifetime.md)
4.1 ("This file is no longer available."). The cache never makes a file show
as gone while the server still has it.

### 5.4 Opening from the cache keeps the file on the server

The server deletes a file nobody opened for a year (ADR-0065). Before this
spec every view was a download and so counted; with a cache, a photo can be
viewed for months without touching the server. So a file shown or played
from the cache counts as opened: the device tells the server, in its regular
keep batch (ADR-0065 section 3), at most once every 30 days per file
(chosen). The person sees nothing. "Files nobody opens for a year are
removed" stays true as the person reads it.

### 5.5 When a message or a chat goes

- A message deleted for everyone: its files leave the cache at once.
- A conversation deleted on this device, left, or ended: its files leave the
  cache.
- Forget this device, log out with wipe, delete account: the whole cache and
  every kept message go, as today.

## 6. Settings > Media > Storage

### 6.1 Where it is

Settings section 9, **Media**, gets a first row **Storage** with the total
on the end side ("1.4 GB") that opens the Storage page, then the Automatic
download card (5.1.5), then Autoplay video notes. The section's lede becomes "Downloads, playback and storage on this
device." The page has the back control of [`settings.md`](settings.md) 7
(‹ Media). (Dated note added to `settings.md` section 7 the same day.)

### 6.2 The page, top to bottom

Title **Storage**, lede "What Lakko keeps on this device."

1. **Usage card.**
   - A line in the card title style: "Lakko uses 1.4 GB on this device".
   - A bar split by kind in the kind's colour (decorative; the rows carry
     the numbers).
   - One row per kind, each with a colour dot, the kind and its size on the
     end side. Kinds, in this order, a kind with nothing in it left out:
     Photos, Videos, Voice and video messages, Files, GIFs, Chat history,
     Other.
     - Chat history: the messages kept on this device (section 3.1), with
       the line "Recent messages of each chat. Older ones load when you
       scroll up."
     - Other: profile, group and channel photos and saved translations.
   - Under the rows, a secondary button **Clear cache** (disabled when the
     cache is empty).
   - While sizes are being added up, each size shows a small spinner; the
     rows are there at once.

2. **Limit card.** Title "Maximum cache size", a `LakkoPicker` with
   500 MB, 1 GB, 2 GB, 5 GB, 10 GB, No limit (default 2 GB on phones and
   tablets, 5 GB in the desktop app and a browser; section 12), and the line "When the cache
   is full, the files opened longest ago are removed. They download again
   when you open them." Lowering the limit below what is held removes files
   at once by the rule of 5.2, with no confirmation (the person just chose
   it, and nothing is lost that the server cannot give back).

3. **By chat card.** Title "Chats". The conversations with the most cached
   files first: avatar, title, size on the end side; the ten largest, then
   **Show all**. A conversation with nothing cached is not listed. Tapping
   a row opens the dialog of 6.4.

4. **Web and the desktop app only: Translation languages.** One row with
   the packs' size on the end side, opening Settings > Language >
   Translation and transcription, where each pack has Remove. Not touched by
   Clear cache.

5. **Saved history note**, muted text under the cards: "Your chats are
   saved, encrypted, so they come back when you sign in on another device.
   Only your devices and your recovery phrase can open them." Under it, when
   it applies, the line of 4.2.

### 6.3 Clear cache

`LakkoDialog`: title "Clear cache?", body "Photos, videos and files
downloaded to this device are removed (1.2 GB). They download again when you
open them, while they are still available. Your messages stay." Actions
Cancel (ghost) and **Clear** (danger).

Clear removes: every file in the cache (5.2) including Saved messages'
files, the thumbnails, and older messages loaded from the saved history
beyond the keep window (3.1). It never removes: keys, contacts, settings,
the recent messages of 3.1, anything 3.1 never lets go, unsent messages and
their files, the chat and call backgrounds, translation language packs.

After Clear the sizes update in place; no toast.

### 6.4 Clearing one chat

`LakkoDialog`: title "Clear files of {chat}?", body "Photos, videos and files
of this chat downloaded to this device are removed ({size}). Messages stay."
Cancel and **Clear** (danger). The row leaves the list.

### 6.5 States

| State | What shows |
|---|---|
| Nothing cached | the usage card with Chat history (and Other) only; Clear cache disabled; no Chats card |
| Adding up | rows with spinners in place of sizes |
| A size could not be worked out | that row shows "-" ; the page works |
| Browser holds less than the limit | nothing special; the page shows what is held (a browser may clear its own storage) |

## 7. Controls and what each drives

| Control | Effect |
|---|---|
| Scrolling up past the oldest held message | fetches the next step from the saved history |
| **Try again** (3.2) | fetches that step again |
| Tapping a quote / pin / Saved row for an older message | fetches the step holding it, then jumps |
| Media > **Storage** | opens the Storage page (navigation only) |
| Maximum cache size | sets the limit on this device; removes files at once when lowered |
| **Clear cache** | removes the cache's files and older loaded messages (6.3) |
| A chat row on the Storage page | clears that chat's cached files (6.4) |
| Translation languages | navigation to Language > Translation |
| Automatic download > a network row | opens that network's page (navigation only) |
| A kind's switch on a network page | whether that kind loads by itself on that network, on this device |
| "Up to" (Videos, Files) | the largest file of that kind that loads by itself on that network |

All Storage and Automatic download controls are local to this device: none
is carried to the account's other devices, like the theme.

## 8. Data the UI needs

For the core, FFI and the clients. "Shared rule" means written once in Rust
(`lakko-ui-rules` or the owning crate) and called on both FFI surfaces, not
re-implemented per client.

### Messages on the device

- **Per-conversation storage of the local log.** Today each client keeps the
  whole account's messages in one sealed blob, read and rewritten in full on
  every change, and read in full by the iOS notification extension and the
  Android background decrypt on every wake. Trimming and paging need rows
  stored per conversation (at least), so a change rewrites one
  conversation and a wake reads one.
- **The keep rule (shared rule).** Given a conversation's held rows (id,
  pending/pinned flags), the saved-history watermark (below) and the keep
  count, which rows may be let go. One function, so every client lets go
  of the same rows.
- **A saved-history watermark per conversation**: the highest message id the
  saved history is known to hold together with every id below it, as
  confirmed by the last successful head or chunk write or read. Nothing above it is let go.
- **Counters that survive letting go**: the unread count above the read
  cursor and the preview of the newest message stay computable when rows
  are gone (the newest rows are always held, so the preview is; the unread
  count must be kept as a number or derived from ids, not from held rows).
- **Older-step paging (shared rule).** From a head's chunk table and tail,
  which chunk holds the next step older than a given message id, and which
  holds a given message id (for 3.3). Returns the chunk number and its
  version. Merging the step into the timeline uses `mergeVaultMessages`.
- **Pending ops for let-go rows.** An edit, delete or reaction that arrives
  for a row not held must be recorded on arrival (it cannot be decrypted
  again later) and applied to the saved history at the next batch and to
  the row when its step is read. The author gate (C-68) needs the original
  author key, which the saved row carries.
- **Step states** per conversation: loading / offline / failed / gap / done.
- **Unsaved age**: per conversation, the time of the oldest message not yet
  saved, for the line of 4.2.

### Saving

- A vault writer per client: the dirty-flag driver, the head and chunk
  layout (tail rolls into a chunk when it grows past a chosen size), the
  409 read-merge-write loop, the claim on first write, save-before-publish
  and save-on-apply of the re-entry material (ADR-0064 section 2), and the
  index vault. The codecs exist on both FFI surfaces; no client uses them
  for chats today.
- The pairing hand-over moved to the vault record (ADR-0064 section 3).

### Media cache

- **A cache index per device**: per entry the blob id, kind (photo, video,
  voice / video message, file, GIF, thumbnail), byte size, owning
  conversation ref, whether its message is Saved, last-opened time, and the
  last time it was reported to the server (5.4). Sizes by kind and by
  conversation are sums over this index, kept as running totals so the page
  opens at once.
- **The eviction rule (shared rule)**: given entries, the limit and the set
  on screen, which entries to remove (least recently opened first, Saved
  last, on-screen never).
- **The keep report (shared rule)**: which entries are due a report (opened
  from the cache, not reported for 30 days), batched into the existing keep
  tick (ADR-0065 section 3) and its read pass.
- Removal hooks: delete for everyone, conversation deleted / left / ended,
  Forget device.
- The cached bytes are plaintext media at rest, sealed under the device key
  on every client (as the message log and the photo store are; iOS with
  complete file protection). Today no client keeps attachment bytes past a
  session, so this is a change in what the device holds at rest; flagged for
  a `lakko-security` look before it ships.

### Automatic download

- **The rule (shared rule, `lakko-ui-rules`, both FFI surfaces):**
  `auto_download(kind, size_bytes, network, settings) -> bool`, with
  `kind` one of Photo, Video, VoiceOrVideoMessage, File, Gif, Thumbnail
  (Thumbnail always true); `network` the resolved state below; `settings` the
  three per-network profiles (per kind on/off, and the "Up to" bytes for
  Video and File, `None` = any size). True when the kind is on for the
  network and the size is within its limit; false for everything but
  Thumbnail when `low_data`. No client decides this itself.
- **Network resolution (shared rule):**
  `resolve_network(signals, form) -> NetworkState`, where `signals` is what
  the platform reported (unmetered / metered / cellular / roaming / unknown,
  plus a low-data flag) and `form` is Phone (phones and tablets, phone and
  tablet browsers) or Computer (the desktop app, computer browsers). Unknown
  on a Phone is mobile data, on a Computer Wi-Fi; roaming only when the
  platform reports it. Each client only gathers the platform signals.
- **Defaults (shared):** `default_auto_download_settings()` returns 5.1.3,
  so the defaults live in one place.
- **Summary (shared):** which kinds are on for a profile, for the row
  summary of 5.1.5 (the client turns kinds into its catalog words).
- The settings are stored on the device as each client stores its other
  per-device settings; an unreadable or missing value reads as the defaults.
- The media bubble needs per attachment: downloaded / not downloaded (with
  the size from the attachment's metadata) / downloading (progress) /
  failed / gone, so the 5.1.4 controls can be drawn.
- Desktop host: a route reporting the operating system's network cost
  (metered / constrained / unknown), polled or pushed on change.

### Server

- The per-vault limits (`services/storage/src/vault.rs`: 64 MiB, 256
  chunks, 240 writes an hour, all chosen) cap one conversation at about
  131,000 messages by chunk count (256 x 512). They need revisiting before
  history for large groups is saved, with a measurement of real row sizes.
- Vault objects live on the storage host's own disk even when files go to
  S3; a deployment sized for everyone's history needs that disk or the
  vault on the same backend as files.

### Export

- Export my data ([`settings.md`](settings.md) 9) includes the older
  messages of each exported chat from the saved history, so letting rows go
  does not shrink the export (dated note in `settings.md` 9.3).

## 9. Cross-platform shape

One model on web, the desktop app, iOS and Android: the same keep rule, the
same step row in the timeline, the same cache rule and the same Storage page,
from the same shared rules. Platform differences are the usual ones only:

- where the cache lives (web and desktop: the app's browser storage, which a
  browser may clear on its own; iOS: the app's own storage with complete file
  protection; Android: app-private storage, sealed);
- the Storage page is a pushed page on a phone and the content column on a
  wide screen (`settings.md` 7);
- size formatting uses each platform's byte formatter.

## 10. Strings (proposed keys)

New keys; catalogs are not edited in this change. Every key is plain copy
with no protocol names. Sizes are formatted by the platform.

| Key | Text |
|---|---|
| `settings.media.lede` (changed) | Downloads, playback and storage on this device. |
| `settings.media.storage.title` | Storage |
| `settings.storage.title` | Storage |
| `settings.storage.lede` | What Lakko keeps on this device. |
| `settings.storage.total` | Lakko uses {size} on this device |
| `settings.storage.kind.photos` | Photos |
| `settings.storage.kind.videos` | Videos |
| `settings.storage.kind.voice` | Voice and video messages |
| `settings.storage.kind.files` | Files |
| `settings.storage.kind.gifs` | GIFs |
| `settings.storage.kind.history` | Chat history |
| `settings.storage.kind.history.sub` | Recent messages of each chat. Older ones load when you scroll up. |
| `settings.storage.kind.other` | Other |
| `settings.storage.kind.other.sub` | Profile photos and saved translations. |
| `settings.storage.clear.button` | Clear cache |
| `settings.storage.clear.title` | Clear cache? |
| `settings.storage.clear.body` | Photos, videos and files downloaded to this device are removed ({size}). They download again when you open them, while they are still available. Your messages stay. |
| `settings.storage.clear.confirm` | Clear |
| `settings.storage.limit.title` | Maximum cache size |
| `settings.storage.limit.sub` | When the cache is full, the files opened longest ago are removed. They download again when you open them. |
| `settings.storage.limit.no_limit` | No limit |
| `settings.storage.chats.title` | Chats |
| `settings.storage.chats.show_all` | Show all |
| `settings.storage.chat.clear.title` | Clear files of {chat}? |
| `settings.storage.chat.clear.body` | Photos, videos and files of this chat downloaded to this device are removed ({size}). Messages stay. |
| `settings.storage.translation.title` | Translation languages |
| `settings.storage.saved_history` | Your chats are saved, encrypted, so they come back when you sign in on another device. Only your devices and your recovery phrase can open them. |
| `settings.storage.not_saved` | Some recent messages are not saved yet. Lakko keeps trying. |
| `settings.media.auto_download.title` | Automatic download |
| `settings.media.auto_download.wifi` | On Wi-Fi |
| `settings.media.auto_download.mobile` | On mobile data |
| `settings.media.auto_download.roaming` | When roaming |
| `settings.media.auto_download.summary.nothing` | Nothing |
| `settings.media.auto_download.summary.photos` | Photos |
| `settings.media.auto_download.summary.videos` | Videos |
| `settings.media.auto_download.summary.voice` | Voice |
| `settings.media.auto_download.summary.files` | Files |
| `settings.media.auto_download.summary.gifs` | GIFs |
| `settings.media.auto_download.page.lede` | Lakko downloads these when they come on screen. Thumbnails always load. |
| `settings.media.auto_download.kind.photos` | Photos |
| `settings.media.auto_download.kind.videos` | Videos |
| `settings.media.auto_download.kind.voice` | Voice and video messages |
| `settings.media.auto_download.kind.files` | Files |
| `settings.media.auto_download.kind.gifs` | GIFs |
| `settings.media.auto_download.up_to` | Up to |
| `settings.media.auto_download.up_to.any` | Any size |
| `settings.media.auto_download.saving_data` | Your device is saving data, so only thumbnails load by themselves. |
| `chat.media.download` | Download |
| `chat.media.download.cancel` | Cancel download |
| `chat.history.loading` | Loading earlier messages |
| `chat.history.offline` | Earlier messages will load when you're online. |
| `chat.history.failed` | Earlier messages could not be loaded. |

Reused: `common.try_again`, `common.cancel`, `chat.reentry.gap`,
`chat.attachment.gone.title` / `.body`. `chat.history.failed` is the same
sentence as [`conversation-backup.md`](conversation-backup.md) 2.5 and
replaces it there. `settings.storage.saved_history` and
`settings.storage.not_saved` are marked for native review. The summary words
of 5.1.5 are each a capitalised word joined with the platform's list
formatter ("Photos, Videos, Voice"), never built by changing case in code; sizes
inside "Up to" choices are platform-formatted. `chat.media.download` and
`chat.media.download.cancel` are the accessibility names of the download
control and of its progress ring; the size next to them is not a key.

## 11. Numbers, all chosen, not measured

| Number | Value | Where |
|---|---|---|
| Messages kept per conversation | 1,000 | 3.1 |
| Batch save interval in the foreground | 10 minutes | 4.1 |
| Unsaved age before the Storage line shows | 24 hours | 4.2 |
| Report a cache-opened file to the server at most every | 30 days | 5.4 |
| Cache size choices | 500 MB, 1 GB, 2 GB, 5 GB, 10 GB, No limit | 6.2 |
| Default cache size | 2 GB on phones and tablets, 5 GB in the desktop app and a browser (maintainer's) | 6.2 |
| Chats listed before Show all | 10 | 6.2 |
| Automatic download defaults | the table of 5.1.3 | 5.1.3 |
| "Up to" choices | 1 MB, 5 MB, 15 MB, Any size | 5.1.1 |
| "Up to" when first switched on | 5 MB | 5.1.3 |

To measure once built: the size of the local log at 1,000 messages per
conversation for a heavy account, the cache growth of a person in a few
busy groups over a week, the vault bytes per 1,000 messages.

## 12. Decided (maintainer, 2026-12-03)

1. **Default maximum cache size:** 2 GB on phones and tablets, 5 GB in the
   desktop app and a browser. "Phone or tablet" is the same split as
   5.1.2.
2. **Downloads on mobile data:** yes, a separate rule, as an automatic
   download setting by kind and network like Telegram's (section 5.1).
3. **"Keep all history on this device" switch:** no. The device keeps the
   newest messages of each conversation (3.1) and nothing else changes that.
