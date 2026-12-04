<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- SPDX-FileCopyrightText: 2026 Lakko Contributors -->

# Settings: sections and what each holds

Decided by the maintainer on 2026-12-02. Supersedes the section list of
`docs/ux/client-redesign.md` section 5.5 and the Account section described
there and in `docs/ux/identity-recovery.md`. Applies to web, desktop, iOS
and Android; every client has the same sections, in the same order, with
the same rows. A section may hold a row a platform lacks (notification
switches of the desktop app, Anti-censorship on the natives and desktop);
those rows stay where they are today, except Anti-censorship, which sits in
Security after Passkeys on every client that has it (desktop, iOS, Android).

## 1. Sections, in order

1. Profile
2. Privacy
3. Security
4. Devices (new)
5. Notifications
6. Chat folders
7. Appearance
8. Language
9. Media
10. About

There is no Account section any more. Its blocks move as section 2 says.
A link or route that opened Account opens Profile.

**No line under a section's title (dated note, maintainer, 2026-12-03).**
A section shows its title and then its content; there is no explanatory
line under the title, at any width, on any client (the phone's one list,
the wide content column, the desktop app). Removed: Security ("How you
sign in and how you get back in."), Devices ("The devices that can read
your messages."), Appearance, Media, About on the web, and Notifications
in the desktop app. Lines that belong to one row or card (a line under a
switch, a card's body, the Who can find me explanation, the explanation at
the top of a page opened from a section such as Export my data or
Passkeys) stay.

## 2. What moved

| Was | Now |
|---|---|
| Account > Your data (Export my data) | Privacy, last card |
| Account > Protect your account | Security, first card |
| Account > Log out | Profile, below the profile editor |
| Account > Forget this device | Devices, last card |
| Account > Delete account | Profile, last card |
| Security > Devices row | Devices section (the device list itself) |
| Security > Channels I share | removed with the feature (section 8) |
| Security > Safety numbers row | removed; the number and its explanation stay in a contact's info |

## 3. Profile

From top to bottom:

1. The profile editor as today (`docs/ux/profile-screen.md`): photo, name,
   username, Save.
2. One secondary button **Log out**, no card, title or explanation around
   it (amended 2026-12-02: people know what Log out does). Same
   confirmation as today.
3. A card titled in the danger colour with one row: **Delete account**, the
   line "Permanently erases your account and everything in it, and wipes
   this device. This cannot be undone.", a danger outline button. Same
   flow and confirmation as today (`docs/ux/deleted-account.md`).

The "Save changes?" dialog of the profile editor is unchanged; pressing
Log out or Delete account with unsaved changes first shows it.

**Log out confirmation (dated note 2026-12-02).** One confirmation on
every client, the app's own dialog: title "Log out of Lakko?"
(`settings.account.log_out.title`), body
`settings.account.log_out.body`, a destructive-styled **Log out** and
**Cancel**. Before this note web logged out with no confirmation and
Android drew the button in the accent colour.

## 4. Privacy

As today (who can find me, show my city, blocked people, your reports),
then a last card **Your data** with the row **Export my data**, the line
"Make a file with your profile, contacts, chats and settings from this
device.", which opens the export screen (section 9).

## 5. Security

From top to bottom:

1. **Protect your account**: every way back into the account in one card
   (amended 2026-12-02; the separate Recovery card and Recovery page are
   removed, and a link to the old page opens Security):
   - the status line as today;
   - **Recovery phrase**: "Save a recovery phrase" when none is saved;
     once saved, "Show recovery phrase" (the existing password or device
     check, the words shown in place, Hide). Under the row, on a device
     that holds the phrase, one line: the three-words sign-in line of
     today (`settings.recovery.words.*`);
   - **Recovery email**: as today;
   - **Authenticator app**: "Set up authenticator" (the existing set-up
     flow, opened in place or in a dialog), or "On" once set up.
   The "Passkeys" and "Other devices" rows of the old Recovery page are
   gone: Passkeys has its own card below and Devices its own section.
2. **Password** (Change password).
3. **Passkeys**.
4. **Anti-censorship** where the platform has it.

No Devices row, no Channels I share, no Safety numbers row.

## 6. Devices

The device list that the Devices screen showed, as the section's content
(amended 2026-12-02):
- **This device** first; on its row, where the others have Remove, a
  danger text button **Forget**, which opens the Forget this device
  confirmation. The explanation of what it takes to come back (the text
  that was under the old card) is the confirmation's body. There is no
  separate Forget this device card.
- **Other devices** by last activity, each with Remove. Under the "Other
  devices" heading, only when there is at least one, "Remove all other
  devices" with its line.
- **Add a device** at the end.

## 7. Small changes in other sections

- **Notifications.** The line "While Lakko is closed, notifications about
  new channel posts can come late." is removed on every client.
  Dated note 2026-12-04 (decided): the section's content is specified in
  [`notifications.md`](notifications.md): a switch for the whole device,
  one per kind (private chats, groups, channels, reactions, mentions and
  replies, ringing for calls), the message preview choice, sound per kind,
  and the "Turn on notifications" row on every client. All of it is kept
  on the device and never synced.
- **Language > Translation and transcription.** A page opened from a
  section shows a back control naming that section above its title, at
  every width (on a phone it is the navigation bar's back control as
  today; on a wide screen, where the section list is beside it, a text
  button "‹ Language" above the title). The same rule holds for every
  page under a section: Recovery (‹ Security), Blocked people,
  Your reports and the who-can-find-me lists (‹ Privacy), Text size
  (‹ Appearance), Supporters (‹ About), Export my data (‹ Privacy).
  Dated note 2026-12-02: the same holds for every other page opened from
  a section (Password, Passkeys, Anti-censorship, recovery email, recovery
  phrase: ‹ Security; Add a device: ‹ Devices; Support Lakko: ‹ About),
  and a page opened from such a page names that page (the who-can-find-me
  lists on iOS and Android: ‹ Who can find me). On iOS the text button
  sits in the navigation bar's leading place, where iOS draws a back
  control (the bar holds the title); on web and Android it stands above
  the title. A page left first in the content column by a change of width
  goes back to its section.
- **The wide section list (dated note 2026-12-02).** On iOS and Android,
  as on web (`docs/ux/navigation.md` 9.2): the list column holds the
  profile header and one row per section (icon and name; Language with
  its language as trailing text; Devices with the new-device badge), no
  section content; the chosen section opens in the content column under
  its own name. Profile, Chat folders and Language open their own pages.
  A narrow window keeps the one list of every section.
- **Long words (dated note 2026-12-02).** A row title that does not fit
  wraps at word boundaries; a single word too long for the line is
  hyphenated, never cut in the middle without a hyphen
  ("Автовоспроизведение видеосообщений" in Media). In the wide section
  list a section name stays on one line and shrinks a little instead.
- **Appearance > Theme.** See section 7.1.
- **Media > Storage (dated note 2026-12-03).** Media gets a first row
  **Storage**, with the space Lakko uses on this device on the end side,
  opening the Storage page (‹ Media): usage by kind, Clear cache, the
  maximum cache size, files by chat. Under it a card **Automatic
  download** (On Wi-Fi, On mobile data, and When roaming on Android), each
  row opening a page of switches by kind (`storage.md` 5.1.5), then Autoplay
  video notes as today. Spec:
  [`storage.md`](storage.md) section 6. Storage sits under Media rather
  than as an eleventh section because what fills it is downloaded media;
  the section list of section 1 is unchanged.

### 7.1 Theme previews

**Amended 2026-12-02 (maintainer): a live chat preview above the choices,
as the earlier Lakko client had.** At the top of Appearance, a preview of
a chat drawn with the app's own message bubbles (not bars) in the chosen
theme, text size and chat background: an incoming bubble with an author
name, a short text and a time, and an outgoing bubble with a text and a
time (`settings.appearance.preview.*`). It changes at once when the theme,
text size or background changes; for System it follows what System
resolves to now. Below it the three theme cards, smaller, as described
next.

The theme control is three cards side by side (one row; on a phone narrower
than three cards of 96 pt they still share the row and shrink). Each card
is a preview with its label under it:

- The preview is a miniature chat drawn in that theme's own colours, not a
  screenshot: the panel background, a header bar with a round avatar and a
  short name bar, one incoming bubble (two text bars) and one outgoing
  bubble in the accent colour, and a composer strip. Text is drawn as
  rounded bars, never as letters.
- **Light** and **Dark** draw their own tokens. **System** draws the light
  preview on its left half and the dark one on its right half, split by a
  vertical line.
- Under the preview: an icon and the label (System, Light, Dark), as now.
- The selected card has a 2 pt accent border and a filled check badge in
  its top end corner; the others a 1 pt hairline. The whole card is the
  tap target; a keyboard focus ring like other controls.
- The preview does not depend on the theme currently shown: Light always
  looks light, Dark always dark.
- Accessibility: each card is one radio button named by its label; the
  preview is decorative.

### 7.2 Chat background

Decided 2026-12-02 (maintainer): built-in backgrounds plus the person's own
photo; the choice is kept on this device only, like the theme.

A card **Chat background** under the theme cards: a row of square tiles
(wrapping, 64 pt to 80 pt each):
- **None**: the theme's plain chat colour (the default).
- **Six built-in backgrounds**, drawn by code with no image files, each with
  a light and a dark variant that follows the theme: Dots, Waves, Grid,
  Dawn, Dusk, Sea (soft gradients; the patterns low-contrast so bubbles stay
  readable). Accessible names are their names.
- **Your photo**: "Choose a photo" opens the platform photo picker (the one
  system UI used here: no other way to reach the person's photos). The
  photo is scaled down on the device and kept with the device's local data,
  behind the same store protection as other account data; it is never
  uploaded. Once chosen, the tile shows it and the selected state; a second
  action "Remove photo" goes back to None.
The selected tile has the accent border and check badge of the theme cards.
The **Your photo** tile is always in the row (dated note 2026-12-02): with
no photo chosen it shows a photo icon on the sunken surface and opens the
picker; once chosen it shows the photo. "Choose a photo" under the row
picks another one.
The background is drawn behind the messages of every conversation (chats,
groups, channels) on this device, covering the message area only, with a
scrim in dark mode so text contrast stays as on the plain colour. Forget
device and log out with wipe delete the photo.

### 7.3 About

Dated note 2026-12-02: every client draws About's rows in this order,
leaving out a row it does not have: the beta notice, Version,
"Translations updated <date>" (natives, while a translation update is
active), Support Lakko, Licence, How Lakko protects you, Supporters (while
a checked list is held), Questions and answers, Terms of Service, Privacy
Policy, the city data line. (Licence before Support Lakko was iOS only;
the translations line sat at the end on iOS.)

## 8. Channel sharing removed

The "Share my channels with this group" switch in group info, the Channels
I share screen and its Settings row, the group-shared source of Discover
suggestions and the Discover empty line "…or ask people in your groups to
share their channels" are removed. Empty Discover reads "No suggestions yet.
Pick topics to see channels." Nothing replaces the feature; a channel is
recommended by forwarding a post or its link.

## 9. Export my data

Opened from Privacy > Your data. A page with a back control (‹ Privacy).

### 9.1 Choose

Title "Export my data", lede "The file is made on this device from what
this device holds. Lakko's servers cannot read your messages, so they are
not part of the server's copy."

One card of rows, each with a checkbox, a title, a line and a size on the
end side:

| Row | Line | Default |
|---|---|---|
| Profile | Your name, username and photo. | on |
| Contacts | The people in your contacts, with the names you gave them. | on |
| Chats | Messages in your chats, groups and channels on this device. | on |
| Photos, videos and files | Attachments of those messages. Can be large. | off |
| Settings | Folders, pins, blocked people and who can find you. | on |

Below the card, always included and not a choice: "Account details held by
Lakko's server (when the account was made, passkeys, authenticator) are
always in the file."

The size shown on each row is an estimate made on the device, shown as
"About 12 MB"; while it is being worked out the row shows a small spinner.
Photos, videos and files counts only attachments still available; files
the server has deleted (`docs/ux/saved-messages-and-file-lifetime.md`) are
listed in the file as gone and add nothing.

A full-width primary button **Export** with the total ("Export · about
40 MB"). Disabled when nothing is ticked.

### 9.2 Making the file

Pressing Export first asks where to save, with the platform's own save
dialog (browser download, the desktop and iOS file savers, Android's
"create document"), suggested name `lakko-export-<username>-<yyyy-mm-dd>.zip`.
This is the one place a system dialog is used: no platform lets an app
write a file the person chooses without it.

Then the page shows a progress bar with the step ("Chats 3 of 18",
"Files 120 of 431") and Cancel. Cancel stops at once and deletes the
partial file where the platform allows. Leaving the page also cancels,
after a confirmation "Stop the export?" / Stop / Keep exporting.

Done: "Your file is ready." with the file name and size, and Done.
Error: "Couldn't finish the export." with what to do ("Check that there is
space and try again."), Try again.

### 9.3 What the file holds

One ZIP. Layout (folders only for parts that were ticked):

```
README.txt                 what each file is, the export date, the app version
account.json               the server's account details (always)
profile.json               name, username, photo file name
profile/photo.jpg
contacts.json
settings.json              folders, pins, mutes, archive, blocked people, who can find me
chats/index.json           one entry per conversation: id, kind, title, file names
chats/<n>-<title>.json     the conversation's messages
chats/<n>-<title>.html     the same, readable in a browser
media/<n>/<file name>      attachments, when ticked
```

`<n>` is the conversation's position in `index.json` (1, 2, …) so names
never clash; `<title>` is the title with characters unsafe in file names
replaced by `_`, cut to 40 characters.

A message in the JSON: `id`, `sent_at` (ISO 8601 UTC), `author` (display
name), `author_is_me`, `text`, `reply_to` (id), `forwarded_from` (name),
`edited`, `reactions` (emoji to count), `attachments` (file name in
`media/<n>/`, mime, size, or `"gone": true`). Deleted messages are left
out. Service rows (joins, calls) are included with `kind` and their line.

The HTML is one self-contained page per conversation (no script, no
external resources), messages in order with author and time, images shown
inline from the `media/` folder when it is present.

A conversation whose history this device keeps in several segments (a
successor group after a contact reset their keys, ADR-0073) is one entry in
`index.json` and one file pair: the segments' messages merged in time order.

Only what this device holds is exported: messages from before this device
joined a conversation are not in the file unless the device received them.
README.txt says so.

Dated note 2026-12-03: once a device keeps only the newest messages of each
chat ([`storage.md`](storage.md) 3.1), "what this device holds" includes
the chat's older messages in the account's saved history: Export fetches
them while making the file (the step line counts chats as before), so
letting rows go on the device never makes the export shorter. A step that
cannot be fetched is written as a gap line in the chat's file and the export
goes on.
