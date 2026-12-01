<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# Camera background in calls — UX spec

Written 2026-11-07. People in video calls asked for what Zoom has: a blurred
room, or a picture behind them. Nothing of the kind exists on any client today.

The maintainer's decisions, 2026-11-07:

- **What is offered:** blur (light and strong), a set of built-in backgrounds,
  and the person's own photo.
- **Where the choice lives:** on this device, until the person changes it. It is
  not synced to the account's other devices and never sent to anyone: the others
  see the result, not the setting (the rule of the noise suppressor,
  [`calls.md`](calls.md) section 4.1.3).
- **How the person is cut out of the picture:** one segmentation model run by
  Lakko's own code on every client (web, desktop, iOS, Android); the platform
  engines (Apple Vision, Google ML Kit) are the fallback if the result is not
  good enough. The engine is the ADR's subject, not this spec's: nothing in this
  spec depends on it.

The maintainer's decisions, 2026-12-01:

- **The six code-drawn built-ins are replaced by twelve picture presets**
  (section 5): Office, Library, Kitchen, White wall, Blue wall, Brick wall,
  Beach, Lake, Forest, Park, Santorini terrace, Santorini patio. A preset is
  drawn exactly like an own photo; only where the picture comes from differs.
- **The horizontal strip is replaced by a grid with `More`** (section 2.1):
  nobody saw that the strip scrolled.
- **A selected picture comes fourth**, right after `None`, `Blur` and `Strong
  blur`, so it is always in the row the collapsed picker shows.
- **In a narrow window there are no picture backgrounds** (section 2.4): only
  `None`, `Blur` and `Strong blur`. On iOS and Android the rule is the window
  width (an iPad and the iPhone Duo's inner screen keep pictures, a phone and
  a folded Duo do not); computers keep the full picker.
- **The choice is filed under the signed-in account on this device** on every
  client (it was per browser on web and per phone on Android), and own photos
  are sealed under the device key on every client (they were plain files on
  iOS) (section 8).

## 1. What the person gets

A person in a video call can replace what is behind them with one of:

| Choice | What the others see |
|---|---|
| `None` | The camera as it is. The default |
| `Blur` | The room blurred enough to keep its colours and hide its details |
| `Strong blur` | The room blurred so that nothing in it can be told apart |
| A preset | One of twelve pictures that ship with Lakko (section 5) |
| `Your photo` | A picture the person chose from their own library |

The person stays sharp in front of it. The edge around hair and hands will not
be perfect; nothing here promises that it is.

## 2. Where it is chosen

### 2.1 In a call

The call's Settings sheet ([`calls.md`](calls.md) section 4.1) gains a section
headed `Background`, under `Sound` and above the device lists:

```
Background
  [ preview of my camera, as the others see it ]
  ( None ) ( Blur ) ( Strong ) ( img ) ( img ) ( img )
                                                  More v
  The others see this behind you. It stays on this device.
```

Expanded (after `More`):

```
Background
  [ preview of my camera, as the others see it ]
  ( None ) ( Blur ) ( Strong ) ( img ) ( img ) ( img )
  ( img )  ( img )  ( img )    ( img ) ( img ) ( img )
  ( img )  ( img )  ( img )    ( my )  ( my )  (  +  )
                                                  Less ^
  The others see this behind you. It stays on this device.
```

- **The preview** is the person's own camera with the chosen background, at the
  sheet's width, 16:9, **not mirrored**: it shows exactly the picture the others
  receive. (The self-view tile on the call screen stays mirrored as it is today,
  background included, as in every other messenger.)
- **The grid** is made of round-cornered square tiles, **six per row**, never
  scrolling sideways. The order is one rule written once in the core
  (`background_picker_tiles`, ADR-0089 amendment of 2026-12-01): `None`,
  `Blur`, `Strong blur`, the twelve presets in the order of section 5, the
  person's own photos (newest first), then `+` (`Add photo`) as the last tile.
  **When the selected background is a picture** (a preset or an own photo),
  that picture comes fourth, right after the three fixed tiles, and the other
  pictures keep their usual order; with `None` or a blur selected the order
  is the usual one. The same order holds collapsed and expanded.
- **The order holds while the sheet is open** (maintainer, 2026-12-01). It is
  taken from the background stored when the sheet opens and does not change
  until the sheet closes: picking a tile only moves the selection ring, and
  a picked picture comes fourth the next time the sheet opens. The own photos
  still follow the device while the sheet is open: a photo removed from the
  menu leaves its place and the tiles after it close up; a photo just added
  appears where the core puts the newest photo, right after the twelve
  presets (behind the picture that was selected when the sheet opened, which
  stays fourth), so it is selected but may lie outside the collapsed row and
  is seen in the preview.
- **Collapsed and expanded.** The sheet always opens with the grid collapsed
  to its first row: `None`, `Blur`, `Strong blur` and three pictures. Under
  the row a text button `More` expands the grid to every tile, six per row;
  under the expanded grid the same button reads `Less` and collapses it to
  the one row. Nothing else expands or collapses the grid. A selection that
  is not in the shown row is seen in the preview above. The button
  (maintainer, 2026-12-01) sits directly under the grid, its text no further
  below the last row of tiles than one row sits below the other, at the
  grid's trailing edge (right in a left-to-right language, left in a
  right-to-left one); its touch target extends downward, never over a tile.
  It reads `More` followed by a small chevron pointing down, and `Less` with
  a chevron pointing up (the Lakko icons `chevron-down` and `chevron-up`);
  the chevron is decoration and is not read by screen readers. It is drawn
  like the sheet's other text buttons in the accent colour, never
  underlined like a link.
- **Tile size.** The six tiles of a row fill the section's width with an 8 pt
  (8 px) gap between them, at every width, on every client; they shrink with
  the width and are never fewer than six to a row. On the narrowest phone
  Lakko supports (320 pt wide) a tile is about 40 pt; no minimum beyond that
  is needed (chosen, not measured). On a wide sheet a tile is at most 96 pt
  and the row starts at the leading edge (chosen).
- The selected tile carries the selection ring of the design system and is
  read as selected by the screen reader. `None`, `Blur` and `Strong blur` are
  drawn as a crossed circle and two blurred swatches, with their names under
  them; a preset tile shows its small picture, with no name under it (the
  name is its spoken label).
- **A tap applies at once**, to the preview and to what the others see, without
  renegotiating the call and without a gap the person must wait out. There is
  no Save button. The choice holds for every later call on this device.
- **The section is in the sheet on every call kind** (one-to-one, group, link
  call), voice calls included.

### 2.2 Choosing before anyone sees you

A video call starts with the camera on ([`calls.md`](calls.md) section 3.2), so
the first time someone wants a background the others may already have seen the
room. Two things answer that:

- The choice holds across calls, so it is set once.
- **With the camera off, the sheet still shows the preview.** Opening the
  `Background` section with the camera off starts the camera for the preview
  only: nothing is sent, the camera button stays off, and the preview carries
  the line `Only you see this. Your camera is off.` Closing the sheet stops the
  camera again. The person picks a background, closes the sheet, and turns the
  camera on with the background already applied.

A voice call works the same way: pick, close, press the camera button.

No section of the app's own Settings carries the picker in this version; a
person who wants to set it without a call can start a call and keep the camera
off. Revisit if people ask for it.

### 2.3 Their own photo

`+` opens the platform's photo library picker, the same one the profile photo
uses ([`profile-screen.md`](profile-screen.md)); there is no other way to read
a photo from the library. After a pick:

- The photo is added to the grid and selected at once (so it moves to the
  fourth tile).
- It is stored on this device only, scaled down so its longer side is at most
  1920 pixels. It is never uploaded anywhere and never sent as a file: the
  others receive only the camera picture with the person in front of it.
- It fills the picture edge to edge, cropped from the centre when its shape
  differs from the camera's. No crop editor in this version.
- At most twelve own photos are kept. Adding a thirteenth removes the oldest one
  that is not selected.
- Long-press (touch) or right-click (web, desktop) on an own photo offers
  `Remove`, with no confirmation (the photo is still in the person's library).
  Removing the selected one selects `None`.

A picked file that cannot be read as a picture leaves the grid unchanged and
shows under it: `This photo can't be used. Try another one.`

### 2.4 In a narrow window (added 2026-12-01, amended the same day)

The maintainer's decision of 2026-12-01: **in a narrow window the `Background`
section offers only `None`, `Blur` and `Strong blur`**, one row of three
tiles. No presets, no own photos, no `Add photo` tile and no `More` button. A
stored picture choice (a preset or an own photo) **reads as `Blur`** there, so
it still hides the room; the stored value itself is kept, not rewritten. A
wide window keeps the full picker of section 2.1 and the own photos of
section 2.3.

Amended the same day (maintainer): on iOS and Android the rule is the
window, not the device. It is the wide rule of
[`navigation.md`](navigation.md) section 9.1, read from the same one place
per client: an iPad and the iPhone Duo's inner screen offer pictures; a phone,
a folded Duo and a narrow Split View or multi-window pane offer blur only. An
iPad was already allowed; what changes is the Duo's inner screen (it is an
iPhone by device idiom) and a narrow pane on a tablet (it now offers blur
only).

| Client | Pictures when |
|---|---|
| Web and desktop (`backgroundPicturesAllowed()`, `apps/web/src/calls/background-support.ts`) | Unchanged: not when the browser says it is mobile (`navigator.userAgentData.mobile`), nor when the main pointer is coarse (a finger) and the screen's shorter side is under 600 CSS px (`PHONE_SHORT_SIDE_MAX_PX`, chosen, not measured). An unknown fact reads as allowed. A computer with a mouse or trackpad, the desktop app included, always offers them |
| iOS (`BackgroundPictures.allowed`) | The window is wide: horizontal and vertical size class both `regular` (`navigation.md` 9.1). No longer the device idiom |
| Android (`backgroundPicturesAllowed`) | The window is wide: width size class `MEDIUM` or `EXPANDED` and height size class not `COMPACT` (`navigation.md` 9.1). No longer `smallestScreenWidthDp` |

Both axes count because a phone in a landscape call is `regular` (a large
iPhone) or `MEDIUM` (Android) wide but compact in height; width alone would
offer pictures on a phone turned sideways.

**The width changes during a call** (a Duo folds or unfolds, a pane is
resized): with a picture chosen, narrowing switches the camera to `Blur`
and widening back to the picture, at once and without stopping the camera;
the stored choice is untouched. An open Settings sheet is laid out again: the
picture tiles leave or come back, and while narrow the ring is on `Blur`. A
system photo picker opened from `Add photo` before the change still saves the
chosen photo; while the window is narrow it reads as `Blur`.

## 3. States

| State | What the person sees |
|---|---|
| `None` selected | The camera as it is. Nothing is processed |
| A background selected, working | The chosen picture behind them in the preview and on their self-view tile. No badge on the camera button, no indicator on any tile |
| A background selected, the camera off | Nothing is sent, as today. The choice is kept for when the camera comes on |
| A background selected, it is starting (the model loading on the first use in this app run) | The camera button shows its normal pressed state, but **no picture is sent** until the background is ready: the self-view tile shows the person's avatar with a small spinner, and the preview says `Preparing background...`. When it is ready the picture starts with the background already in it. The camera is never sent without the background while one is selected |
| The background failed (the model could not load, the processing stopped, or this device stays too slow to keep up) | The camera is turned off, as if the person had pressed the button, and a line appears on the call screen for a few seconds: `Background stopped working, so your camera was turned off.` The Settings sheet's preview shows the same line with the button `Turn on camera without background`, which selects `None` and turns the camera on. The selection itself is not changed silently: the person chose to hide the room, and only the person decides to show it |
| This device cannot run a background at all (no graphics support the processing needs) | The `Background` section is absent, rather than a picker that does nothing ([`calls.md`](calls.md) section 4.1) |

The failure state is the security-relevant one. Someone who blurred the room did
so to hide it; a background that silently falls back to the raw camera would
show the room at the worst moment. So the rule, on every client: **while a
background is selected, a frame the background was not applied to is never
sent.**

## 4. What it covers

- The camera picture **everyone** in the call receives, at every size (in a
  group call the camera goes out as several copies of different sizes; every
  copy carries the background, there is no size on which the room shows).
- The person's own self-view tile and the preview.
- **Not** a shared screen ([`screen-share.md`](screen-share.md)): a screen is
  sent as it is.
- **Not** what others send: each device processes only its own camera.

## 5. Presets

Replaced 2026-12-01 (maintainer). Until then this section specified six
abstract pictures drawn by code in the brand palette; they are gone, and a
stored choice naming one of them reads as `Blur`.

Twelve pictures of real-looking places, in this order:

| Id | Name |
|---|---|
| `office` | Office |
| `library` | Library |
| `kitchen` | Kitchen |
| `white-wall` | White wall |
| `blue-wall` | Blue wall |
| `bricks` | Brick wall |
| `beach` | Beach |
| `lake` | Lake |
| `forest` | Forest |
| `park` | Park |
| `santorini-terrace` | Santorini terrace |
| `santorini-patio` | Santorini patio |

- **Where they come from.** Generated by the maintainer with OpenAI's image
  tool on 2026-12-01; the maintainer's own pictures, in the repository under
  AGPL-3.0-or-later like the rest (`REUSE.toml` records the origin).
- **What ships.** `assets/call-backgrounds/<id>.jpg` (1672 x 941) and
  `<id>-thumb.jpg` (320 x 180), the same files in every client. The tile
  shows the thumbnail, cropped from its centre to the square tile.
- **How it is drawn.** Exactly like an own photo: it fills the picture edge
  to edge, cropped from the centre when its shape differs from the camera's
  (the same cover rectangle, the same blend behind the person). Only where
  the picture comes from differs: the app's bundle instead of the photo
  store.
- **Names.** Each has a name for the screen reader (`Background: Beach`,
  ...): the catalog string `call.background.name.<id>` inside
  `call.background.builtin_label`. The id list and its order come from the
  core (`background_preset_ids`), so no client writes it down.

## 6. Copy

| Where | Text |
|---|---|
| Section heading | `Background` |
| Hint under the grid | `The others see this behind you. It stays on this device.` |
| Tiles | `None`, `Blur`, `Strong blur`, the twelve names, `Your photo`, `Add photo` |
| Expand / collapse button | `More` / `Less` |
| Preview with the camera off | `Only you see this. Your camera is off.` |
| Starting | `Preparing background...` |
| Failure (call screen and preview) | `Background stopped working, so your camera was turned off.` |
| Failure button | `Turn on camera without background` |
| Unusable photo | `This photo can't be used. Try another one.` |
| Remove action | `Remove` |

No word about models, machine learning, AI or segmentation: the person needs to
know what the others see, not how.

## 7. Accessibility

Every tile is a button with a spoken name and a selected state; the grid is
reachable by keyboard (web, desktop: left and right arrows move through the
tiles in reading order, up and down move by a row, Enter or Space selects) and
by swipe (VoiceOver, TalkBack). `More` / `Less` is one button with an expanded
or collapsed state read by the screen reader; tiles hidden by the collapsed
grid are not reachable. The failure line is announced. The
preview carries the spoken label `Your camera as the others see it`.

## 8. Data this needs

| Need | Why |
|---|---|
| A stored choice, filed under the signed-in account on this device: `none`, `blur`, `strong-blur`, `builtin:<id>` (a preset), or `photo:<local id>`. Wiped with the account on the device. An unreadable value, or a preset id not in section 5, reads as `Blur` | Section 2.1: the choice holds across calls on this device. Per account because a `photo:` choice names one account's photo (2026-12-01; web stored it per browser and Android per phone until then) |
| A per-device store of up to twelve photos, sealed under the device key, behind the account's store gate (ADR-0077) and wiped with the account on the device | Section 2.3; a photo of the person's home is personal data. Sealed on every client (2026-12-01; iOS kept plain files until then) |
| The twelve preset pictures and thumbnails in each client's bundle | Section 5 |
| Whether the window is wide (iOS, Android: the one value of `navigation.md` 9.1) or the device a phone (web), decided on the device by one function per client and read again when the window changes | Section 2.4: a narrow window offers no pictures, and a stored picture reads as `Blur` there |
| A processing stage between the camera and every camera sender, with a state the call screen reads: off, starting, working, failed | Section 3. Sits before the camera copies and before the frame encryption, so the server and the encryption are not touched |
| Nothing on the wire, nothing on any server | The setting is never sent; the others receive an ordinary camera picture |

## 9. Out of scope here

A crop or position editor for own photos, video backgrounds, a picker in the
app's own Settings outside a call, light or appearance correction (Zoom's "touch
up"), avatars or masks in place of the face, syncing the choice or the photos
between the account's devices, and applying a background to anything but the
camera.
