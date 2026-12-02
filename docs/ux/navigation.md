<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- SPDX-FileCopyrightText: 2026 Lakko Contributors -->

# Navigation: one conversation list, and Calls back

Date: 2026-09-23. Scope: web, iOS, Android. Supersedes the destination list in
[`client-redesign.md`](client-redesign.md) section "Navigation" and updates
section 4 of the design system. Section 9 (large windows on iOS and Android) added 2026-12-01.

**How to read this.** Everything below is a requirement for all three
clients. Where a platform genuinely has to differ, the difference is stated
inline, at the requirement it belongs to, marked **Per platform**. There is
no mapping table at the end and no per-client section: a spec whose body
describes one client and whose tail translates it makes that client's
accidents into everyone's contract.

What is BUILT, on which client, is not here - that is
[`PRODUCT-READINESS.md`](../PRODUCT-READINESS.md), whose job is to be honest
about the product rather than about the intent.

## 0. Why

Two things are wrong with the shipped navigation, and they have opposite
causes.

**Chats, Groups and Channels are three destinations for one activity.** A
person does not think "I will go to the Groups place"; they think of a
conversation and look for it. Splitting by container means the newest thing
that happened to you is in one of three lists and you have to remember which.
Every other messenger merged these years ago, and the reason is not fashion:
the list is sorted by *when*, and three lists cannot be.

**Calls was removed on a premise that no longer holds.**
[`client-redesign.md`](client-redesign.md) line 190 removed the destination
and moved call links into the Contacts "+" menu. The stated ground, recorded
at line 115, was that "Calls has no history, only a create-link panel" - so
the destination held nothing worth a tab. That was true of what existed. It
was never an argument that call history should not exist, and the design
system's own information architecture (`design-system.md` section 4) kept
**Calls: recent calls, "Create call link"** as destination 4
throughout. The two documents disagreed and the code followed the wrong one.

## 1. Destinations

Five, in this order, identical on the three clients:

1. **Chats** - every conversation: one-to-one, groups, channels. The home.
2. **Feed** - messages from groups and channel posts, ranked by rules the
   person picks or writes, plus channel suggestions. Specified in
   [`feed.md`](feed.md) (added 2026-09-28; this list read "Four" before).
3. **Contacts** - accepted contacts, incoming requests, add by username.
4. **Calls** - recent calls, newest first. Create a call link.
5. **Settings** - unchanged.

Gone as destinations: **Groups** and **Channels**. Both remain as *kinds* of
conversation inside Chats, and both keep their creation flows, reached from
the create menu in section 3.

The app opens on Chats. There is no home screen.

**Web: the address bar shows the origin only** (`https://lakko.me/`, on the
test stack `https://test.lakko.me/`), whatever screen is open. A chat or group
id, an invite secret or a notification parameter never appears in the address
bar, the browser's history list, a bookmark or a screenshot. The screen the
user is on lives in the browser's session history instead, so back and
forward move between screens and a reload keeps the screen. A link opened
from outside (`/i/`, `/c/`, `/g/`, a notification) is read once on entry and
cleared from the address bar before anything renders
(`apps/web/src/routes/origin-history.ts`). One exception: a public page made
to be shared, which carries nothing private, shows its own address exactly
(`/donations`; never with a query or fragment).

## 2. The conversation list

### 2.1 Row model

**One row, drawn identically for all three kinds.** A one-to-one chat, a
group and a channel are the same row: same avatar treatment, same title, same
second line, same trailing column. Nothing in the list says which kind a row
is - no badge, no label, no differing avatar shape.

| part | content |
|---|---|
| avatar | the conversation's picture, else its initials |
| title | contact's display name, group name, or channel name; falling back to `@username` / `@handle` and then to the short key |
| second line | the last message or post, prefixed with the sender's name where there is one to name, and `You: ` when it is ours |
| right, top | time of the last activity |
| right, bottom | unread badge, or the muted glyph |

A conversation the person has left, or a channel they unsubscribed from, is
not in the list. **Amended 2026-10-31
([`group-and-channel-privacy.md`](group-and-channel-privacy.md) section 9):** the same
holds when the person was removed from a group, and the history goes with the row, on
every device of the person.

Search can also show a public group or channel the person is not in; that is a search
result, not a row of this list. While the person has a request waiting, a `Requests
sent` row stands above the list (same spec, section 6.2).

**Per platform.** Opening a row is a click or a tap; the row's own menu is a
right-click on the web and a long press on both natives. That is the whole
difference - the row itself is the same row.

### 2.2 Ordering

1. Pinned, in the order the person set (section 2.2.1). A new message does
   not move a pinned conversation.
2. Everything else, newest first.
3. Archived, newest first, below a divider - or hidden behind an "Archived"
   row when there are more than five, on the narrow layouts.

**Archived, as built (2026-11-25, all clients; replaces the note of
2026-11-24, maintainer).** Archived conversations are never in the chats list.
On every width and for any number of them, one "Archived" bar is fixed to the
bottom of the conversation panel, under the scrolling list and above nothing
else of the panel: archive glyph, the word, the number of archived
conversations (muted), a chevron. It is there only while at least one
conversation in the view shown is archived. A tap opens the archive in the
same panel in place of the chats list: a header with a back control and the
title "Archived", then the archived conversations in their order; back (or the
platform's back gesture) returns to the chats list at the scroll position it
had. Unarchiving the last one returns to the chats list by itself. A pinned
conversation that is also archived stays with the pins, so the archived part
is the run of archived, unpinned rows at the end of the ordered list. Search
in the chats view lists archived matches under the list's hairline divider
after the other matches, with no bar while text is typed; search typed in the
archive view searches the archive alone. Whether the archive is open is kept
while the list exists (the web and desktop app: while the app runs) and is not
stored or synced. A folder view follows the same rule for the archived rows it
holds, with the folder's own pins; the bar counts that folder's archived rows.
The order is unchanged (`order_conversations` /
`order_conversations_in_folder`); the split is written once,
`archived_section` in `crates/lakko-ui-rules` (`archivedSection` on both FFI
surfaces: view, top count, archived count, bar, divider), and each client
slices its ordered rows by the counts it returns (`archived-section.ts`,
`ArchivedListSplit.swift`, `ArchivedListSplit.kt`).

"Newest" is the last activity the person can see: a message, a post, a call
row, a system row the timeline draws. A row that draws nothing does not move
a conversation to the top.

A group's creation counts as activity: its timeline draws a row, so a new group of
one sorts to the top like any other new conversation (2026-10-31).

This is the rule web and Android already apply (`pinned desc`, then
`archived asc`, then activity); it carries unchanged, and what changes is
only the set it sorts - chats, groups and channels together rather than one
kind at a time.

Amended 2026-11-25: pinned rows are no longer ordered by activity among
themselves but by the person's order (section 2.2.1).

#### 2.2.1 Reordering pinned conversations (2026-11-25, maintainer decision)

Only pinned conversations are put in order by hand, as in Telegram. Unpinned
conversations keep sorting by last activity, and nothing a person does moves
one of them by hand. The order of the pins is the person's, not the list's:
a new message, a call, a read, an edit never moves a pinned conversation
among the pins.

**What changes the order of the pins.**

- **Pin.** A newly pinned conversation goes to the top of the pins.
- **Unpin.** The conversation leaves the pins and takes its place among the
  unpinned ones by last activity; the other pins keep their order.
- **Drag.** A pinned conversation is dragged to another place among the
  pins (below). Dropping it above the first pin puts it first; dropping it
  anywhere below the last pin puts it last. It never lands among the
  unpinned ones: a drag does not unpin.
- **Move up / Move down** (the non-drag equivalent, below) moves it by one
  place.

With one pin there is nothing to reorder: no drag starts and Move up / Move
down are not offered. An unpinned row never starts a drag.

**How a drag starts, per platform.**

| platform | start | during | drop | cancel |
|---|---|---|---|---|
| iOS, Android | press and hold a pinned row, then move the finger; holding without moving and lifting opens the row's menu as today | the row lifts (shadow-2, the row's own surface) and follows the finger; the other pins move aside to show where it will land; the list scrolls when the finger nears its top or bottom edge | lift the finger | drag back to where it started, or the system cancels the touch |
| web and the desktop app, mouse or trackpad | press a pinned row and move the pointer more than a few pixels; a press without movement is an ordinary click that opens the conversation | the same: the row lifts and follows the pointer, the other pins move aside | release | Escape, or release outside the list |
| web on a touch screen | press and hold, then move, as on the natives | as above | lift | as above |

**iOS (maintainer decision, 2026-11-25).** The drag is the system list's own
reorder. It refuses a drop among the unpinned rows: a pin dropped deep below
the last pin returns to where it was, and only a drop just under the last
pin lands last. This is accepted; web, the desktop app and Android land such
a drop last.

There is no drag handle and no edit mode: the row itself is what is dragged,
so the list looks exactly as it does today until a drag starts. The new
order applies on this device at once, on drop.

**The non-drag equivalent.** Every drag has one, as chat-folders.md section 9
requires for folders:

- web and the desktop app: the row menu of a pinned row (right-click, or the
  keyboard menu key / Shift+F10 on a focused row) carries **Move up** and
  **Move down** right after Unpin; the first pin has no Move up, the last no
  Move down;
- iOS: VoiceOver custom actions "Move up" and "Move down" on a pinned row;
- Android: TalkBack custom actions "Move up" and "Move down" on a pinned row.

After a move, focus stays on the moved row.

**Where it applies.** In All chats (the global pins) and inside a folder
(that folder's own pins, [`chat-folders.md`](chat-folders.md) section 2.3),
on every width. Not while text is typed in search (the list is a list of
matches then, and a pin's place is not what is being looked at), and not in
the archive view, which holds no pins: a pinned conversation that is also
archived stays with the pins (section 2.2, "Archived, as built") and is
dragged with them.

**Across the account's devices.** The order of the pins reaches the
person's other devices like pins themselves do (chat-folders.md section 6). If two
devices reorder the pins at nearly the same moment, the later reorder wins
on every device. A conversation pinned on another device while this one was
reordering is not lost: a pinned conversation the stored order does not name
is drawn above the ordered pins, newest activity first, until the next pin,
unpin or reorder writes it in.

**What the data has to provide.** The account's synced conversation order
(the `ConversationOrder` register, already carried between devices, in the
snapshot a new device receives and in the backup) holds the pinned
conversations, top first; for a folder, the folder's own pin list. A pin,
an unpin and every reorder write the whole list of pins as it then reads on
screen, so pins made before this order existed are written in at the first
such change. A conversation the order names that is not pinned is ignored.
The order rule (`order_conversations` / `order_conversations_in_folder` in
`crates/lakko-ui-rules`) places the pins by this list, and the list each
action writes comes from the same crate, so the clients cannot disagree.

### 2.3 States

- **Default** - the list.
- **Empty** (no conversations at all): the wordmark, one line - "No
  conversations yet" - and a button that opens the **same create menu** as
  section 3. Not a different set of choices in a different place.
- **Empty after search**: "No results", plus the single "Look up @name" row
  of section 4.3 when the text could be a name.
- **Loading**: the list is local, so it is drawn as soon as this device's
  stores have been read (section 2.4). Until then the list area is empty: no
  row, no empty state; where a platform already has a loading treatment for
  the list (Android's progress indicator during its off-thread restore) it
  stays. Amended 2026-11-23, see 2.4.
- **No connection** (added 2026-11-24): while this device cannot reach the
  Lakko servers the title reads `Waiting for network...` instead of `Chats`,
  then `Connecting...` until the first answer; the list itself is unchanged.
  The same line replaces an open conversation's subtitle. Specified in
  [`connection-state.md`](connection-state.md).

### 2.4 Nothing is drawn before it is read (2026-11-23, maintainer decision)

Seen after a reload of the web client (Safari, test stack): for two to three
seconds the list showed rows named "Member" with no second line and no time,
in creation order; then the names arrived and the rows jumped into their
order. The open one-to-one showed a key fingerprint ("594c d437") as its
title and "No messages yet. Say hi." over a long history, then switched to
the person's name and the messages.

The rule, on every client (web and desktop, iOS, Android):

1. **A row is drawn only once its name is known.** Names come from this
   device's stores (received profiles, renames, invite-link statements,
   group names and `@name`s); no row is drawn before they were read. A row
   then shows the real name, or the same final fallback the steady state
   would show - never a transient placeholder word, never a key fingerprint.
2. **The list is drawn only once its order is known.** The message log
   (last message, time) and the subscribed channels decide the order, so the
   list waits for them too, and then draws every row at once. It never draws
   rows first and re-sorts them when their data arrives. Until then: nothing
   (or the platform's existing list loading treatment); never the empty
   state, which would say "no conversations" to someone who has some.
3. **An open conversation draws nothing of itself until it is read**: its
   title, avatar and subtitle, and its timeline, wait for the same name
   stores and for its stored messages. The pane stays empty meanwhile (on
   web it is laid out but not shown, so the scroll position and the draft
   survive). "No messages yet" is shown only when the stored log was read and
   holds nothing for this conversation.
4. **Contacts** follows rule 1: no contact row, and no empty state, before
   the name stores were read.
5. A store that cannot be read is an answer too (it counts as read and
   empty), so a broken store never leaves a list blank for good.

Platform notes as built: web gates on the profile store and the group-name
stores having been read for the signed-in account, the message log read,
and the channels hydrated (`apps/web/src/chat/view-ready.ts`). iOS and
Android read their name stores synchronously before the conversations are
built, so they gate on the chat layer's bootstrap (`bootstrapped`): iOS
draws no empty state before it; Android draws its progress indicator instead
of rows before it, and its conversation screen shows no title, no "No
messages yet" and no "being set up" line before it.

## 3. The create menu

One button, top right of the Chats list, an unambiguous "compose" affordance
(not a bare `+`, which reads as "add contact"). Tapping it opens a menu of
exactly three items, in this order:

1. **New chat** - pick from contacts. A contact with no conversation yet
   starts one; a contact with one opens it.
2. **Create group** - the new-group flow. Nobody has to be picked (2026-10-31).
3. **Create channel** - the new-channel flow. Both ask for an `@name` and Public or
   Private ([`group-and-channel-privacy.md`](group-and-channel-privacy.md) section 3).

Each item is a row with a leading icon and a label. No descriptions; if an
item needs a sentence to explain it, the label is wrong.

**Per platform.** The menu is whatever that platform's people already know a
menu to be - a popover under the button on the web, a `Menu` on the toolbar
button on iOS, a `DropdownMenu` on the top-app-bar action on Android. Same
three items, same order, same labels.

The empty state's button opens this same menu, and so does the keyboard
shortcut on web.

**Create call link** is NOT in this menu. It belongs to Calls (section 5),
which is where a person goes when they are thinking about calling. It was put
in the Contacts "+" menu by the redesign only because Calls had been removed;
with Calls back, it goes home.

## 4. Search

The field at the top of the Chats list, because a group and a channel are
kinds of conversation rather than kinds of contact, and because finding a
person to talk to starts a conversation too. Contacts is about people you
already know.

**Per platform.** Pinned above the list on the web, `.searchable` on iOS, a
search bar above the list on Android - the same field where each platform
puts one.

**Also with an empty list (2026-09-30).** The field is there before the
first conversation exists: finding the first person to talk to is exactly
what a new account needs it for. With nothing typed the empty state shows as
before (its sentence and its New button); once something is typed the empty
state gives way to what the search finds, the people half included
([`who-can-find-me.md`](who-can-find-me.md) section 6.1). The folder bar
stays hidden with an empty list.

**One person, one row (base scenario 9, 2026-11-22).** A person stands once in
what the field shows: a conversation or contact row above, else one row of what
the network found, matched by account key (across proven rotations) or account
id, never by name; the searching account itself never appears
([`who-can-find-me.md`](who-can-find-me.md) section 6.1).

The LOCAL half is settled and built: fuzzy over the titles and previews of
what this device already holds. **How the whole field should present itself
once it covers messages as well is still open** - that part is deferred.

What is NOT open is the constraint any answer has to live with, because it
is a property of the system rather than a design choice.

### 4.1 The network lookup can only ever be exact

**Amended 2026-10-31
([ADR-0087](../adr/0087-group-and-channel-handles-and-privacy.md)):** this section
describes the username and handle lookup. Since ADR-0060 a name is also found by the
start of a word, from 3 letters, for those who published their terms, and ADR-0087
extends that to public groups and channels. An `@name` is still exact. People, groups and
channels now share one set of names, so section 4.3's "two namespaces" is one, and search
results are specified in [`group-and-channel-privacy.md`](group-and-channel-privacy.md)
section 5.

Lakko's discovery is a blinded lookup: the client normalises the username,
blinds it, and the server evaluates without learning what was asked
(`lakko-discovery-client`, invariant #5). That mechanism answers exactly one
question - "does this exact name exist" - and it cannot answer "which names
start with these letters", because a prefix search is the server learning
the prefix. The same is true of channel handles (`blind_channel`).

Anything the person already has on this device - their conversations, their
contacts - can be matched however loosely we like, because that runs here.
Anyone they do not yet know can only be reached by typing the whole
username.

### 4.2 Why this is worth settling before it is built

Today the two behaviours are in two different places, and the question never
arises: the chat list's **Search** is a local filter that never touches the
network, and the network lookup is a separate **Add by username** form in
Contacts with an `@alice` prompt. The honesty is an accident of layout, not
a rule anyone wrote.

Merging them into one field is what removes that accident. A single box
asking for "users, groups and channels" invites a client to send whatever
was typed to discovery and show nothing when a partial name comes back
empty - which reads to the person as a broken app rather than as a fact
about how the name has to be typed.

So the open question is not "fuzzy or exact" - that is answered. It is how
one field presents two different kinds of reach without lying about either.

### 4.3 There is ONE network lookup, not one per kind

**Amended 2026-10-25:** there is no row to press and no hand-over to a
Contacts form. The field asks the network by itself as the person types, by
username and by name, and Add contact on a result sends the request; see
[`who-can-find-me.md`](who-can-find-me.md) section 6.1, which supersedes the
row, the "Add by username" form and the introduction step described below.

Looking up `@username` and looking up a channel's `@handle` are the same
mechanism over two namespaces - blind the name, ask, get an exact answer or
nothing - and a group handle would be a third namespace and the same
mechanism again. The person typing does not know which namespace the name
they were given lives in, and should not have to.

So it is one row, "Look up @name", offered under the conversation list when
nothing local matches and the text could be a name. It asks both namespaces
and routes what it finds: a channel opens its subscribe page, a person hands
the name to Contacts, which is where the contact request lives because that
flow asks for an introduction this field has no room for.

Two things it must keep doing. A name that cannot be canonical never costs a
lookup - the same `[a-z0-9_]`, 3-32 rule the blinder enforces is checked
first. And a network failure says so: telling someone their friend does not
exist because the connection dropped is the worst thing this can do.

## 5. Calls

### 5.1 The list

Recent calls, newest first, flat - not grouped by conversation. Day
separators (`Today`, `Yesterday`, a date) the same as the chat timeline.

Row:

- avatar and title, as section 2.1, of the conversation the call belongs to;
- second line: the outcome and the time, in the words the conversation
  already uses - `Outgoing call, 12:04`, `Incoming call, 12:04`,
  `Missed call`, `Declined`, with the duration when there was one;
- a direction glyph at the leading edge: out, in, missed;
- trailing: a call button that calls back **in the same mode** the row
  records - a video call re-dials video.

A missed or declined row is tinted with the danger token, as
`CallTimelineRow` already does in the conversation. Tapping the row opens the
conversation; tapping the call button calls. Those are two different targets
and the hit areas must not overlap.

#### 5.1.1 A call with no conversation

Added 2026-11-10 (maintainer's decision). A call started with `New call`, and
a call this device joined from a call link, belong to no conversation. Each
still gets ONE row, so the list shows every call the person was in:

- avatar: the group-call glyph (the one the call bar and the call screen use
  for a group call), never initials;
- title: `Group call`, the words the call screen already uses (a call has no
  name of its own: `Your name in this call`, [`calls.md`](calls.md) section
  4.1, names a person and is forgotten when the call ends);
- second line: `Outgoing call` when this device started the call with `New
  call`, `Incoming call` when it joined from a link, then the time; with the
  duration this device was in the call, as for any other row;
- a direction glyph as any other row (out, in); never missed or declined,
  since such a call never rings;
- **no trailing call button, and the row is not a tap target** (no pressed
  state, no focus stop for VoiceOver / TalkBack beyond reading it): an ended
  link call cannot be joined again and there is no conversation to open.

One row per call per device, written when this device leaves the call or the
call ends for it, whichever comes first, and only if this device was in the
call (reached the call screen past the join step). If the device joins the
same call again, the first row stays as it is. A guest account writes none: a
guest never lands in the app.

### 5.2 States

- **Default** - the list.
- **Empty**: "No calls yet" and the action below.
- The screen carries ONE action, **New call**, which starts a group video
  call and lands the person in it. [`call-links.md`](call-links.md) owns that decision and
  the reasoning; what matters here is that the destination named after the
  act performs the act, which it did not when this section was first written
  - it offered only two ways to handle a LINK, so placing a call meant
  leaving for Contacts or a chat.

### 5.3 A missed call elsewhere

Unchanged from [`calls.md`](calls.md) section 6 and still owed on two
clients: a missed call raises a notification (iOS does, web and Android do
not), and the conversation shows unread with `Missed call` (both natives do,
web does not - its call log is a store the chat list never reads). Those are
defects against the existing spec, not new work from this one, and they are
tracked in `PRODUCT-READINESS.md`.

## 6. What the data has to provide

Requirements, not an inventory of who has what. Where a client is further
from one than another, that is a fact about today and belongs in
[`PRODUCT-READINESS.md`](../PRODUCT-READINESS.md).

### 6.1 The merged list

ONE ordered sequence of conversations, each row carrying: kind, id, title,
avatar source, last-activity timestamp, preview line, unread count, pinned,
muted, archived.

Chats and groups already share a store everywhere, so they merge by dropping
a filter. Channels do not, and the mapping that costs something is the same
everywhere: a channel's "last post time" has to become the same field as a
chat's "last message time", or the one ordering has nothing to order by.

A channel row carries all four (updated 2026-11-13). Its unread count is the
channel's count of new posts, kept on the device ([`feed.md`](feed.md)
section 5). Pinned, muted and archived are the account's synced flags, the
same register a chat or a group uses, keyed on the channel id: so a long
press (or a right-click on the web) on a channel row offers Pin, Mute,
Archive and the folder items, as a group row does
([`group-and-channel-privacy.md`](group-and-channel-privacy.md) section 12),
and the choice reaches the account's other devices. Channel posts raise no
notification on any client yet, so Mute on a channel today drops it from the
feeds that leave muted conversations out and greys its badge; nothing else
is there to silence.

### 6.2 The calls list

A **flat, cross-conversation, time-ordered** sequence, holding per row:
conversation id, kind, outcome, whether it was a video call, start time,
duration. A row for a call with no conversation (section 5.1.1) holds no
conversation id; it holds the call's id instead (so a call is recorded once)
and outgoing or incoming.

Two requirements follow from the shape rather than from any platform.

**It must be an index, not a scan.** A call belongs to a conversation, so the
tempting place to keep it is inside that conversation's transcript - and then
the Calls screen costs a walk of every transcript on every open, which gets
worse with use. Whatever each client already does, the list reads an index
written when the call row is.

**It must hold the parts, not the sentence.** A list sorts and filters on an
outcome and a timestamp. A row that stores the finished words ("Missed call")
cannot be sorted on, so the index carries the parts and the words are derived
from them.

### 6.3 Search

Matching over titles and previews is local and needs no new data. The network
lookup reuses the existing discovery client unchanged. Searching message TEXT
needs an index that does not exist and is out of this spec.

## 7. Not in this spec

- **Message search.** It needs a local index no client has, and it is what
  the remaining open part of section 4 is about.
- **Folders / custom filters.** The merged list is the point; a filter
  mechanism on top of it is a separate decision - taken in
  [`chat-folders.md`](chat-folders.md): a folder is a saved view of this
  list, and All chats stays this list unchanged.
- **Call history sync across devices.** The calls list is this device's, like
  the message log. Making it follow the person is the same question as
  cross-device message history and belongs with it.

## 8. One model, three implementations

Nothing in this document is a web requirement that the other two approximate.
The four destinations, their order, the one row shape, the ordering rule, the
three create items and the single lookup row are the same on all three; the
only differences are the **Per platform** notes above, and each is there
because the platform gives a person a different idiom for the same act, never
because one client was written first.

The rules that decide any of it - the ordering, what counts as a lookable
name - are shared code rather than three translations of a paragraph. What
this spec requires is only that there be one of each; where that one copy
lives was the maintainer's call, and it followed the project's own precedent -
the Rust core behind both FFI surfaces, which is why `should_request_profiles`
and `acting_committer_verdict` are written once. So they live in
`crates/lakko-ui-rules`: `order_conversations` and `looks_like_a_name`, reached
over wasm on web and over UniFFI on iOS and Android - and, since the info
layer went the same way, `person_info_sections`, `group_info_sections` and
`channel_info_sections` beside them
([`conversation-info.md`](conversation-info.md) section 6, which records the
three divergences the three hand-written copies had already produced).

Two consequences worth stating, because they are what make it a shared rule
rather than a shared file.

`order_conversations` returns the input **indices**, not the rows. A client's
real row carries an avatar, a preview, an unread count and a handle to open,
and none of that has anything to do with the order; handing it all across an
FFI boundary twice, in both directions, to learn a permutation would be waste.
Each client maps its rows down to the six fields the order reads, and reorders
the list it already holds.

`looks_like_a_name` does not restate the username rule - it calls the very
function the discovery blinder calls. A gate that merely agrees with a rule
today is a gate that disagrees with it later, silently, in the direction that
costs a person a proof of work to be told no.

## 9. Large windows on iOS and Android (2026-12-01, maintainer decision)

Scope: iOS (iPhone, iPad, iPhone Duo) and Android (phones, tablets,
foldables). The web client and the desktop app already lay out this way
(`apps/web/src/ui/AppShell.tsx`, `apps/web/src/routes/ChatsLayout.tsx`, the
`.lk-split` rules in `apps/web/src/styles.css`); this section makes the native
apps match them and changes nothing on web.

### 9.1 Narrow and wide

One fact decides the layout: is the **window** wide. It is a property of the
window, not of the device: an iPad in a narrow Split View pane is narrow, an
iPhone Duo folded is narrow, the same Duo unfolded is wide.

| Platform | Wide when | Read from |
|---|---|---|
| iOS | horizontal size class `regular` **and** vertical size class `regular` | the window scene's trait collection (SwiftUI `horizontalSizeClass` and `verticalSizeClass`) |
| Android | window width size class `MEDIUM` or `EXPANDED` (600 dp and wider) **and** window height size class not `COMPACT` (480 dp and taller) | the window size class computed from the current window metrics (Jetpack WindowManager / `currentWindowAdaptiveInfo()`), never from the screen or the device |

Why both axes: a large iPhone held sideways reports horizontal `regular`,
and an Android phone held sideways is `MEDIUM` wide; both are `COMPACT` /
`compact` in height. Outside calls a phone does not turn sideways (9.5), but
the call screen does, and the call background rule reads the same fact (9.6),
so width alone would make a phone in a landscape call "wide". Regular in both
directions is what an iPad reports full screen in either orientation; a
compact height is what every phone reports sideways.

Why `MEDIUM` counts on Android, not only `EXPANDED`: an unfolded foldable
held upright and a tablet in portrait are `MEDIUM`; requiring `EXPANDED` would
keep both on one column, against the decision.

Why the platform classes and not web's 720 px: the class is what the system's
own apps switch on, it changes at the moment the system relayouts (a Split
View drag, a fold), and it is reported for the window. Its thresholds are the
system's, not chosen here, so a native window can be wide at a smaller width
than a browser window (9.2 makes the columns fit).

Each client computes wide or narrow in one place, and the navigation and the
call backgrounds (9.6) both read that one value; nothing else asks.

**Narrow** is today's phone layout, unchanged: a bottom tab bar, a list, and
an open item pushed over the list with the tab bar hidden.

### 9.2 The wide layout

Three parts from the start edge to the end edge (mirrored in a right-to-left
language): the rail, the list column, the content column.

**The rail** replaces the bottom tab bar and is the desktop rail of the
design system ("Nav rail"): 72 wide, the Lakko logo at the top, the five
destinations of section 1 in their order as an icon with an 11-point label,
the same badges the tab bar carries today, the selected one an accent icon on
an accent-soft pill, the person's own avatar at the bottom opening Settings >
Profile. It runs the full height inside the safe area and stays visible while
a conversation is open (unlike narrow, where an open conversation hides the
tab bar). Its accessibility label is `nav.rail_a11y` ("Primary"), as on web.

**The window's corners** (iPad, 2026-12-02). An iPad window that does not
fill its screen has the system window controls at its top leading corner and
rounded corners with the resize grabber at the bottom trailing one, none of
them inside the safe area. The rail's logo starts below the window controls,
and a bar along the bottom of a screen (the chat and channel composers, the
selection bar, the blocked banner, the channel subscribe and status bars, an
editor's primary button) keeps its controls in from the rounded corners; the
bar's own background still reaches the window's edges. The amount is the
system's corner region for that view (UIKit's corner-adapted safe area), not
a chosen number. A window that fills its screen (full screen, a window filled
to the screen, a phone) is laid out as before: the system reports a
window-control region there too, with nothing drawn in it, and it is not
followed.

**The list column** is 340 wide when there is room. When the window is
narrower than 72 + 340 + 380, the list gives up width first, down to 240, so
the content column keeps 380 as long as it can; below that the content column
narrows too:

```
list = clamp(240, window - 72 - 380, 340)      // Chats, Contacts
settings = clamp(240, window - 72 - 380, 280)  // Settings section list
content = window - 72 - list
```

Below 72 + 240 + 380 the list stays at 240 and the content column takes
what remains; the window classes of 9.1 never report a wide window narrow
enough to leave it nothing. Widths are whole points (iOS) or dp (Android).
The rule is `split_list_width` in `crates/lakko-ui-rules` (`split_layout`),
which also never answers below 240 when given a maximum under 240.

All five numbers are chosen, not measured. Web keeps its fixed 340 (and 280
for Settings) above its 720 px breakpoint; the native rule differs from web
only between the smallest native wide window and 792 wide, where web would
leave the conversation narrower.

**The content column** shows the destination's open item, or the empty state
of the table below. Everything that opens from an open item (a conversation's
info, a contact screen reached from it, Add members, a search result, a
pending chat, New group, New channel) opens in the content column, with the
back icon of [`conversation-info.md`](conversation-info.md) section 3.1; the
list column never changes because of it.

| Destination | List column | Content column | Nothing open |
|---|---|---|---|
| Chats | the conversation list, the folder bar, search, the create button | the open conversation; the list row of it is drawn selected | the hint `chats.empty.select` ("Select a chat to start messaging") as a pill centred on the page surface, as on web |
| Feed | none | one column at most 720 wide (web `--content-w`), centred between the rail and the end edge; the title stands in the column over the chips (on web it is the column's header) and the page beside the column is the same surface as the column. Opening an item switches to Chats with that conversation open in the content column at that message, as on web | not applicable |
| Contacts | requests, contacts, add | the selected contact's screen, without a back icon (section 3.1 of `conversation-info.md`: nothing is covered); the invite links panel from the add menu. `Message` switches to Chats with the conversation open | the empty page surface with no text, as on web |
| Calls | none | the calls list across the whole area right of the rail, as web's single pane. A row opens its conversation in Chats; the call button places the call | not applicable |
| Settings | the section list (the profile header and the sections), at most 280 wide | the chosen section; a page reached from a section (Devices, a Privacy page) opens here with a back icon to the section | Profile is shown and no section row is drawn selected, as on web |

Full-window screens stay full window in both layouts: the call screen, the
signed-out screens (sign-in, sign-up, recovery) and the steps between
sign-up and the app (Protect your account and the screens it opens; on a
wide window their phone layout, title bar included, is centred at most 480
wide, chosen, on one page surface: the bar is the page colour, so no band of
another colour stands over the column), the invitation landing pages,
the removed-device screen. The collapsed call window floats above both
layouts as today ([`calls.md`](calls.md) section 4.5). Lakko's sheets, menus
and dialogs keep their phone form, centred on the window at most 560 wide
(chosen).

### 9.3 One navigation state, two drawings

The state is the same in both layouts: the selected destination and, per
destination, the open item with what was opened from it (a conversation, its
info, a member's contact screen). Narrow draws that stack pushed over the
list; wide draws the list and the top of the stack in the content column. A
change of width redraws the same state. It opens nothing, closes nothing and
reloads nothing.

### 9.4 When the width changes while the app runs

Causes: an iPhone Duo or an Android foldable unfolds or folds, an iPad
rotates, Split View or Stage Manager resizes the window, Android
multi-window resizes it.

| Before | After | What the person sees |
|---|---|---|
| Narrow, a conversation pushed | Wide | The list appears in the list column with that conversation's row selected and scrolled into view; the conversation is in the content column; the rail appears |
| Narrow, a conversation's info pushed over it | Wide | The info in the content column, its back icon returning to the conversation |
| Wide, a conversation open | Narrow | The conversation pushed over the list, the tab bar hidden; back returns to the list with that row in view |
| Nothing open | Either | Wide: the list and the empty state; narrow: the list |
| Wide Settings showing Profile because nothing was chosen | Narrow | The section list, not Profile: Profile was only the wide filler. A section the person chose stays pushed |
| Feed or Calls | Either | The same screen at the new width |

Kept across the change, with nothing re-read from storage and nothing fetched
because of it, and no loading state:

- the conversation itself: the same view and model;
- the scroll position, anchored to a message rather than a pixel offset
  (lines reflow at a new width): the message at the bottom of the view stays
  at the bottom, and a view that was at the newest message stays there;
- the draft: text, cursor and selection, attached files, the reply, forward
  or edit strip; a voice or video-note recording in progress continues;
- keyboard focus in the composer;
- an open sheet, menu, dialog or picker stays open, laid out again for the
  new size; a system picker Lakko opened (photos, camera, files) belongs to
  the system and delivers its result to the same conversation;
- selection mode, the list's search text and the list's scroll position;
- media that is playing, and a call.

**Per platform** - iOS: the change of size class must not move the
conversation view between two containers that rebuild it (for example
swapping a stack for a split view); the conversation keeps one identity in
both layouts. Android: a fold or a resize is a configuration change and the
activity may be recreated, so everything above lives in state that outlives
it (the view model and saved state); a recreation that drops a draft or
re-reads the message log is a defect.

### 9.5 Rotation

| Screen | Orientations |
|---|---|
| A phone: iPhone, the iPhone Duo's outer screen, an Android phone | Portrait only, except the call screen, which keeps its own rule ([`calls.md`](calls.md), [`screen-share.md`](screen-share.md)); unchanged |
| iPad | All four |
| The iPhone Duo's inner screen | Every orientation the system offers there; Lakko locks none |
| An Android tablet, an unfolded foldable | All four the device offers: the same class as the iPad |

In landscape a non-phone window is wide by 9.1, so it shows the two columns.

Phone or not is decided by the **screen**, not the window: orientation is
about the device in the hand, and a narrow Split View pane on an iPad still
turns with the iPad. A screen is a phone screen when its shorter side is
under 600 pt / dp:

| Platform | Read from |
|---|---|
| iOS | the window scene's own screen (`windowScene.screen.bounds`, the shorter side); never `UIScreen.main`, and never the device idiom, which calls the iPhone Duo an iPhone on both screens |
| Android | the shorter side of the display the window is on (the maximum window metrics), which changes when a foldable unfolds |

Open: this repository does not record the size of the iPhone Duo's inner
screen. The walk on the Duo simulator has to confirm that the inner screen
reads as not a phone and the outer screen as a phone; if it does not, the
rule is replaced, not bent.

**Per platform** - iOS: the iPad declares all four orientations
(`UISupportedInterfaceOrientations~ipad`, including upside down; iPad
multitasking requires all four), and the app delegate's portrait mask applies
only on a phone screen. Android: the manifest locks nothing today, so a
phone's portrait lock outside calls is set at run time from the phone-screen
rule, which the manifest cannot express.

### 9.6 Call backgrounds

The picture backgrounds (presets and own photos) follow the wide rule of
9.1, not the device: an iPad and the iPhone Duo's inner screen offer them; a
folded Duo, a phone and a narrow window offer `None`, `Blur` and `Strong blur`
only, and a stored picture reads as `Blur` there.
[`call-backgrounds.md`](call-backgrounds.md) section 2.4 carries the detail.

### 9.7 What the clients need

- **Wide or narrow** (9.1), one function per client, read by the navigation
  and the call backgrounds.
- **Phone screen or not** (9.5), one function per client, read by the
  orientation lock.
- **The column widths** (9.2): one function
  `split_list_width(window_width, max)` in `crates/lakko-ui-rules`, on UniFFI
  for iOS and Android, so the two native clients cannot round differently.
  Web does not call it (its columns are fixed CSS above 720 px). Built
  2026-12-01 in the core and on UniFFI and wasm (`splitListWidth` and the
  five numbers as `splitRailWidth`, `splitContentMinWidth`,
  `splitListMinWidth`, `splitListMaxWidth`, `splitSettingsMaxWidth`); no
  client calls it yet.
- **No server, wire or core change.** Copy reuses `chats.empty.select`, the
  `nav.*` destination labels and `nav.rail_a11y`; nothing new to translate.

**Per platform** - the rail is Lakko's own on iOS (not `TabView`'s iPad tab
bar or sidebar, which looks like neither the desktop rail nor Android) and the
Material 3 `NavigationRail` on Android, themed from the tokens, as its
`NavigationBar` already is.
