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
2. A card with one row: **Log out**, the line "Signs you out on this device.
   Your data stays here for the next login.", a secondary button Log out.
   Same confirmation as today.
3. A card titled in the danger colour with one row: **Delete account**, the
   line "Permanently erases your account and everything in it, and wipes
   this device. This cannot be undone.", a danger outline button. Same
   flow and confirmation as today (`docs/ux/deleted-account.md`).

The "Save changes?" dialog of the profile editor is unchanged; pressing
Log out or Delete account with unsaved changes first shows it.

## 4. Privacy

As today (who can find me, show my city, blocked people, your reports),
then a last card **Your data** with the row **Export my data**, the line
"Make a file with your profile, contacts, chats and settings from this
device.", which opens the export screen (section 9).

## 5. Security

From top to bottom:

1. **Protect your account**, as it was under Account (the status line,
   recovery email, recovery phrase, passkey).
2. **Password** (Change password).
3. **Passkeys**.
4. **Recovery**: the one row "Recovery", "Your recovery phrase and the
   other ways back into your account.", Manage. The card title is
   "Recovery" (it was "Devices and recovery").

No Devices row, no Channels I share, no Safety numbers row.

## 6. Devices

The device list that the Devices screen showed, as the section's content:
this device first, the others by last activity, Add a device, Remove,
Remove all other devices (`docs/ux/second-device.md` section 3). Then a
last card **Forget this device** with the text and the danger button that
were under Account; the confirmation is unchanged.

The section's lede: "The devices that can read your messages."

## 7. Small changes in other sections

- **Notifications.** The line "While Lakko is closed, notifications about
  new channel posts can come late." is removed on every client.
- **Language > Translation and transcription.** A page opened from a
  section shows a back control naming that section above its title, at
  every width (on a phone it is the navigation bar's back control as
  today; on a wide screen, where the section list is beside it, a text
  button "‹ Language" above the title). The same rule holds for every
  page under a section: Recovery (‹ Security), Blocked people,
  Your reports and the who-can-find-me lists (‹ Privacy), Text size
  (‹ Appearance), Supporters (‹ About), Export my data (‹ Privacy).
- **Appearance > Theme.** See section 7.1.

### 7.1 Theme previews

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
