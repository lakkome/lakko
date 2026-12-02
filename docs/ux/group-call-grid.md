<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# Group call grid — UX spec

Written 2026-09-24. Scope: web, iOS, Android. Extends [`calls.md`](calls.md)
section 4.4 ("A group call: the big tile and the grid") and replaces it where the
two disagree; every such place is listed in section 11 with the reason. Everything
else in `calls.md` — the status line, the lock chip, the control row and its
sizes, the collapsed bar, the safety number — holds for a group call unchanged and
is not repeated here.

**How to read this.** Like [`navigation.md`](navigation.md), every requirement is
for all three clients. Where a platform has to differ it says so inline, marked
**Per platform**. What is built, on which client, belongs in
[`PRODUCT-READINESS.md`](../PRODUCT-READINESS.md), not here; section 2 describes
today only so the gap is visible.

Numbers in this document (thresholds, timings, tiles per page) are **chosen, not
measured**. They are a starting point to tune on a live call, and each is marked
where it appears.

## 1. Principles

- **A face does not move because someone coughed.** Tiles keep their place. A
  person moves only when there is a reason a watcher would agree with, and never
  more than one move every few seconds.
- **Every tile is legible without scrolling.** The grid fits the space between
  the status line and the control bar. More people than fit means pages, never a
  scroll view that hides the last row under the bar.
- **A tile never lies about the person.** A camera the person turned off, a
  picture this device stopped asking for, and a picture that stopped arriving are
  three different facts and look like three different things.
- **Who is speaking is worked out on this device.** It is computed from the audio
  after it has been decrypted, so the server never learns it. The UI must not
  imply otherwise, and the protocol must not leak it (section 10).
- **Never pretend** (`calls.md` section 1): no quality dot that was not measured,
  no speaking ring that was not heard.

## 2. What existed before 2026-10-02

The list below is the state this spec was written against. The web client was
rebuilt to sections 3 to 6 on 2026-10-02 after a live call showed the old
screen for what it was; what each client draws today is in
[`PRODUCT-READINESS.md`](../PRODUCT-READINESS.md).

Read from `apps/web/src/routes/Call.tsx` + `calls/call-screen-model.ts`,
`apps/ios/Lakko/UI/Call/CallScreen.swift`,
`apps/android/app/src/main/kotlin/me/lakko/app/ui/call/CallScreen.kt`.

- **One shared rule, three different grids.** All three pick the large tile with
  the same rule (`featuredParticipant`: pinned, else speaking with video, else
  first with video, else nobody) and put everyone else in a gallery in roster
  order. The gallery itself differs: web is a CSS grid of `minmax(180px, 1fr)`
  columns (`300px` when there is no large tile), iOS a `LazyVGrid` of adaptive
  160 pt columns, Android a fixed two-column `chunked(2)` layout. The same call on
  the same width shows different column counts on each client.
- **It scrolls.** All three put the grid in a vertical scroll area. There is no
  page, no count, and at 8+ people most tiles are below the fold with nothing
  saying so.
- **Tile shape is fixed**: 16:9 for the large tile, 4:3 for the rest, on every
  width. On a phone in portrait that wastes most of the screen for 3–4 people.
- **`speaking` is never set.** Every production path initialises it to `false`
  and nothing updates it; only the design mocks set it. The ring exists in CSS
  (`.lk-call-tile.speaking`, a 2 px accent outline) and on both natives, but no
  real call has ever drawn it. The featured-tile rule therefore always reduces to
  "first with video".
- **The remote quality dot is not a measurement.** Every remote participant is
  created with `quality: "good"` and nothing changes it; only this device's own
  tier comes from `getStats`. A green dot on someone else's tile is exactly the
  invented signal `calls.md` section 1 forbids.
- **Tap on a tile pins it** (web `onClick`, iOS and Android tap gesture). On a
  touch screen that is also the gesture people use to bring back controls.
- **A muted remote gets a 44 px mic-off disc in the centre of the tile** (web),
  over the face, in addition to the glyph in the name strip.
- **No group reconnect.** `calls.md` section 4.3: the transport does not resume a
  session, so a lost connection ends the call.
- **No screen share.** Nothing sends one (`getDisplayMedia` appears nowhere);
  `screenSharing` exists on the roster model and is always false.
- **No video pausing.** Every remote picture is received whether or not its tile
  is on screen.

## 3. The two layouts

A group call has two layouts, and the person can switch between them:

- **Grid** — everyone the same size, filling the space.
- **Focus** — one large tile (the *stage*) and the rest in a single row or column
  of small tiles (the *strip*).

| Situation | Default layout |
|---|---|
| 3 or more people, nobody sharing a screen, nothing pinned | Grid |
| Someone starts sharing a screen | Focus, the screen on the stage (section 6.2) |
| The person pins a tile | Focus, the pinned tile on the stage |
| The person chose a layout by hand | That layout, for the rest of this call |
| Alone in the call | Grid: one tile, there is nobody for a strip |

A Focus the person chose stays Focus whether or not anyone is sending a
picture: the stage then holds the speaker's initials. Drawing a grid after the
person pressed the button for the other layout would read as a button that does
nothing.

A call with one other person is not a group layout at all: it is the 1x1 portrait
or video fill of `calls.md` section 4, unchanged. The group screen starts at three
people **including this device**. A group call that drops to two keeps the group
screen (the kind of a call does not change mid-call, `call-screen-model.ts`
`groupCall`), laid out as Grid with two tiles.

**Switching.** One small icon button at the top right of the call screen, the
twin of the collapse chevron at the top left, on every client and every width.
It shows the layout a press leads to. While someone is pinned it unpins and
returns to the grid. A manual choice is remembered for the call only; the next
call starts from the defaults. The button is absent while the person is alone.

## 4. Grid layout

### 4.1 Form factors

The form factor is decided by the width of the **call area**, not the device
model, so a narrow browser window behaves like a phone and a split-screen iPad
like whatever width it has.

| Name | Call-area width | Examples |
|---|---|---|
| Compact | < 600 pt | Phone portrait, narrow window |
| Compact-wide | < 600 pt tall **and** wider than tall | Phone landscape |
| Regular | 600–1023 pt | Tablet, half a laptop screen |
| Wide | ≥ 1024 pt | Laptop / desktop browser, iPad landscape full screen |

### 4.2 Columns and rows by count

**The rule, which is what the clients run:** of every column count the minimum
tile width allows, take the one that makes the tiles largest, with the tile
shape held between 3:4 and 16:9 (section 4.3); beyond the page cap, page.
`lakko-ui-rules::call_group::call_grid(count, width, height)` computes it in
integer arithmetic for all three clients, so the same call on the same width is
the same grid. The table below is what that rule gives on typical screens, not
a second definition; where the two differ the rule wins (three people on a
phone in portrait are three wide tiles one above another, not one over two).

The grid fills the **call area**: the space below the status line and above the
control bar (`calls.md` 4.4 already reserves both). "Page cap" is the most tiles
drawn at once; more than that and the grid pages (section 4.5).

| People (incl. you) | Compact | Compact-wide | Regular | Wide |
|---|---|---|---|---|
| 3 | 1 on top, full width; 2 side by side below | 3 in a row | 3 in a row (portrait: 1 + 2) | 3 in a row |
| 4 | 2 × 2 | 2 × 2 | 2 × 2 | 2 × 2 |
| 5–6 | 2 cols × 3 rows (5: last row centred) | 3 × 2 | 3 × 2 | 3 × 2 |
| 7–9 | page 1: 2 × 3, page 2: the rest | page 1: 3 × 2, page 2: the rest | 3 × 3 | 3 × 3 |
| 10–16 | 2 × 3 per page | 3 × 2 per page | 3 × 3 per page | 4 × 4 (10–12: 4 × 3) |
| 17+ | 2 × 3 per page | 3 × 2 per page | 3 × 3 per page | 4 × 4 per page |
| **Page cap** | **6** | **6** | **9** | **16** |

The page caps are chosen, not measured. The reasoning: on a 402 pt phone in
portrait a 2 × 3 grid gives tiles about 185 × 200 pt, big enough to read a face;
3 × 3 gives about 125 × 140 pt, where a face is a smudge and the name strip covers
a third of it. The tile minimum below is what enforces this on widths nobody
listed.

**Minimum tile width**: 150 pt on Compact, 200 pt on Regular, 240 pt on Wide. If
the column count in the table would go below it (a very narrow window, a large
text size), the grid drops a column and the page cap drops with it.

**A last row that is not full is centred**, never left-aligned with a hole on the
right. The tiles in it keep the same size as the rows above.

### 4.3 Tile shape

- The tile shape comes from the space, not a fixed ratio: the call area divided
  by the rows and columns above, **clamped between 3:4 (tall) and 16:9 (wide)**.
  So a 2 × 2 grid on a phone gives slightly tall tiles, the same grid on a laptop
  gives wide ones, and the grid always fills its area to within the clamp.
- **Camera video is cropped to fill** (`cover`), keeping the centre. A face is
  what matters and it is usually in the middle.
- **A screen share is never cropped** (`contain`), on a black ground, and never
  mirrored (section 6.2). Cropping a document is losing the document.
- Gaps: 8 pt on Compact, 10 pt on Regular and Wide (the web grid uses 10 px
  today). Corners: the medium radius (`--radius-md`, 12). Tiles do not touch the
  edge of the screen: 12 pt side margin on Compact, 16 pt elsewhere.

### 4.4 Joining and leaving

**Nothing reorders.** When everyone fits on one page, the order is the order
people joined and it never changes for the whole call — the rule `calls.md` 4.4
already had.

- **Someone joins**: their tile appears at the end of the order, just before your
  own (section 5.3). If the new count changes the grid shape (3 → 4 becomes
  2 × 2), every tile moves to its new cell with a short slide (200 ms, ease out)
  and the new tile fades in at its cell. Nobody's relative order changes.
- **Someone leaves**: their tile shows the *left* state for 2 seconds (section
  7), then fades out, and the tiles after it slide up to close the gap.
- **Reduced motion**: no slide. Tiles cross-fade to their new cells in 150 ms.
- Several joins or leaves within one second are applied as one layout change, so
  ten people arriving at the start of a meeting is one reflow, not ten.

### 4.5 Pages

- Beyond the page cap the grid pages. **Page 1 is special**: it holds the people
  chosen by the ordering rule of section 5 and always holds your own tile. Pages
  2 and on hold everyone else in join order.
- **The page indicator** sits centred between the grid and the control bar: one
  dot per page, the current one filled. More than 5 pages and the dots become a
  count, `3 / 9`. It is also a control: on the web each dot is a button; on the
  natives tapping left or right of the current dot moves one page.
- **Changing pages**: a horizontal swipe on a touch screen, on every client. With
  a mouse, arrow buttons appear at the left and right edges of the grid while
  the pointer is over it; they are not drawn on a touch screen, where they
  would sit on someone's face.
- Leaving a page and coming back finds it as it was, except where section 5 moved
  a speaker onto page 1. A page never goes empty under the person: if the last
  person on the last page leaves while it is showing, the view slides back one
  page.
- **Only the page on screen receives video** (section 7.4). Moving to a page
  shows each tile's paused state until its picture arrives.

## 5. Who gets the visible slots

This matters only when there are more people than tiles on page 1 (Grid), or
more than the strip shows (Focus). When everyone is visible, section 4.4 holds and
nothing moves.

### 5.1 Priority

Page 1 (Grid) and the stage then the front of the strip (Focus) are filled in this
order:

1. The **pinned** tile (Focus only — a pin always means Focus).
2. A **screen share**.
3. The **active speaker** (5.2).
4. **Recent speakers**: people who were the active speaker in the last 60 seconds,
   most recent first. (Chosen, not measured.)
5. People with their **camera on**.
6. Everyone else, in **join order**.

Your own tile is never ranked: it has a fixed place (5.3).

### 5.2 Stability

A slot is only given away under these rules. All of them are chosen, not
measured, and all of them are one shared rule (section 9), so the three clients
move the same person at the same moment.

- **Speaking onset.** A person becomes the active speaker after **1.5 seconds**
  of continuous speech. A cough, a laugh, a "mm" never qualifies.
- **Already visible means no move.** If the new active speaker is already on
  screen, nothing moves; their tile only shows the speaking ring.
- **One swap, not a shuffle.** Someone coming onto page 1 takes the slot of the
  **lowest-priority visible person** by the list in 5.1, who goes to where the
  newcomer was. Nobody else moves.
- **Cooldown.** A tile that has just arrived stays at least **10 seconds**.
  Across the whole grid there is **at most one swap every 3 seconds**.
- **A swap is a cross-fade in place** (200 ms; reduced motion: instant), not a
  slide across the screen. The eye sees one face become another in the same
  frame, not the grid rearranging.
- **The stage in Focus** follows the floor. A person takes the floor after the
  1.5-second onset and keeps it for as long as they keep speaking, so two
  people talking over each other do not flip the stage; when they stop, the
  stage stays on them until someone else takes the floor. A speaker without a
  camera takes the stage too, as initials: the person chose Focus to see who is
  talking.
- **Pinned or sharing overrides all of this** and does not move until unpinned
  or stopped.

### 5.3 Your own tile

- **Grid**: always on page 1, **always the last cell** (bottom right; on a
  centred last row, the right end of it). A fixed place is how a person finds
  themselves without looking. It is labelled with the name you typed for this
  call, else your profile name, `You` only when neither is set (`calls.md`
  4.1 and 4.4). `You` is a label, not a name: the tile's avatar takes its
  initials from the tile's name when it has one, else from your username, as
  your own avatar does everywhere else; never "YO" (2026-12-02).
- **Focus**: the last tile of the strip.
- **Alone in the call**: your tile fills the call area, as `calls.md` 4.4 says.
- It is never on the stage while anyone else is present, and it cannot be pinned.
- Your camera picture is mirrored; everyone else's never is.
- Your tile shows your own speaking ring too: it is the quickest check that your
  microphone works. **When you speak while muted**, the notice line under the
  status line says `You're muted` for 3 seconds, at most once a minute. This
  needs only the local microphone level and never leaves the device.

## 6. Focus layout, pinning and screen share

### 6.1 Focus

**The strip is a row above the stage, on every width** (the maintainer's
decision, 2026-10-02: the speaker or the pinned person in the middle, everyone
else on top). Its tiles are 104 × 78 pt on Compact and 160 × 90 pt elsewhere;
the stage takes the largest tile of an allowed shape that fits under it.

**Who is on the stage** is one shared rule,
`lakko-ui-rules::call_group::call_stage`: the pinned person; else the person
holding the floor; else whoever held it most recently; else the first person
sending a picture; else the first other person. This device's own tile takes
the stage only when nobody else is in the call.

The strip scrolls — it is the one place scrolling is allowed, because its tiles
are secondary and the stage never moves when it scrolls. Tiles scrolled out of the
strip are off screen for section 7.4.

### 6.2 Pin and unpin

The maintainer's decisions, 2026-10-11, after a live five-person call in which
nobody could find how to pin.

**One rule on every client: pinning and unpinning happen only through the
pin button.** A tile is never itself the pin control, in the grid, in the
strip or on the stage: a press anywhere on a tile pinned people by accident.

**Three states.** *Nobody pinned*: the stage follows the speaker (6.1).
*Pinned*: the stage holds that person whoever speaks. *The pinned person
leaves*: the pin is cleared and the stage goes back to the speaker; the
layout stays as it is.

**The control.**

- **The button.** Every other person's tile has a round pin button in its top
  right corner, in the style of the other tile overlays: on grid tiles, on
  strip tiles and on the stage tile. On the pinned tile it is **always**
  shown, filled, and a press on it unpins.
- **Web, with a pointer.** The button is shown while the pointer or the
  keyboard focus is on the tile. It is at least 32 px; on a strip tile it may
  be smaller, never under 24 px. A keyboard reaches it with Tab.
- **Touch (iOS, Android, and the web on a touch screen).** There is no hover,
  so a tap on any tile, grid or strip, shows that tile's controls for about
  3 seconds: the pin button in the same corner, 44 pt. That tap does nothing
  else; in particular it never pins. A tap anywhere else, or the time running
  out, hides them. Tapping the button pins. On iOS and Android the staged
  pinned tile carries a persistent `Pinned` chip with the same glyph, and a
  tap on the chip unpins. Nothing needs a long press.

**What a pin does.**

- Pinning from the grid switches to Focus with that person on the stage.
  Unpinning leaves the layout as it is: Focus stays, and the stage returns to
  the speaker. The layout button still leads back to the grid, and from Focus
  it unpins too.
- **One pin at a time.** Pinning someone else moves the pin.
- A pin is local to the viewer. Nobody else learns that they were pinned.
- Pinning asks the call server for the larger picture of that person
  (section 7.6: the pinned person or the stage counts as the large tile).
- This device's own tile has no pin button: it is never on the stage while
  anyone else is present (5.3).
- The button is named from the catalog, `Pin Anna` / `Unpin Anna`, and
  reports its pressed state. A swipe that turns the page is not a tap.

### 6.3 Screen share (receiving)

Sending is specified in [`screen-share.md`](screen-share.md), which also fixes
one share at a time per call (2026-10-25). What a receiver sees:

- A shared screen is **its own tile**, separate from the person's camera tile.
  The person stays in the grid or strip with their camera; the share is labelled
  `Anna's screen` and carries a screen glyph instead of a mic glyph.
- **A new share goes to the stage**, switching the layout to Focus — unless the
  person has pinned someone. A pin is an explicit choice and wins; in that case a
  chip on the stage says `Anna is sharing their screen` with a `View` button.
- When the share stops, the layout goes back to what it was before it started.
- One share at a time: a new share stops the one before it and takes its
  place on the stage (`screen-share.md` section 4).
- On the stage a share can be zoomed (pinch on touch, `+` / `-` on web) and
  panned; the zoom resets when it leaves the stage.

## 7. Tile states

A tile has one **picture state** and any number of **badges**. The picture state
is what fills the tile; the badges sit in the name strip along the bottom.

### 7.1 Picture states

| State | What fills the tile | How it differs from its neighbours |
|---|---|---|
| **Video** | The person's picture | — |
| **Camera off** | The person's tone colour, initials in a circle centred (64 pt on Compact, 88 on Wide) | No video glyph anywhere. This is the only state that means "the person chose this" |
| **Video paused** | The last frame received, blurred and darkened; a small `pause` glyph in a video-camera outline at the top left | Never the initials circle. Section 7.4 |
| **Waiting for video** | The tone colour, a video glyph, a small spinner | A tile just scrolled or paged into view whose picture has not arrived yet |
| **Reconnecting** | The last frame (or the initials), darkened, a spinner and `Reconnecting...` centred | Section 8.2 |
| **Left** | The initials, faded to 40 %, and `Left` centred | 2 seconds, then the tile goes |
| **Screen** | The shared screen, uncropped, on black | Section 6.3 |

### 7.2 Badges (name strip)

The strip is a scrim along the bottom edge (`--call-scrim`, as today) with, in
this order: mic-off glyph · name · connection glyph · pin glyph. Anything that is
in its normal state is absent — the strip of a healthy, unmuted, unpinned person
is only their name.

- **Muted**: a mic-off glyph in the danger colour, at the start of the strip. The
  mic-off disc over the middle of the tile (web today) goes: it covers the face,
  and the strip already says it.
  The same glyph, in the same colour, stands after the person's name in the
  participants list. **Where the state comes from** (2026-11-07): each person's
  device says whether its own microphone is on, end-to-end encrypted, in the
  same call message that carries its camera state, when the person mutes or
  unmutes, when it connects, and when someone joins (in a one-to-one call, once
  the call connects and on every change). A remote tile shows no mark until that
  person's device has said it is muted, and keeps the last state it heard. The
  message changed form on that date for every client at once (no deployment to
  stay compatible with): a device built before it and one built after it do not
  exchange camera or microphone state at all. Before this the mark was drawn
  only on your own tile: a remote person was created unmuted and nothing ever
  changed it (seen on a live group call, 2026-11-07).
- **Name**: one line, truncated with an ellipsis. On tiles narrower than 150 pt
  the first name only.
- **Connection**: shown only for **Fair** or worse, as a small signal glyph with
  one, two or three bars in the warning (fair) or danger (poor, bad) colour. A
  good connection shows nothing: a dot on every tile says nothing and costs
  attention. And it is shown **only when measured** (section 10); until each
  client measures remote connections the glyph is absent, never a constant.
- **Pinned**: a pin glyph at the end.

The connection glyph describes what **this device** receives from that person —
the only thing it can measure. So its spoken and tooltip text is
`Anna's video and audio are arriving poorly`, not a claim about Anna's network.

### 7.3 Speaking

- **The ring**: a 3 pt accent-coloured border inside the tile edge (so the tile
  does not change size), with a soft outer glow. On a camera-off tile the initials
  circle also gets a ring that swells with the voice level in **three steps**, not
  continuously, so it reads as a pulse rather than a flicker.
- **The glyph**: three small bars beside the name in the strip, their heights
  following the level in the same three steps. The glyph is what makes speaking
  readable without colour; the ring is what makes it findable at a glance.
- **Timing**: on after 200 ms of speech, off after 800 ms of silence (chosen, not
  measured). This smoothing is separate from the 1.5-second promotion onset of
  5.2: the ring may flicker on for a cough, a tile never moves for one.
- **What counts as speech**: a level well above that person's own noise floor
  (three times it, within fixed bounds), not above one number for everyone. A
  quiet microphone in a quiet room and a loud one in a noisy room both light the
  ring for a voice and neither lights it for the room. Every level is on one
  scale whatever it was read from: the root mean square of the decoded samples
  over about a tenth of a second. The floor falls towards a quieter reading by
  at most half per 100 ms and climbs towards steady sound by a tenth a second,
  both per unit of time, so how often a client reads a level changes nothing.
- **One rule for the three clients.** The ring, the floor of 5.2 and the noise
  floor above are `lakko-ui-rules::speaking` (`SpeakingTracker`), on both FFI
  surfaces, with every number in this section and the 1.5-second onset as its
  constants. It replaced three hand-written copies (TypeScript, Swift, Kotlin)
  that had drifted: the fall of the noise floor was per reading on web and
  per unit of time on iOS and Android. Its decisions are integer arithmetic on
  whole milliseconds and on levels converted once to whole units, so no
  platform's floating point can make two clients disagree. What stays on each
  client is reading the level, the loop that reads it and the call log. This
  device's own person has a ring and never holds the floor; a muted person has
  neither.
- **Latency is expected**: the level is computed from audio that has already been
  received, decrypted and decoded, so the ring trails the voice by a few hundred
  milliseconds. That is acceptable and must not be "fixed" by using a level the
  server supplies (section 10).
- **Reduced motion**: the ring is on or off, never pulsing, and the bars are
  static at full height while speaking.
- More than one person speaking: every one of them gets the ring. Only the
  promotion rule picks one.

### 7.4 Video paused, and why it must not look like camera off

Once video pausing exists (section 10, the receiver asking the call server not to
send a picture it is not showing), a tile can be without a picture for a reason
that has nothing to do with the person:

- **Off screen** — on another page, or scrolled out of the strip. Nobody sees
  these tiles, so their look matters only at the moment they come back: they show
  *waiting for video* until the first frame arrives, then cross-fade to it.
- **Paused to save bandwidth** — this device or the server decided the connection
  cannot carry every picture. The tile shows *video paused*: the last frame,
  blurred, with the pause glyph. Long press / hover explains it:
  `Video paused to keep the call smooth. It will come back when the connection
  improves.`

The camera-off look (initials, no video glyph) is reserved for a person who
turned their camera off, which this device knows from that person's own camera
signal. A person whose picture this device stopped receiving has **not** turned
their camera off, and showing initials would tell the room something false about
them.

Two more cases fall into *video paused* rather than camera off:

- The camera signal says on, but no frames have arrived for 3 seconds (chosen,
  not measured) while the person is still in the call.
- This device's own connection is **Poor**: it may pause every tile except the
  stage and the active speaker. The notice line then says
  `Some videos are paused to keep the call smooth.`

### 7.5 A picture that stands still, and its lighter copy

A person whose camera is on sends two copies of their picture: the full one and
a much lighter one (a quarter of the size). Every viewer receives both. When the
connection drops packets for a moment, the full picture cannot be repaired in
that moment and would stand still for about a second, then play the late second
fast. The lighter copy is repaired several times faster.

So the rule, the same on web, iOS and Android:

> **A person's picture never stands still while a lighter copy of it is
> arriving.**

- A tile shows the full picture by default, and always when the person sends no
  lighter copy.
- When the full picture has shown no new frame for **150 ms** and the lighter
  copy showed one within the last **250 ms**, the tile shows the lighter copy.
- The tile returns to the full picture once it has played without a gap longer
  than 150 ms for **1 second**. A gap inside that second starts the second
  again. The wait also keeps the fast catch-up playback off the screen.
- When a tile first appears and the full picture has shown nothing for
  **1.5 seconds** while the lighter copy plays, the tile shows the lighter copy
  rather than staying empty.
- When both stand still, the tile keeps what it shows. If that lasts 3 seconds
  the tile becomes *video paused* (section 7.4).
- After the app or the page was in the background, a tile starts again on the
  full picture.

**No visible indicator.** The switch is a hard cut in the same box with the same
crop: no fade, no badge, no label, no change to the name strip or the connection
dot. The person sees a picture that gets softer for a moment and then sharp
again, and nothing announces it. Screen readers are told nothing either: the
person on the tile has not changed. The lighter copy is never a separate tile,
never counted as a participant and never chosen for the stage on its own.

All four numbers are chosen, not measured. They and the rule itself are written
once (`crates/lakko-ui-rules`, `layer_display`) and every client asks that one
rule, so the three clients switch at the same moments. A tile reports each frame
it presents and looks at the clock every 50 ms so that a picture that stopped is
noticed without a frame arriving. Each client also counts, per person, how often
and for how long the lighter copy was shown and how long a picture stood still
on screen; the counts go to the call's diagnostic log only.

### 7.6 Which picture a tile shows, by people and by size

A person whose camera is on sends up to three copies of their picture: the
**full** one (720p), a **middle** one (half the size, 360p) and the **light**
one of 7.5 (a quarter, 180p). The middle copy is sent only from three people
in the call on. A viewer's device asks the call server for the one copy that
suits each tile, and the server stops sending the others, so a call of many
people does not carry a full picture per person to every device.

The rule, the same on web, iOS and Android:

| The call and the tile | Picture shown |
|---|---|
| Two people in the call (one other person), at any size | Full |
| Three or more people; the pinned person or the stage of the focus layout, drawn at least 960 pixels wide | Full |
| Three or more people; a tile drawn narrower than 240 pixels (a filmstrip thumbnail, a crowded grid on a phone) | Light |
| Three or more people; any other tile, a pinned or stage tile narrower than 960 pixels included | Middle |

- **Pixels are the device's own**, not points: a tile 200 points wide on a
  3x phone is 600 pixels and shows the middle picture, the same tile on a 1x
  laptop is 200 pixels and shows the light one. That is the size a picture
  is actually stretched over.
- **People** counts everyone in the call, this device's own person included.
- A tile on another page of the grid, which nobody sees, is outside this
  rule: the rule is asked about a tile that is drawn. Open for the
  maintainer: such a tile asking for the light picture alone (the call
  server supports it).
- The light copy keeps arriving beside whichever picture a tile shows, and
  the rule of 7.5 is unchanged: when the picture a tile shows stands still,
  the tile shows the light copy until the picture plays again.

**What a person sees when a tile changes size** (a pin, the layout switch, a
window resize, a rotation, a third person joining): the tile keeps the
picture it has until the first frame of the new one arrives, then cuts to it
in the same box with the same crop. Until then, if the old picture has
already stopped, the light copy fills in under 7.5. The new picture starts
at a full frame the sender is asked for, which normally takes a fraction of
a second. No spinner, no badge, no label and nothing for a screen reader:
the person on the tile has not changed, only how sharp they are.

**Not a pause.** A tile showing the middle or the light picture is in the
*Video* state of 7.1, not *Video paused* (7.4): the person is seen moving.

The two thresholds (960 and 240 pixels) and the count (three people) are
chosen, not measured. They and the rule are written once
(`crates/lakko-ui-rules`, `call_group::tile_video_quality` and
`middle_sender_wanted`) and every client asks that one rule, so the three
clients ask for the same picture for the same tile. A client re-asks when a
tile's width crosses a threshold or the people count crosses three, sending
the whole set of its tiles at once, and should let a resize settle (a few
hundred milliseconds, the client's own choice) before it does, so dragging
a window edge does not ask for a full frame on every step.

Built so far: the rule, and the call server's side of it. No client asks
yet: until one does, every tile is sent the full and the light picture, as
before.

## 8. Call-level connection states

`calls.md` 4.3 ends a group call on any lost connection, because the transport
cannot resume a session. This section is the target once it can; until then the
`calls.md` behaviour stands.

### 8.1 This device

| State | Status line | Notice line (under it) | Tiles | Controls |
|---|---|---|---|---|
| **Reconnecting** — the connection dropped and the device is resuming the same session | `Reconnecting...` | `Your connection dropped. Getting you back.` | Keep their last picture and state, darkened slightly; no promotions, no swaps | All usable; a mute or camera change is applied when the connection is back |
| **Rejoining** — resuming failed and the device joins the call afresh | `Rejoining the call...` | `Joining the call again. This can take a few seconds.` | Cleared to *waiting for video*, then refilled as people are re-learnt, in their old order where they are the same people | All usable |
| **Failed** | `Couldn't reconnect` | — | Frozen | Replaced by two buttons: **Rejoin** and **Leave** |

Timing (chosen, not measured): up to 10 seconds of *Reconnecting*, then up to 20
seconds of *Rejoining*, then *Failed*. The running time keeps counting through
both, because the call did not end.

*Reconnecting* and *Rejoining* are different words because they promise
different things: the first keeps everything, the second starts over and may
briefly show empty tiles. Using one word for both would make the second look
like a bug in the first.

Rejoining is a new admission to the call. The encryption chip goes away while it
runs and comes back only when the call's encryption is armed again (`calls.md`
section 5): the chip never stays up across a rejoin on the strength of the old
session.

### 8.2 Someone else

A remote person whose connection dropped but who has not yet been removed by the
server shows the *reconnecting* picture state on their tile, for as long as the
server says they are within their grace period. When the grace ends their tile
goes through *left*. Their name is announced politely as `Anna is reconnecting`.
This state must come from the server (section 10); a receiver guessing it from
missing frames would show `Reconnecting...` for someone who simply turned their
camera off with a bad signal, which is the confusion 7.4 exists to prevent.

## 9. Edge cases

- **Only you**: your tile fills the call area (`calls.md` 4.4). No layout switch,
  no page dots. The status line counts 1.
- **Everyone camera off**: the same grid with initials. Speaking is then the only
  motion on screen, which is what the ring is for. Focus has nothing to put on the
  stage and is drawn as Grid.
- **50 people**: Compact shows 6 per page over 9 pages (`1 / 9`); Wide 16 per page
  over 4 pages. Page 1 is what 5.1 says, so the people talking are on it. Only one
  page of pictures is received. The participants list (overflow menu) gains a
  search field once the call has more than 16 people, and a person in the list
  has `Show` (jump to their page) in their row.
- **Unresolved name**: the tile says `Participant` and shows a generic person
  glyph instead of initials (a `P` would look like someone called Pat). Two
  unresolved people are told apart by tone colour. They are **not numbered**:
  `Participant 3` becomes wrong the moment someone before them leaves.
- **A name typed for the call** (`calls.md` 4.1, 2026-11-07) labels the tile
  on every device, ahead of the viewer's own name for a contact; when it
  changes mid-call the strip and the spoken label change with it, without an
  announcement.
- **Long names**: truncated in the strip; the full name is in the spoken label and
  the pin button's name.
- **Text size**: at the largest accessibility text sizes the strip grows to two
  lines at most and the minimum tile width of 4.2 drops a column. The strip never
  covers more than a third of the tile.
- **Rotation**: the grid re-lays in place with the 4.4 slide. The page shown
  stays the same page.

## 10. Data and platform work this needs

| Need | Why |
|---|---|
| A **local speaking level** per remote participant, computed on the receiving device from decoded (post-decryption) audio, at ≥ 10 samples a second | Sections 5 and 7.3. Web: an audio analyser on the played stream, then the growth of `totalAudioEnergy` over `totalSamplesDuration` in the receiver's statistics; both are of decoded audio and on one scale, and a path with no reading, or stuck at exactly zero, falls through to the other. Not the level on a receiver's synchronization sources (where the header extension below is negotiated it is the sender's byte, readable and writable by the call server) and not the statistics' `audioLevel` (an engine-defined peak, not on that scale); both are only printed in the call log |
| The **same level for this device's own microphone** | 5.3: your own ring, and `You're muted` |
| **No audio-level RTP header extension** (RFC 6464) negotiated in either direction, and a check that keeps it out | It carries the speaking level in clear to the call server, which would hand the server exactly what section 1 says it never learns. **Enforced by the call server since 2026-10-12**: until then it accepted the extension from every publisher, offered it to every subscriber and relayed the value (found in its own log of an offered track, `[audio] 1:ssrc-audio-level`). It now leaves the extension out of every answer and offer, so no client sends it, and carries no such value between peers (`services/sfu/README.md`, "Header extensions"; `docs/security/calls.md` C-39). No client asks for it; a client reading a receiver's synchronization sources finds no level there. Host-tested, not yet seen against a browser or a native client |
| A **per-participant receive quality** from inbound stats (loss, jitter, freeze counts per person) | 7.2. Until it exists the remote connection glyph is absent — and the constant `good` of today is removed |
| A **server-announced "peer reconnecting"** with the grace period | 8.2 |
| A **session resume** for this device, and a clean re-admission path | 8.1. Today a lost connection ends the call (`calls.md` 4.3) |
| **Video pause / resume per track**, sent by the receiver to the call server, plus a preferred simulcast layer by tile size | 4.5, 6.1, 7.4. The server already selects simulcast layers by bandwidth; asking per track by visibility does not exist |
| The **remote person's microphone state** (muted or not) | 7.2. Carried, end-to-end encrypted, beside the camera state: in a group call in the sealed relay media-state message (`lakko_contacts::media_state`, version `0x02` only), in a one-to-one call in the call-signalling `MediaState` body (`lakko_calls::signaling`, field 18). Built 2026-11-07 in the core, both FFI surfaces and the web client; iOS and Android to follow. Never inferred from silence: a quiet room and a muted microphone look the same in the audio |
| A way for the receiver to tell **"not sent to me"** from **"camera off"** | 7.4. Camera off is already signalled by the person themself (the call media-state signal); "not sent" has to come from the server or from this device's own pause request |
| **Join order** as a stable roster property | 4.4, 5.1 |
| **Which track is a screen** and whose it is | 6.3. The per-stream index already separates a screen from a camera in the media key (ADR-0035); the roster must expose it |
| **One shared speaking rule**, `lakko-ui-rules::speaking` (built 2026-10-12, core and both FFI surfaces) | Section 7.3 and the floor of 5.2. Input: one level per person per reading (or none), the mute state, the roster order, this device's own person, the clock; output: whose ring is on, who holds the floor, when each person last held it, and the threshold in force per person for the call log |
| **One shared layout-and-slot rule**, in `lakko-ui-rules` beside the existing call rules | Section 5 is exactly the kind of rule that drifts when written three times. Input: the roster with speaking, camera, share, pin and join order, the call-area size, the clock; output: layout, page cap, cells and the slot assignment with the hysteresis state |

## 11. Changes to `calls.md`

| `calls.md` says | This spec says | Why |
|---|---|---|
| 4.4: whenever someone else sends video, a large tile shows them above the grid | Grid is the default; the large tile exists in Focus, which comes from a pin, a screen share or the person's choice | Now that the grid fills the screen, every camera is already large. An automatic large tile that follows "first with video" (the rule's real behaviour, since `speaking` is never set) takes half the screen for one person and shrinks the rest for no reason the room agreed on. The rule itself survives unchanged inside Focus |
| 4.4: the grid keeps roster order and never reorders | Unchanged while everyone fits. With pages, the section 5 rules may bring a speaker onto page 1 by swapping one tile | Someone on page 4 talking for five minutes with nobody able to see them is worse than one cross-fade |
| 4.4: `Peer` is the last-resort name | `Participant`, with a person glyph instead of initials | `Participant` is what the clients already render, and `Peer` is a protocol word the design system's copy rules keep off the screen |
| 4.3: no `Reconnecting...` on a group call | Reconnecting and Rejoining exist, once the transport can resume (section 8) | Section 8 is a target; `calls.md` 4.3 stays true until the transport changes |
| 9: screen sharing out of scope | Receiving a share is designed here; sending stays out | The grid had to decide where a share goes; deciding it later means moving tiles again |
| (Built behaviour, not text) a tap on a tile pins it | Only the pin button on the tile pins and unpins (section 6.2); a tap on a tile, on touch, only shows the tile's controls, the pin button among them | A press anywhere on a tile that silently pinned it was not found by anyone looking for how to pin, and pinned people by accident |

`calls.md` section 4.4 will point to this document for the grid; that edit is
not made in this change.

## 12. Accessibility

- **Each tile is one element** with a composed label, in this order and with
  only the parts that apply: name, `speaking`, `muted`, `camera off` or
  `video paused`, connection (`poor connection` / `weak connection`),
  `pinned`, `sharing screen`. For example: `Anna, speaking, camera off, poor
  connection`. Your own tile starts with `You,`.
- The tile's actions (Pin / Unpin) are exposed as accessibility actions (iOS
  custom actions, Android `customActions`) and, on the web, are the pin button
  of section 6.2, a real button in the keyboard order, so no gesture is the
  only way in.
- **Speaker changes are not announced**: in a busy call that is a constant
  stream. The label updates, so moving to a tile reads the current state. Joins,
  leaves, reconnects and a new screen share are announced politely, no more than
  one announcement every 2 seconds.
- **Not colour alone**: speaking has the bars glyph as well as the ring; muted,
  connection and pause each have a glyph; *left* has a word.
- **Reduced motion** (all three platforms' system setting): no slides, no pulse,
  cross-fades only (4.4, 5.2, 7.3).
- **Touch targets**: on a touch screen the pin button and the page-dot
  buttons are at least 44 × 44 even when drawn smaller. Page dots on the
  natives are one 44 pt high hit area split left / right.
- **Focus order** (keyboard, switch control): status line, layout switch, tiles
  in reading order of the current page, page indicator, control bar.

## 13. Cross-platform shape

Identical on all three: the two layouts and when each is the default, the table
of 4.2, the page caps, tile shape clamping, the ordering and stability rules of
section 5 (one shared rule), every tile state and badge and its words, section 8's
states and words, and the spoken labels.

Platform idiom, and only this:

| | iOS | Android | Web |
|---|---|---|---|
| Pin control (6.2) | Tap the tile (grid or strip), then its pin button; `Pinned` chip unpins | Tap the tile (grid or strip), then its pin button; `Pinned` chip unpins | Pin button on hover / focus; on a touch screen, tap the tile, then its pin button |
| Change page | Swipe | Swipe | Edge arrows, `Page Up` / `Page Down`, dot buttons |
| Layout switch | Overflow menu (Compact) / top-right button (Regular) | Same | Top-right button |
| Pin feedback | Light haptic | Light haptic | None |

## 14. Out of scope

A floating picture-in-picture window; muting someone
else for everyone (a group-admin action, not a layout one); reactions and raised
hands on tiles; captions; audio rooms with hundreds of listeners (a different
product shape, ADR-0010 territory); virtual backgrounds.

## 15. Open questions for the maintainer

1. **Phone page cap: 6 or 9?** 6 keeps faces readable; 9 shows more people and
   is what some messengers use. The spec says 6.
2. **An audio-only density.** When nobody sends video, circles in a 3 × 4 grid
   would fit 12 people on a phone page. It makes the layout jump when the first
   camera turns on. Worth it?
3. **Hide self-view.** Should the person be able to take their own tile out of
   the grid (it is still sent)? Many people ask for it on long calls.
4. **Share versus pin.** Closed 2026-10-25: the pin wins and the share is offered
   by a `View` chip (`screen-share.md`).
5. **Maximum call size.** Is there a product cap on participants? The 50-person
   case is designed, but nothing states what the call server is meant to carry.
6. **The stability numbers** (1.5 s onset, 10 s stay, 3 s between swaps, 3 s
   stage hold, 60 s recent-speaker memory) are guesses to tune on a real call.
   Who runs that tuning, and on which call size?
7. **`You're muted`** uses the microphone level while muted. It never leaves the
   device, but the microphone is being read while the person believes it is off.
   Acceptable, or opt-in?
8. **Remote quality meaning.** What this device can measure is how a person's
   media arrives here, which mixes their network and ours. Is that worth showing
   per tile, or should only this device's own connection be shown?
