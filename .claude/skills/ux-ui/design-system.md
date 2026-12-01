<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- SPDX-FileCopyrightText: 2026 Lakko Contributors -->

# Lakko design system

The single source of truth for how Lakko looks, is organised, and speaks
to the user, on web (SolidJS), iOS (SwiftUI) and Android (Compose). Read
it before touching any user-facing screen. `SKILL.md` owns the process
(states, honesty rules, cross-platform consistency); this file owns the
decisions.

Lakko is a private messenger. The UI must feel like a messenger first
(Telegram / Signal class), calm and trustworthy, never like a crypto
demo. The security is the product's foundation, not its interface.

## 1. Brand

- **Name**: Lakko. Never "lakko.me" in product UI (the domain is not the
  brand).
- **Colour**: indigo, one hue. The old lakko_me palette paired indigo with
  violet (`#764ba2`, and the violet corner of the old icon); violet is
  gone everywhere, replaced by dark indigo. Decided by the maintainer on
  2026-09-14 after comparing a dark-indigo and a light-indigo accent:
  **the accent is dark indigo `#3730a3`** in the light theme.
- **Logo**: the white script "L" on the brand gradient tile. Source files
  in `docs/brand/`: `lakko-icon-512.png` (app icon / favicon source),
  `lakko-icon-128.png`, `lakko-glyph-512.png` (the L alone, transparent,
  for compositing). The glyph is a raster cut from the original icon;
  before a store submission trace it to a vector. Use the tile as the app
  icon, favicon, PWA icon, and once on the auth screens. Do not repeat it
  in every header. Every app and notification icon (iOS light / dark /
  tinted, Android adaptive + monochrome + status bar, web favicon / PWA /
  maskable / apple-touch / push badge) is rendered from the glyph by
  `swift tools/brand/render-app-icons.swift`; change the composition
  there, never by hand in one client.
- **Gradient**: `linear-gradient(135deg, #312e81 0%, #818cf8 100%)`, dark
  indigo to light indigo. It appears on the logo tile and on the left
  brand panel of the auth screens, in both themes. **Never** a page, card,
  button or bubble background. Surfaces are flat.
- **Auth screen**: split layout. Left 600px: the gradient panel with the
  logo, one headline, one sentence. Right: a card with the form on a light
  indigo ground (`#eef2ff` light theme; `#4338ca` dark theme with a
  `#1e1b4b` card).
- **Type**: the platform system font (`system-ui` / SF / Roboto). A
  messenger should feel native on each device; no web font.

## 2. Tokens

Names are the web CSS variables; iOS and Android mirror them one-to-one
(`Color("surfaceBg")` asset / `LakkoColors.surfaceBg`). Never hardcode a
hex in a screen, always a token.

### Colour, light

| Token | Value | Use |
|---|---|---|
| `--surface-bg` | `#f6f7fb` | page / window background (cool-tinted white) |
| `--surface-elevated` | `#ffffff` | cards, panes, composer, dialogs |
| `--surface-sunken` | `#eef0f6` | search fields, incoming bubbles, code |
| `--surface-hover` | `#f1f2f8` | list-row hover |
| `--surface-selected` | `#e0e7ff` | selected list row / nav item |
| `--surface-border` | `#e4e7ef` | hairlines, input borders |
| `--surface-fg` | `#1a1d2b` | primary text |
| `--surface-muted` | `#6b7280` | secondary text, timestamps |
| `--surface-faint` | `#9aa1b1` | placeholders, disabled |
| `--accent` | `#3730a3` | primary actions, links, selected icon, outgoing bubble |
| `--accent-strong` | `#312e81` | primary button hover / pressed |
| `--accent-fg` | `#0f1220` | text on accent |
| `--accent-soft` | `#e0e7ff` | accent tint (unread badge bg, avatar tint) |
| avatar tints | indigo `#e0e7ff`/`#3730a3`, teal `#e0f2f6`/`#0f6f80`, slate `#e9ebf3`/`#46506e`, sand `#f6efe3`/`#8a5a17` | chosen by hash of the id; no violet |
| `--success` | `#22c55e` | delivered / connected |
| `--warning` | `#b45309` | recoverable warnings |
| `--danger` | `#dc2626` | destructive actions, errors |
| `--danger-soft` | `#fef2f2` | danger surface tint |
| `--danger-fg` | `#ffffff` | text on a filled danger button |

### Colour, dark

| Token | Value |
|---|---|
| `--surface-bg` | `#0f1220` |
| `--surface-elevated` | `#171b2e` |
| `--surface-sunken` | `#1f2439` |
| `--surface-hover` | `#1c2136` |
| `--surface-selected` | `#26295a` |
| `--surface-border` | `#2a3145` |
| `--surface-fg` | `#e6e9f4` |
| `--surface-muted` | `#9aa3bd` |
| `--surface-faint` | `#6c7590` |
| `--accent` | `#818cf8` (light indigo; dark indigo does not read on a dark ground) |
| `--accent-strong` | `#a5b4fc` |
| `--accent-fg` | `#0f1220` |
| `--accent-soft` | `#26295a` |
| avatar tints | indigo `#26295a`/`#a5b4fc`, teal `#12313a`/`#6fd0e0`, slate `#252a3d`/`#aeb6d0`, sand `#3a2f17`/`#e5b96b` |
| `--success` | `#4ade80` |
| `--warning` | `#f59e0b` |
| `--danger` | `#f87171` |
| `--danger-soft` | `#3a1f24` |
| `--danger-fg` | `#14080a` |

Theme switch: web `data-theme` on `<html>` (system / dark / light);
iOS and Android follow the system and expose the same override in
Settings > Appearance.

### Shape, space, type

| Token | Value |
|---|---|
| `--radius-sm` | 8px (inputs, buttons, chips) |
| `--radius-md` | 12px (cards, panes, dialogs) |
| `--radius-lg` | 18px (message bubbles) |
| `--radius-pill` | 999px (badges, avatars, pills) |
| `--space-1..8` | 4 / 8 / 12 / 16 / 20 / 24 / 32 / 40 px |
| `--text-xs` | 12px / 16 (timestamps, badges) |
| `--text-sm` | 13px / 18 (secondary, list previews) |
| `--text-md` | 15px / 22 (body, messages, inputs) |
| `--text-lg` | 17px / 24 (list titles, section titles) |
| `--text-xl` | 22px / 28 (screen titles) |
| `--text-2xl` | 28px / 34 (auth headline) |
| weights | 400 body, 500 labels / list titles, 600 headings, 700 only the auth headline |
| `--shadow-1` | `0 1px 2px rgba(16,20,40,.04), 0 1px 3px rgba(16,20,40,.06)` |
| `--shadow-2` | `0 8px 24px rgba(16,20,40,.12)` (dialogs, popovers) |
| control height | 40px desktop / 44px touch minimum |
| content max width | 720px for settings / forms; auth card 400px |

## 3. Components

One vocabulary, three implementations. Names are the web component
names; iOS / Android use the same names.

- **Button**: `primary` (accent fill, white text), `secondary` (elevated
  surface, border), `ghost` (no border, muted text), `danger` (danger
  text, danger border; filled only inside a confirmation dialog). 40px
  high, radius-sm, 15px/500. Loading state replaces the label with a
  spinner, never disables silently.
- **Input**: 40px, radius-sm, border `--surface-border`, focus ring 2px
  accent at 40% alpha. Label above (13px/500). Helper or error text below
  (13px, muted or danger). Errors are inline, never `alert()`.
- **Search field**: sunken surface, no border, leading search icon,
  radius-pill.
- **Avatar**: circle, initials on an accent-soft / secondary tint chosen
  by hash of the id, image when a profile photo exists. Sizes 28 / 40 /
  56 / 96. Initials (maintainer, 2026-11-04): two or more words give the
  first letter of each of the first two words ("QA Phase A" -> "QP"); one
  word gives its first two letters ("VG3" -> "VG", "Анна" -> "АН"); upper
  case; letters are grapheme clusters, so an emoji or a combined letter
  counts as one. Written once in `lakko_ui_rules::avatar_initials` on both
  FFI surfaces; no client computes initials itself. This applies to every
  avatar: people, groups, channels, reaction chips, the own avatar.
- **List row**: 64px (chat list) or 52px (settings), 12px horizontal
  padding, hover `--surface-hover`, selected `--surface-selected`, no
  dividers between rows (whitespace does the work), a hairline only
  between groups.
- **Badge**: unread count, accent fill, white 12px/600, pill; muted grey
  when the chat is muted.
- **Message bubble**: radius-lg, 15px text, 10px 14px padding; outgoing =
  accent fill + accent-fg; incoming = sunken surface + fg. Timestamp and
  delivery state (sent / read) 11px inside the bubble corner. Max width
  65% of the pane.
- **Reaction chip** (under a message or post; maintainer, 2026-11-04): a
  capsule (radius-pill) on every client, 32 tall, 10 horizontal padding;
  emoji 18; reactor avatars 22 with a 1 surface-coloured ring, overlapping
  by 4 (7 hid the second initial of a covered avatar), at most 3; 4 between
  the emoji and the avatars or the count; count
  14, muted; 6 between chips and between wrapped lines; the own chip has a
  1 accent border. The "+N" overflow chip has the same height and padding.
  Quick reaction bar in the message menu: emoji 28, each in a 44 square
  tap target, 4 apart. Units are pt (iOS), dp/sp (Android), px (web).
- **Composer**: elevated surface, hairline top, attach button, growing
  text field (radius-pill, sunken), mic / send swap depending on content.
- **Card / section**: elevated surface, radius-md, hairline border, 20px
  padding, a 17px/600 title, optional 13px muted description under it.
- **Dialog** (`LakkoDialog`, one shape on all three): a centred card over
  a dimmed screen (black 35%), elevated surface, radius-md, shadow-2, max
  width 440px with a 24px side margin on a phone. Content in order: title
  (17px/600), optional body (15px muted, one or two sentences), optional
  field (a text input, never more than one), then the actions. Actions:
  the confirming action is primary, or danger when it destroys something;
  Cancel is a ghost button. Two actions sit in one row, right-aligned,
  Cancel first; three or more stack full width, confirming action on top,
  Cancel last. A notice with nothing to decide has one primary button
  ("OK" / "Close"). Tapping the dim, Escape and system back all mean
  Cancel; initial focus is on Cancel. Destructive dialogs spell out the
  consequence in one sentence. Never the system alert, `confirm()` or the
  stock Material `AlertDialog`.
- **Action sheet** (`LakkoMenu`): a choice among actions with no further
  input. Phone: an in-app bottom sheet of 48px rows (icon + label,
  danger rows in danger colour), optional heading row; dismissing it is
  Cancel, so no Cancel row. Wide web and desktop: a compact popover anchored
  at the control, 36px rows, 18px icon then a 14/500 label, both
  start-aligned (never centred), sized to its longest label: the message
  menu (`.lk-menu`) look. Replaces `.confirmationDialog` / `.actionSheet` /
  SwiftUI `Menu` / `.contextMenu`.
- **Picker** (`LakkoPicker`): one value from a short list. A field-shaped
  button (40/44px, sunken surface, radius-sm) showing the current value
  and a chevron; activating it opens the Action-sheet rows with a check
  mark on the current value; picking closes it. Keyboard on web: Enter /
  Space opens, arrows move, Enter picks, Escape closes. Replaces the
  native `<select>` and SwiftUI `Picker`.
- **QR code** (`BrandedQr`; maintainer, 2026-11-05): every QR Lakko draws
  (device pairing, invite links, the authenticator setup code) has one look
  on the three clients, drawn by the app from the encoder's module matrix,
  never the encoder's default bitmap. The encoded text is unchanged by the
  styling.
  - **Card**: always a white (`#ffffff`) rounded card, radius 12, in both
    themes, because a light-on-dark code does not scan on every camera. The
    card includes a quiet zone of 4 modules on every side. Callers put the
    card on any surface; they add no white frame of their own.
  - **Data modules**: dots, diameter 1.0 of a module (neighbours touch),
    centred on the module, ink `#312e81` (the dark end of the brand
    gradient). A gap between dots (0.9) made 11 to 27% of pairing codes
    unreadable to jsQR at 576 and 864 px (measured 2026-11-06).
  - **Finder patterns** (the three corner squares): drawn as rounded
    squares, never dots: an outer ring 7 modules wide and 1 module thick
    (outer corner radius 1 module, inner 0.5 module) and an inner rounded
    square of 3 modules (corner radius 0.5 module), both in `#4338ca`; a
    2-module outer radius cost decodes at 288 px. The finder colours are the
    only fixed hex values outside the tokens, and exist because the card is
    always light.
  - **Logo**: the brand tile (`LakkoBrandMark` / `lakko_brand_mark` /
    `/icon-192.png`), 76% of a white rounded badge (corner radius 22% of
    the badge) centred on the code. The badge covers whole modules: k x k,
    k the largest odd number not above 20% of the module count, so at most
    20% of the side and 4% of the area; the modules under it are not drawn.
    A logo is drawn only when the encoded text is at most 220 UTF-8 bytes
    (it then fits QR version 15 at error correction H on every encoder) and
    k is at least 5; the code is then encoded at level H. A longer text
    (the device pairing code, about 835 characters) gets no logo and level
    M, so its modules stay as large as possible.
  - **Size**: the card side is at least 240 (px / pt / dp); a code without
    a logo (a long payload) at least 288. Drawn at the screen's pixel
    density, never upscaled from a small bitmap.
  - **Accessibility**: one image with the label "QR code"
    (`common.qr_code`), or a caller's more specific label; it is not
    focusable. The text it carries is always also offered another way
    (Copy link, the typed six-digit code, the secret key line).
- **Banner**: inline, sunken surface, icon + one sentence + one action.
  Used for the incoming-call prompt, update notice, identity change. A banner
  that only informs (the beta notice, `docs/ux/beta-notice.md`) has a short
  title and a body, no action and no close button, and is not focusable.
- **Empty state**: centred, one line of muted text and one primary
  action. No illustration needed.
- **Nav rail (desktop web, desktop app, native apps in a wide window)**:
  72px, icons with 11px labels, selected = accent icon on accent-soft pill,
  the logo at the top and the own avatar (opens Settings > Profile) at the
  bottom. A narrow window collapses it to a bottom tab bar: on web below
  720 px; on iOS and Android whenever the window is not wide by the platform
  size classes (iOS regular width and regular height; Android width class
  medium or expanded and height not compact). So an iPad, an unfolded
  iPhone Duo or foldable and an Android tablet get the rail and two columns;
  a phone, a folded Duo and a narrow Split View pane get the tab bar
  (`docs/ux/navigation.md` section 9, 2026-12-01).

## 4. Information architecture

Top-level destinations, in this order, identical on the three clients:

1. **Chats**: the home. Every conversation, one-to-one, groups and
   channels, in one list (search, pinned, unread). Empty state: "No
   conversations yet" + "New chat".
2. **Feed**: messages and posts from groups and channels, ranked by
   preset or personal rules, plus channel suggestions (`docs/ux/feed.md`).
3. **Contacts**: accepted contacts, incoming requests, add by username,
   invite link.
4. **Calls**: recent calls, "Create call link", join by link.
5. **Settings**: Profile · Privacy · Security · Notifications · Chat folders ·
   Appearance · Language · Data · About.

Settings sections:

- **Profile**: avatar, display name, `@username`.
- **Privacy**: who can find me by username or name, and so who can ask to
  be a contact ([`docs/ux/who-can-find-me.md`](../../../docs/ux/who-can-find-me.md)).
  About people, not keys, so not under Security. Also **Blocked people**
  and **Your reports** ([`docs/ux/reporting-and-moderation.md`](../../../docs/ux/reporting-and-moderation.md)).
- **Security**: passkeys (list + add), linked devices (list, link new via
  QR, remove), recovery phrase (view once / verify), two-step (TOTP),
  recovery contact.
- **Notifications**: push on/off, previews, sounds, per-chat mutes.
- **Chat folders**: the person's folders (order, create, edit, delete) and
  suggested folders; see `docs/ux/chat-folders.md`. The folder bar above the
  Chats list appears once one folder exists.
- **Appearance**: theme system/light/dark, text size, autoplay media.
- **Language**: "Same as system" + the supported languages, each titled
  in its own name; switches the whole UI at once, stored on this device
  only. Spec: [`docs/ux/localization.md`](../../../docs/ux/localization.md).
- **Data**: encrypted backup, export my data, storage usage.
- **About**: version, licences, privacy, "How Lakko protects you" (the one
  place the crypto is explained, in plain words).
  Also "Support Lakko", the donations page (`docs/ux/donations.md`):
  inside the app on web and desktop, in the system browser on iOS and
  Android.
- **Account (danger zone)**: at the bottom of Settings, visually
  separated: "Log out", "Forget this device" (with one sentence on what
  it does), "Delete account" (behind a typed confirmation).

Rules:

- A destructive action is never on a landing screen and never one click
  away from login.
- Developer tooling (`/dev`, probes, raw state) is behind a build flag or
  a direct URL, never linked from product UI.
- Roadmap, phase and sprint identifiers never appear in the UI.

## 5. Voice and copy

Plain English, second person, short sentences, sentence case, no
exclamation marks. Say what happens, not how it is implemented.

**Never in product UI** (labels, subtitles, helper text, errors, tooltips):
OPAQUE, PAKE, OPRF, MLS, KeyPackage, Welcome, DS / delivery service,
journal, pseudonym, epoch, commit, proposal, exporter, HPKE, BLAKE3,
Ed25519, SFrame, KT log, rendezvous, "by design", phase / sprint / ticket
ids, crate or function names.

**Say instead**:

| Instead of | Say |
|---|---|
| "OPAQUE-PAKE login. Wrong username and wrong password produce the same error by design." | (nothing; the login screen needs no subtitle) |
| "The server only sees an OPRF-blinded envelope." | "Your password never leaves your device." |
| "Start MLS group" | "Start chat" / "New group" |
| "Pairing is E2EE: the server sees only the rendezvous pseudonym + opaque MLS bytes." | (nothing; say what the person does: "Type the code your other device shows.") |
| "It is sent encrypted; the server never reads it." / "Lakko's servers can't see this." | (nothing; say who CAN see it: "Every member sees the name.") |
| "Removing a device revokes its access via an MLS commit." | "This device will lose access to your messages." |
| "Refused by design" | "Not allowed from a signed-in session. Use your recovery phrase instead." |
| "Identity mismatch / supersession refused" | "Alex's security code changed. Verify it before continuing." |

Error copy: one sentence on what went wrong, one on what to do. A
fail-closed refusal (invariant #4) reads as a clear stop ("Couldn't
establish a secure connection. Nothing was sent."), never as a shrug.

Security is surfaced where the user benefits: the E2EE lock in a call
when it is real, the safety number, "Verify security code" on a contact,
the recovery phrase warning. Everywhere else it is silent.

**No statements about what Lakko's servers cannot see, read or know**
(maintainer decision, 2026-10-28). "The server never reads it", "Lakko's
servers cannot read it", "only ciphertext reaches the server" add nothing a
person acts on. Say who can see a thing, if that matters to the choice in
front of them. Where Lakko's server DOES see something because of a choice
the person makes (GIF search, Discover search), such lines are not shown
either, maintainer decision 2026-10-28.

## 6. Cross-platform mapping

| Concept | Web | iOS | Android |
|---|---|---|---|
| tokens | `styles.css` CSS variables | `Assets.xcassets` colour sets + `LakkoTheme` | `ui/theme/Color.kt` + `LakkoTheme` (Material 3 scheme built from tokens) |
| top-level nav | nav rail; bottom tab bar below 720 px | Lakko rail when wide, `TabView` bar when narrow | `NavigationRail` when wide, `NavigationBar` when narrow |
| list row | `ListRow` | `List` row with `.listRowInsets` | `ListItem` |
| dialog | `ConfirmDialog` / `LakkoDialog` | `LakkoDialog` (`.lakkoDialog`) | `LakkoDialog` |
| action sheet / long-press menu | `LakkoMenu` popover / sheet | `LakkoMenuSheet` (`.lakkoLongPressMenu`, `.lakkoActionSheet`) | `LakkoMenu` bottom sheet |
| picker | `LakkoPicker` | `LakkoPicker` | `LakkoPicker` |
| QR code | `BrandedQr` (`ui/BrandedQr.tsx`, `ui/branded-qr.ts`) | `QrImageView` / `QrTextImageView` (`UI/Devices/BrandedQr.swift`) | `QrImageComposable` / `QrTextImageComposable` (`ui/devices/BrandedQr.kt`) |
| back nav | breadcrumb / browser back | `NavigationStack` | system back |

Platform-idiomatic divergence is allowed in mechanics (gesture, transition,
system controls), never in vocabulary, states or IA.

**No operating-system surface inside a Lakko screen unless the platform leaves
no other way.** A menu, a sheet, a confirmation or a way to hand something out
is drawn by the app, with the app's own components and words. The system share
sheet (`navigator.share`, `UIActivityViewController` / `ShareLink`, an
`ACTION_SEND` chooser), the browser's `confirm` / `alert` / `prompt`, and a
stock system dialog where an app menu would do are all out: they look foreign,
differ on every platform and offer choices nobody asked for. A link is handed
out by `Copy link` and, where it makes sense, by sending it to a contact inside
the app. Allowed, because nothing else can do the job: permission prompts, the
file and photo picker, the passkey sheet, the system's incoming-call screen and
notifications. The web client enforces the first two with tests
(`ui/no-system-share.test.ts`, `ui/no-window-confirm.test.ts`).

## 7. Language and direction

Every user-facing string comes from the shared catalog, never a literal
in a screen (see [`docs/ux/localization.md`](../../../docs/ux/localization.md)).
Layout is written in logical terms (start / end, never left / right) so
Arabic, Persian and Hebrew mirror without per-screen work. Text a person
wrote is laid out in its own direction and isolated from surrounding UI
text; usernames, links, the safety number and the recovery phrase are
always LTR with Latin digits.

## 8. Icons

One icon set for the three clients (maintainer, 2026-11-12): Lakko's own
drawings in the visual style of the iPhone's SF Symbols, replacing SF
Symbols on iOS, Material Icons on Android and the old stroke set on web.
SF Symbols themselves are never copied or traced: Apple licenses them for
apps on Apple platforms only, and the set must ship on Android and the web
too. Similar silhouettes for the same meaning, our own outlines.

- **Source of truth**: `docs/brand/icons/svg/<name>.svg`, one file per
  icon; what each icon means and what it replaces on each client:
  [`docs/brand/icons/inventory.md`](../../../docs/brand/icons/inventory.md).
- **Every in-app icon comes from this set.** No SF Symbol, no Material
  icon, no ad-hoc inline SVG in a screen. A meaning the set lacks is
  drawn into the set first (same rules, a row in the inventory), then
  used. System surfaces the app does not draw (notification actions, the
  system share and permission sheets) are outside the set. The app icon
  and the brand mark are not in the set either (section 1).
- **Grid**: 24 x 24, `viewBox="0 0 24 24"`. Path centrelines stay within
  2 and 22, so with the stroke everything stays inside the box. The
  optical centre, not the bounding box, sits at 12, 12.
- **Stroke**: 1.75 units, `stroke-linecap="round"`,
  `stroke-linejoin="round"`, colour `currentColor`. 1.75 on a circle of
  radius 9.25 gives the same stroke-to-diameter ratio (about 0.085) as an
  SF Symbol at regular weight, measured on this Mac from `circle` at 17
  and 28 pt. The stroke never changes per call site (no thinner stroke for
  large icons): the box size changes, the drawing does not.
- **Outline by default; a `-fill` variant only where the iPhone shows
  state by fill**: the selected tab, microphone and camera on or off, end
  call, pinned / saved / muted / archived marks, the selected item in a
  list, play / pause / stop, send. A filled variant has the same outer
  size as its outline twin: it is one even-odd path that is filled and
  stroked with the same 1.75 stroke, and every knocked-out detail (the
  person in `person-square-fill`, the check in `checkmark-circle-fill`) is
  drawn 0.875 larger than it appears. Only `currentColor` is used; a
  detail is a hole, never a second colour.
- **Slashed variants** (`mic-slash`, `bell-slash-fill`, ...): one slash
  from upper left to lower right, the same on every icon; the glyph under
  it is cut back 1 unit from each side of the slash, so the slash reads on
  any background. No masks.
- **Badges** (`person-plus`, `folder-minus`, `link-plus`, ...): a circle at
  the lower right (end side) with a plus, minus or cross; the main glyph
  is cut back around it with the same 1-unit clearance. Overlapping
  objects (the back person in `person-2`, the back sheet in `copy`) are
  cut back the same way.
- **File format**: only `<path>` elements, absolute coordinates, no
  `transform`, `mask`, `clip-path`, `<text>`, gradients or other colours,
  so each file converts directly to an Android VectorDrawable and to an
  iOS asset-catalog template image (render as template, "preserve vector
  data"). Each file carries the SPDX comment header.
- **Names**: kebab-case, describing the meaning or the object the iPhone
  draws for it (`chat`, `person-square`, `phone-down`), `-fill` suffix for
  the filled variant, `-slash` for the slashed one. A meaning shared by
  several screens uses one icon; two meanings never share a name.
- **Mirroring**: icons that point in the reading direction (`chevron-back`,
  `chevron-forward`, `reply`, `forward`, `send`, `logout`, `arrow-up-right`)
  are mirrored in right-to-left languages (section 7); clocks, media
  controls, the slash, checkmarks and object drawings are not. The
  collapsed call window's tuck chevrons follow the screen edge, not the
  reading direction, so they are not mirrored.
- **Optical sizes**: a 24-unit Lakko icon drawn in a box of about 1.19 x P
  matches an SF Symbol at point size P (a 20 box ~ 17 pt, a 33 box ~ 28
  pt). Sizes in use (pt on iOS, dp on Android, px on web):

  | Use | Box |
  |---|---|
  | Marks inside a list row or bubble (muted, pinned, sent / read) | 14 |
  | Settings and menu rows, composer buttons, inline buttons | 20 |
  | Navigation and toolbar buttons, tab bar | 24 to 28 |
  | Call control buttons | 28 |
  | Empty states, large prompts | 40 to 48 |

  Below 14 the set is not drawn for; use text instead.
- **Colour**: always a token (section 2): `--surface-fg` or
  `--surface-muted` for ordinary icons, `--accent` for a selected tab or
  chosen row, `--danger` for destructive actions. An icon never carries
  meaning by colour alone (the selected tab is also filled, the muted mark
  is its own glyph).
