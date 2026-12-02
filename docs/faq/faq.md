<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- SPDX-FileCopyrightText: 2026 Lakko Contributors -->

<!--
Source of https://lakko.me/faq (docs/ux/faq.md). Rendered at build time by
apps/web/scripts/legal-pages.mjs. `##` is a section, `###` a question; every
heading gets an anchor made from its text, so renaming a question changes its
link. Describe only what Lakko does today.
-->

# Lakko FAQ

This page answers the questions people ask most about Lakko. It is in English only
during the beta.

## General questions

### What is Lakko?

Lakko is a messenger: one-to-one chats, groups, channels, voice and video calls. Every
message, file and call is end-to-end encrypted, always, with no setting to turn on.

### How is Lakko different from other messengers?

In most messengers some conversations are encrypted end to end and others are not: group
chats, channels or calls may be readable on the company's servers. In Lakko there is no
such split. Chats, groups, channels and calls are all end-to-end encrypted, and the
servers are built to learn as little as possible about who talks to whom.

### Is Lakko ready to use?

Lakko is in public beta. The number of accounts is limited, features change, and things
can break or lose data. Its security has not yet been checked by an independent audit,
so do not rely on Lakko where your safety, or anyone else's, depends on it.

### Is Lakko free?

Yes. There are no ads. Lakko is supported by donations; see
[Support Lakko](https://lakko.me/donations).

### Is Lakko open source?

Yes. The apps and the server software are free software under the GNU Affero General
Public License, version 3 or later.

### Who makes Lakko?

Lakko is run by VVG, a sole proprietorship in the Netherlands. The
[Terms of Service](https://lakko.me/terms) and the
[Privacy Policy](https://lakko.me/privacy) say who you agree with and what data is
kept.

## Getting started

### Which devices can I use?

Lakko works in a web browser, as a desktop app, and on iPhone, iPad and Android.

### Do I need a phone number or an email address?

No. You sign up with a username and a password. Lakko never asks for your phone number.

You can add a recovery email to get back into your account. The server does not store
the address itself, only a one-way value made from it; the address is seen when a code is
sent to it.

### How do people find me?

By your username, or through an invite link you send them. In Settings > Privacy you
choose who can find you by username or by name: everyone, contacts of your contacts,
members of your groups and channels, or nobody.

Knowing your username is not enough to write to you: a stranger can send you a contact
request, and you decide whether to accept it.

### Can I use Lakko on several devices?

Yes. Add a device from Settings > Security > Devices on a device that is already signed in, by
scanning a code or typing a six-digit code. Each device has its own keys, and you can
remove a device at any time. An account can have up to eight devices.

### What is the recovery phrase?

Twelve words that hold your account's keys. With them you can restore your account on a
new device when you have no other device left. Write them down and keep them somewhere
safe and offline. Anyone who has them can take over your account.

## Chats, groups and channels

### What is the difference between a group and a channel?

In a group everyone can write. In a channel only its owner and the publishers they
choose can post; everyone else reads, comments and reacts. A group or a channel can be
public, so people can find it by its name, or private, so people join only by an invite
link.

### Can I edit or delete my messages?

Yes, both. Press and hold a message (on a computer, right-click it). A message deleted
for everyone disappears from the conversation on every device.

### How long are files kept?

Files are stored on the server encrypted. A file nobody has opened for a year is
deleted. Files of pinned and saved messages are kept.

### Can Lakko translate messages?

Yes, on devices that can translate by themselves. Translation and voice-message
transcription run on your device; the text is never sent to Lakko or anyone else to
translate. If your device has no translation for a language, Lakko does not offer it.

## Calls

### Are calls encrypted?

Yes. Voice and video calls, one-to-one and in groups, are end-to-end encrypted. Lakko's
call servers forward the encrypted media without being able to decrypt it.

### What is the safety number in a call?

A short number shown in the call. Everyone in the same call sees the same number. Read it
out to each other: if the numbers match, nobody is listening in between.

### Can I share my screen?

Yes, from a browser on a computer or from the desktop app. Everyone in the call, phones
included, sees the shared screen.

## Security

### What does end-to-end encrypted mean?

Messages are encrypted on the sender's device and decrypted only on the recipients'
devices. The keys never leave your devices, so nobody in between can read your
messages: not your internet provider, not Lakko.

### What can Lakko's servers see?

The servers pass encrypted messages along and store encrypted files. They cannot read
messages, files or calls. They are designed not to keep a list of who your contacts are
or which groups you are in. Lakko does not store your phone number or your email address.
The [Privacy Policy](https://lakko.me/privacy) lists what is kept.

### I lost my phone. What do I do?

If you have another signed-in device, remove the lost one in Settings > Security > Devices. If you
have none, sign in on a new device and restore your account with your recovery phrase or
a passkey that holds your keys.

### I forgot my password. What do I do?

Choose "Forgot password?" when you sign in. You can get back in from another device
that is still signed in, with a passkey, with your recovery phrase, or with an
authenticator app if you set one up. Lakko cannot reset your password for you: it never
receives it.

### Has Lakko been audited?

Not yet. An independent security audit is planned before Lakko leaves the beta. Until
then, treat Lakko as unaudited software.

### I found a security problem. How do I report it?

See [security.txt](https://lakko.me/.well-known/security.txt).

### Lakko is blocked where I live. What can I do?

In the iPhone, Android and desktop apps, turn on Settings > Network > Anti-censorship.
Lakko then connects in a way that is harder for a network to detect and block. Your
messages stay end-to-end encrypted either way. The web version in a browser cannot do
this.

## Your account

### How do I block or report someone?

Open the person's info and choose Block or Report. A blocked person can no longer
message or call you. A report is anonymous: Lakko's moderators see only the messages
you choose to include.

### How do I delete my account?

Settings > Danger zone > Delete account. Your account is deleted from Lakko's servers.
