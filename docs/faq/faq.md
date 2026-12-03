<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- SPDX-FileCopyrightText: 2026 Lakko Contributors -->

<!--
Source of https://lakko.me/faq (docs/ux/faq.md). Rendered at build time by
apps/web/scripts/legal-pages.mjs. `##` is a section, `###` a question; every
heading gets an anchor made from its text, so renaming a question changes its
link. Describe only what Lakko does today, in plain words, with no protocol
names; the technical page is docs/faq/advanced.md (https://lakko.me/faq/advanced).
Never write the word T-O-D-O in the visible text: it turns the page into a stub.

Sources for every statement about other apps (checked 2026-12-03; re-check
before each change, these apps change often):

Telegram
- Phone number: "Telegram accounts can only be connected to a mobile number." and
  "the phone number is the only way for us to identify a Telegram user at the
  moment." https://telegram.org/faq
- Ordinary chats and groups are not end-to-end encrypted: "Server-client
  encryption is used in Cloud Chats (private and group chats)." Secret chats:
  "All secret chats in Telegram are device-specific and are not part of the
  Telegram cloud." https://telegram.org/faq
- Secret chats are one-to-one only: "Secret Chats are one-on-one chats wherein
  messages are encrypted with a key held only by the chat's participants."
  https://core.telegram.org/api/end-to-end  (so channels and groups are not
  end-to-end encrypted)
- Calls: "You can make end-to-end encrypted Voice Calls and Video Calls", a call
  can become "a Group Call with up to 200 participants" "also protected by
  end-to-end encryption". https://telegram.org/faq
- Storage on servers: "We store messages, photos, videos and documents from your
  cloud chats on our servers"; contacts: "We ask your permission before syncing
  your contacts."; "we may collect metadata such as your IP address, devices and
  Telegram apps you've used", "can be kept for 12 months maximum"; on a court
  order Telegram "may disclose your IP address and phone number to the relevant
  authorities". https://telegram.org/privacy
- Source code: "Telegram is open, anyone can check our source code" (apps);
  server code is not published ("there's no way to verify that the same code is
  run on the servers"). https://telegram.org/faq
- Blocking: "Telegram apps generally support two types of proxies – SOCKS5 and
  MTProto." https://core.telegram.org/proxy

WhatsApp
- Phone number: "You will still need a phone number to register and use
  WhatsApp." (usernames can be reserved, not launched)
  https://www.whatsapp.com/usernames-faq/
- Personal chats, groups and calls: "Your personal messages, calls and Statuses
  are end-to-end encrypted." "We can't see the messages sent in groups with
  friends and family because they are end-to-end encrypted as well." "we do know
  what phone numbers belong to what group" "we do not keep logs of who everyone
  is messaging or calling" "We rely on your IP address and phone number to
  estimate your general (not precise) location."
  https://www.whatsapp.com/privacyquestions
- Group calls: "Your calls on WhatsApp are always end-to-end encrypted." (the
  page is about group calls of up to 32 people too) https://www.whatsapp.com/calling
- Channels: "channels are not end-to-end encrypted by default" (8 June 2023)
  https://blog.whatsapp.com/introducing-whatsapp-channels-a-private-way-to-follow-what-matters
- Address book: "You can use contact upload and provide us with contact
  information from your device address book on a regular basis."
  https://www.whatsapp.com/legal/privacy-policy-eea
- Backups: "an extra, optional layer of security to protect backups stored on
  Google Drive or iCloud" https://blog.whatsapp.com/end-to-end-encrypted-backups-on-whatsapp
- Blocking: "Choosing a proxy enables you to connect to WhatsApp through servers
  set up by volunteers and organizations" (5 January 2023)
  https://blog.whatsapp.com/connecting-to-whatsapp-by-proxy
- Address book, Signal: clients "determine whether the contacts in their address
  book are Signal users" "without revealing the contacts in their address book to
  the Signal service" (26 September 2017) https://signal.org/blog/private-contact-discovery/
- Source code: no source code of the WhatsApp apps or servers is published by
  WhatsApp (based on the absence of any such repository or statement; no source
  says so in words).

Signal
- Phone number: "you will still need a phone number to sign up for Signal"
  (20 February 2024) https://signal.org/blog/phone-number-privacy-usernames/
- Everything end-to-end encrypted, group calls included: "Group calls are free,
  private, and end-to-end encrypted — like everything else on Signal."
  (14 December 2020) https://signal.org/blog/group-calls/
- What the server can hand over: "the date and time a user registered with
  Signal" and "the last date of a user's connectivity to the Signal service".
  https://signal.org/bigbrother/
- Backups: secure backups are "opt-in and, of course, end-to-end encrypted"
  (8 September 2025) https://signal.org/blog/introducing-secure-backups/
- Source code: Signal-Server, Signal-Android, Signal-iOS, Signal-Desktop are
  public under AGPL-3.0. https://github.com/signalapp
- Blocking: "we've added support in Signal for a simple TLS proxy" (4 February
  2021) https://signal.org/blog/help-iran-reconnect/
- Channels: Signal has no channels (broadcast) feature (based on the absence
  of one; no source says so in words).

Not compared, on purpose: independent audits of the other apps (their reviews
differ in scope and could not all be checked).

Lakko facts: docs/legal/privacy.md (what is kept, for how long, who else is
involved), docs/PRODUCT-READINESS.md, CLAUDE.md ADR table (ADR-0046 beta cap,
ADR-0050 devices, ADR-0065 files, ADR-0072 recovery, ADR-0073 key reset,
ADR-0078 what servers learn), docs/ux/settings.md (Export my data, Delete
account), docs/ux/identity-recovery.md 19.1a (second way in at sign-up).
-->

# Lakko FAQ

Answers to the questions people ask most about Lakko, in plain words. This page is in
English only during the beta. Some of what it describes is new and is still being
tested; the first section says what that means for you.

For technical readers there is the [Advanced FAQ](/faq/advanced): how Lakko's
encryption works, what each server sees, and what is not finished yet.

## About Lakko

### What is Lakko?

Lakko is a messenger: one-to-one chats, groups, channels, and voice and video calls,
on your phone, your computer and in a web browser. Everything you send in Lakko is
end-to-end encrypted, always. There is no "secret" mode to switch on, because there is
no other mode.

### Who is Lakko for?

For anyone who wants a full messenger, with groups, channels and calls, in which
everything stays private by default, and who does not want to give a phone number to
use it.

It is also built for people who live where messengers are blocked: the iPhone,
Android and desktop apps can disguise their connection so it is harder to block
(see [Can my government block Lakko?](#can-my-government-block-lakko)).

During the beta, Lakko is for people who want to try it and tell us what breaks. It is
**not yet** for anyone whose safety depends on their messenger, because no outside
expert has checked its security yet.

### Is Lakko ready to use?

Not for everything. Lakko is in **public beta**:

- The beta is limited to 1000 accounts.
- Lakko is built by a small team. Features change, things can break, and messages can
  be lost.
- No independent security audit has been done yet. It is required before Lakko leaves
  the beta.

Do not rely on Lakko where your safety, or anyone else's, depends on it.

### Is Lakko free?

The core of Lakko, messaging, groups, channels and calls, is free. Some advanced
features will be paid later; during the beta everything is free. There are no ads.
Donations help us keep going: see [Support Lakko](https://lakko.me/donations).

### Is Lakko open source?

Yes. The apps and the server software are published under the GNU Affero General
Public License, version 3 or later, so anyone can read the code, check what it does
and build it themselves: [github.com/lakkome/lakko](https://github.com/lakkome/lakko).

### Who makes Lakko?

Lakko is run by VVG, a sole proprietorship in the Netherlands. The
[Terms of Service](https://lakko.me/terms) and the
[Privacy Policy](https://lakko.me/privacy) say who you make the agreement with and what
data is kept.

## Your safety

### Can anyone read my messages?

Only the people in the conversation.

Your message is locked on your phone before it leaves it, and only the devices of the
people you wrote to have the key that opens it. Lakko's servers pass the locked message
on without being able to open it. The same is true for photos, files, voice messages,
calls, your profile name and photo, and the names of your groups.

That keeps your messages away from Lakko, from your internet provider and from anyone
listening on the network. It does not protect a message from the people you send it to:
they can show it to anyone, or take a screenshot.

### Can Lakko see who I talk to?

Lakko's servers are built so that they do not learn it. In practice:

- A message is delivered without the server being told who sent it.
- The server does not keep your contact list, and does not know who is in your groups
  or which channels you read.
- You sign up with a username and a password, not a phone number, and Lakko never
  uploads your address book.
- Calls are connected without the call server being told which accounts are in them.

What Lakko's servers still see: your network (IP) address and when you are connected,
and how much encrypted data you send and receive. Some of this protection is not
finished; for example, to deliver a notification to a group, our notification server has
to work out which phones to wake for that group at that moment. The
[Advanced FAQ](/faq/advanced#what-is-not-finished) lists what is not done.

### What happens if my phone is lost or stolen?

Lakko stores your messages on the phone encrypted, with a key kept in the phone's secure
hardware. But if the thief can unlock the phone, they can open Lakko like any other app. So:

- **If you have another signed-in device**, go to Settings > Devices on it and remove the
  lost phone. The lost phone is signed out and deletes everything Lakko keeps on it as
  soon as it connects again.
- **If you have no other device**, sign in on a new device with your password, then
  bring your keys back with your recovery phrase or with a passkey that keeps your keys.
  Your contacts and settings come back from your encrypted backup. Your chats come back
  when the other people in them next open Lakko: their app lets your new device in.
- **Messages from before** do not come back to a new device in that case. Lakko keeps
  message history only on your devices; there is no copy on our servers that we could
  give back to you.

### Can someone take over my account?

It is made hard in several ways:

- **Your password never reaches Lakko.** The app proves to the server that you know it
  without sending it, so a leak of Lakko's servers does not leak your password.
- **A password is not enough to read your chats.** A new device gets your keys only from
  a device you already have (you confirm it there with a code), from your recovery
  phrase, or from a passkey that keeps your keys.
- **You are told when a device is added.** Your other devices show "A device was added
  to your account". If it was not you, remove it in Settings > Devices.
- **A second way to prove it is you.** Every account has a recovery email, an
  authenticator app or a passkey. Changing your account's keys from scratch needs your
  password and one of these.

What can still go wrong: anyone who has your recovery phrase can take over your account.
Keep it written down somewhere safe and offline, and never type it into a website.

### Can my messages be read if Lakko's servers are hacked or seized?

No. The servers hold your messages only locked, and only until your devices collect
them (at most 30 days). Files are stored locked as well. The keys are on your devices,
not on the servers.

Whoever controls the servers could still see what the servers see (see
[What personal data do Lakko's servers hold?](#what-personal-data-do-lakko-s-servers-hold)),
stop delivering messages, or try to slip a fake key in for someone you talk to, to
listen in. Against the last one, each contact has a **safety number**. Compare it with
the person in a way you already trust, in person or on a call: if the numbers match,
nobody is in between.

### How do I know I am talking to the right person?

Open the person's info and choose **Verify safety number**, then compare the number with
theirs in person or over a call you trust. A call shows its own safety number too:
everyone in the same call sees the same number, so you can read it out to each other.

### Are my calls private?

Yes. Voice and video calls, one-to-one and in groups, are end-to-end encrypted. In a
group call, Lakko's call server forwards the encrypted sound and picture to the others
without being able to open them. It sees how much data flows and when, not what is said
or shown.

### Can my government block Lakko?

A government can block the address of Lakko's servers, as it can for any service. The
iPhone, Android and desktop apps have a setting against this: **Settings > Security >
Anti-censorship**. With it on, Lakko connects through our own relays in a way that looks
like ordinary web browsing, which is harder to detect and block. If that connection
cannot be made, Lakko does not quietly fall back to a plain connection.

Two limits: the web version in a browser cannot do this, and the setting has not yet been
tested from inside a country that blocks Lakko. Your messages are end-to-end encrypted
with or without it.

### Has anyone checked Lakko's security?

Not yet from outside. Security-sensitive changes are reviewed within the project, and
the code is public for anyone to read, but no independent auditor has reviewed it. That review is
a condition for leaving the beta. Until then, treat Lakko as unaudited software.

### I found a security problem. How do I report it?

See [security.txt](https://lakko.me/.well-known/security.txt).

## Lakko, Telegram, WhatsApp and Signal

### How is Lakko different from Telegram, WhatsApp and Signal?

This table compares what each app does by default, from each company's own documents as
of December 2026.

| | Lakko | Telegram | WhatsApp | Signal |
|---|---|---|---|---|
| Phone number needed to sign up | No | Yes | Yes | Yes (others can find you by a username instead) |
| One-to-one chats end-to-end encrypted | Always | Only "secret chats", which you start yourself and which stay on one device | Yes | Yes |
| Group chats end-to-end encrypted | Always | No | Yes | Yes |
| Channels end-to-end encrypted | Yes (a public channel is open to anyone who joins) | No | No | No channels |
| One-to-one calls end-to-end encrypted | Yes | Yes | Yes | Yes |
| Group calls end-to-end encrypted | Yes | Yes, for group calls of up to 200 people | Yes | Yes |
| Your address book sent to the company | Never | If you allow it | If you allow it | Checked against Signal's server without revealing it, Signal says |
| Backup of your messages | None: messages are kept only on your devices | Ordinary chats are kept on Telegram's servers | Optional, to iCloud or Google Drive; locking it end to end is an extra option | Optional, end-to-end encrypted |
| Apps open source | Yes | Yes | No | Yes |
| Server software open source | Yes | No | No | Yes |
| Built-in help when the app is blocked | A disguised connection through Lakko's relays, in the phone and desktop apps | Proxies you add | Proxies you add, run by volunteers and organisations | Proxies you add |
| Independent security audit | Not yet | Not compared here | Not compared here | Not compared here |
| Maturity | Beta, 1000 accounts, small team | Years in use | Years in use | Years in use |

What the rows mean in practice:

- **Telegram** keeps ordinary chats, groups and channels on its servers so they appear
  on all your devices; only a one-to-one "secret chat" is end-to-end encrypted, and it
  lives on one device. Telegram may keep your IP address and devices for up to 12 months
  and may give your IP address and phone number to authorities on a court order.
- **WhatsApp** encrypts personal chats, groups and calls end to end. It still knows
  which phone numbers are in which group, can receive your address book if you allow it,
  and uses your IP address to estimate where you are. Its channels are not end-to-end
  encrypted.
- **Signal** encrypts everything end to end and keeps very little: it says it can hand
  over only when an account registered and when it last connected. You still need a
  phone number to sign up.
- **Lakko** encrypts everything end to end, groups, channels and group calls included,
  needs no phone number, and its servers are built not to know your contacts or groups.
  But it is new, unaudited and in beta, while the other three have been in use for
  years.

### Where is Lakko weaker?

- **It is new.** Signal, WhatsApp and Telegram have been in use for years. Lakko is a beta, limited to 1000 accounts, and things still break.
- **It is not independently audited yet.**
- **Lost devices mean lost history.** Lakko has no backup of your messages. If you lose
  every device, your old messages are gone, even if you get your account back.
- **Your network address is visible** to Lakko's servers while you are connected, as it
  is for the others. Use a VPN or Tor if that matters to you.
- **Small team, few servers.** If Lakko's servers are down, Lakko does not work.

## Your data and privacy law

### What personal data do Lakko's servers hold?

Only what is needed to run your account, and little of it in a readable form:

- **Your account:** a random account number, when it was made, your public keys, a
  record that lets you sign in without your password ever reaching us, and, if you set
  them up, your passkeys (with the names you gave them) and your authenticator secret,
  stored encrypted.
- **Your username:** stored as a one-way value, not as text. If you chose to be found by
  everyone, your name is published so others can search for it.
- **Your recovery email, if you added one:** stored as a one-way value, not the address.
  The address passes through our mail provider when we send you a code.
- **Locked data:** messages waiting for delivery (at most 30 days), files (deleted a year
  after they were last opened), one encrypted backup of your account (opened only by
  your recovery phrase), and channel posts (30 days).
- **Push notifications:** your device's notification token, locked so that our
  notification server can use it only when a message for you arrives.
- **Limits against abuse:** counters of attempts, kept under a one-way value.
- **Logs:** our servers do not log message content, account numbers, usernames or IP
  addresses; error logs that can contain an IP address are deleted after 7 days.
- **Server backups:** kept encrypted for at most 3 months.

The [Privacy Policy](https://lakko.me/privacy) has the full list and every time limit.

### What do Lakko's servers not hold?

Your messages, calls, files and photos in readable form; your phone number (Lakko never
asks for it); your email address; your address book; your contact list; the members of
your groups; whom you call; analytics or advertising data. Lakko's apps contain no
analytics, advertising or crash-reporting code.

### Where are Lakko's servers?

In the European Union, at Hetzner Online, a German hosting company. Our website and API
are reached through Cloudflare, which protects them against attacks; Cloudflare sees
your IP address and which address you request, not your messages, and may process this
outside the EU. Push notifications go through Apple, Google or your browser's push
service. The [Privacy Policy](https://lakko.me/privacy) lists everyone involved.

### Does Lakko follow the GDPR?

Lakko is run from the Netherlands, so the EU's General Data Protection Regulation
applies to the personal data it holds. The [Privacy Policy](https://lakko.me/privacy)
says what is kept, why, for how long, and how to use your rights: to see, correct,
delete or take a copy of your data, to restrict or object to its use. Write to
privacy@lakko.me. You can also complain to the Dutch data protection authority, the
Autoriteit Persoonsgegevens.

Because almost everything we hold is encrypted or stored as a one-way value, we may not
be able to find which data is yours unless you are signed in. That is also why the
quickest way to your data is in the app (see below).

The Privacy Policy is still being finished during the beta.

### I live in the United States. What are my rights?

The rights in the Privacy Policy are not limited to people in the EU: you can ask for
your data, its correction or deletion by writing to privacy@lakko.me, and use Export my
data and Delete account in the app like anyone else.

Some US state laws give rights of their own. California's privacy law (the CCPA, as
amended by the CPRA), for example, gives the right to know, delete and correct personal
data and to opt out of its sale or sharing; whether such a law applies to a company
depends on conditions in the law, such as its size. Either way: Lakko does not sell
personal data, does not share it with advertisers, and shows no ads.

### How do I get a copy of my data?

Settings > Privacy > Your data > **Export my data**. Your device makes a file with your
profile, contacts, chats, settings and, if you choose, your photos and files, together
with the account details our server holds. The file is made on your device, because the
server cannot read your messages.

### How do I delete my account and my data?

Settings > Profile > **Delete account**. Your account, sign-in records, passkeys,
authenticator secret and recovery email are deleted at once; your username, public
keys, search entries and the encrypted backup of your account right after. This device
is wiped. Encrypted messages still waiting for other people expire within 30 days, files
you sent within their lifetime, and our server backups within 3 months.

### What could Lakko give to the police or a government?

Only what its servers hold, and that is little. Lakko cannot hand over your messages,
calls, files, contacts or group members, because it does not have them in a form it can
read. It could hand over what is listed in
[What personal data do Lakko's servers hold?](#what-personal-data-do-lakko-s-servers-hold):
for example that an account exists, when it was made, its public keys and its encrypted
data. Lakko does not keep IP addresses in its logs, beyond error logs deleted after 7
days.

## Using Lakko

### Which devices can I use?

Lakko runs in a web browser and as a desktop app, and has apps for iPhone, iPad and
Android. During the beta, the phone apps are not listed in the ordinary app stores. One
account can be used on up to eight devices.

### Do I need a phone number or an email address?

You never need a phone number. You sign up with a username and a password, and add one
more way to prove it is you if you lose your password or your device: a recovery email,
an authenticator app or a passkey. An email address is one choice, not a requirement.

### How do people find me?

By your username, or through an invite link you send them. In Settings > Privacy you
choose who can find you: everyone, contacts of your contacts, people in your groups and
channels, or nobody.

Knowing your username is not enough to write to you: a stranger can only send you a
contact request, and you decide whether to accept it.

### Can I use Lakko on several devices?

Yes, on up to eight. On a device that is already signed in, open Settings > Devices >
Add a device, then confirm the new device with the code shown. Each device has its own
keys. You can remove any device at any time in Settings > Devices.

### What is the recovery phrase?

Twelve words that hold your account's keys. With them you can restore your account on a
new device when you have no other device left. Write them down and keep them somewhere
safe and offline. Anyone who has them can take over your account, so never share them
and never type them into a website.

### I forgot my password. What do I do?

Choose "Forgot password?" when you sign in. You can get back in with a device that is
still signed in, a passkey, your recovery phrase, an authenticator app, or a code sent to
your recovery email. Lakko cannot tell you your password: it never receives it.

### What is the difference between a group and a channel?

In a group everyone can write. In a channel only its owner and the publishers they
choose can post; everyone else reads, comments and reacts.

### Can I edit or delete my messages?

Yes. Press and hold a message (on a computer, right-click it). A message deleted for
everyone disappears from the conversation on every device.

### How long are files kept?

Files are stored on the server encrypted. A file nobody has opened for a year is deleted.
Files of pinned and saved messages are kept.

### Can Lakko translate messages?

On devices that can translate by themselves, yes. Translation and voice-message
transcription happen on your device; the text is never sent to Lakko or anyone else to
be translated. If your device cannot translate a language, Lakko does not offer it.

### How do I block or report someone?

Open the person's info and choose Block or Report. A blocked person can no longer
message or call you. A report does not say who sent it: Lakko's moderators see what is
reported, the reason, and only the messages you choose to include.
