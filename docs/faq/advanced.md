<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- SPDX-FileCopyrightText: 2026 Lakko Contributors -->

<!--
Source of https://lakko.me/faq/advanced (docs/ux/faq.md section 6). Rendered at
build time by apps/web/scripts/legal-pages.mjs, like the FAQ. For technical
readers: protocol names are allowed here, unlike on the main FAQ. Every
statement must be backed by the repository (CLAUDE.md ADR table and module map,
docs/security/, docs/adr/, docs/PRODUCT-READINESS.md); where the repository says
something is built but not yet run in real use, say so. Never write the word
T-O-D-O in the visible text: it turns the page into a stub.

Facts used (re-check before each change):
- MLS ciphersuite: crates/lakko-mls/src/ciphersuite.rs (DEFAULT).
- Channels: ADR-0010, crates/lakko-channels (rotation 24 h / 1000 posts,
  rotation_policy.rs DEFAULT_INTERVAL_MS / DEFAULT_MAX_POSTS), ADR-0090.
- Calls: ADR-0011, ADR-0013, ADR-0035, ADR-0069, ADR-0071 (VP8 header in the
  clear), ADR-0078 section 2 (anonymous admission), ADR-0070 note (b) (no RFC
  6464 audio level).
- OPAQUE suite: crates/lakko-auth-client/src/cipher_suite.rs.
- Discovery: ADR-0060 (lookup keys, the operator can read names of people in
  Everyone), crates/lakko-discovery-client.
- KT: ADR-0019, 0020, 0036, 0039; PRODUCT-READINESS row "Safety number"; the
  test-stack web build pins the operator key only (infra/test-stack/deploy.sh),
  no witness is deployed (setup-server.sh comment "no LAKKO_TRANSPARENCY_WITNESS_*").
- What servers see: ADR-0053, 0054, 0057, 0060, 0078 (classes a/b/c, phases
  built and unbuilt), 0042-0044 (push); docs/legal/privacy.md.
- Devices: ADR-0050, ADR-0049 as amended (SPAKE2 code, crates/lakko-device-link),
  ADR-0074, ADR-0080, docs/security/device-keys.md, invariant #7 and its ADR-0085
  exception (CLAUDE.md).
- Recovery: ADR-0017, 0072, 0073, 0074, 0101 sections 10-11, ADR-0037 (backup head).
- Anti-censorship: ADR-0025, 0026, 0012, 0085 section 14.
- Not done: docs/security/known-gaps.md G-39, ADR-0046 amendment (1000-account
  beta), .github/workflows (all but spec-drift are workflow_dispatch).
-->

# Lakko Advanced FAQ

This page is for technical readers who want to know how Lakko protects messages and what
its servers can and cannot learn. For everyday questions see the
[Lakko FAQ](/faq). Everything here can be checked in the source code at
[github.com/lakkome/lakko](https://github.com/lakkome/lakko); the design decisions are
written down as architecture decision records (ADRs) in
[docs/adr](https://github.com/lakkome/lakko/tree/main/docs/adr), and the security notes
are in [docs/security](https://github.com/lakkome/lakko/tree/main/docs/security).

Lakko is in public beta and has **not** had an independent cryptographic review. Read
[What is not finished?](#what-is-not-finished) before relying on anything below.

## Encryption

### Which protocol encrypts messages?

Messaging Layer Security (MLS, [RFC 9420](https://www.rfc-editor.org/rfc/rfc9420)),
for every conversation: one-to-one chats and groups are MLS groups, and so are the
publishers of a channel. The ciphersuite is
`MLS_128_DHKEMX25519_CHACHA20POLY1305_SHA256_Ed25519`, through the OpenMLS library
([ADR-0001](https://github.com/lakkome/lakko/blob/main/docs/adr/0001-mls-only.md)).
There is no second, weaker mode: if a secure session cannot be set up, nothing is sent.

MLS gives forward secrecy (old messages stay safe if a device's current keys leak) and
post-compromise security (a group heals after every member updates its keys). Every
commit that changes a group moves it to a new epoch with new keys.

### How are groups managed?

A group has an owner and admins, kept in a role table inside the encrypted group state
(an MLS group context extension). Every member's device checks each change against that
table and refuses one the author was not allowed to make; the server is not trusted with
it ([ADR-0022](https://github.com/lakkome/lakko/blob/main/docs/adr/0022-group-admin-roles.md)).
Members do not commit changes themselves: they send proposals, and one owner or admin,
chosen the same way on every device, commits them, so two admins acting at once cannot
split the group into two versions
([ADR-0045](https://github.com/lakkome/lakko/blob/main/docs/adr/0045-remote-commit-epoch-fork.md)).
A one-to-one chat is fixed at two people
([ADR-0062](https://github.com/lakkome/lakko/blob/main/docs/adr/0062-conversation-kind.md)).

### How are channels encrypted?

The owner and the co-publishers of a channel form an MLS group. From that group's key
schedule they derive a seed for the current channel epoch; every post is encrypted under
it and signed by its publisher. Subscribers are not MLS members, so that a channel can
have very many of them: each subscriber receives the epoch seed in an envelope sealed to
that subscriber's own key (X25519). The seed is rotated at least every 24 hours or 1000
posts, and again after a subscriber is removed, so a removed subscriber cannot read later
posts. Only a device of the owner rotates, so a rotation waits until one is open
([ADR-0010](https://github.com/lakkome/lakko/blob/main/docs/adr/0010-channels-two-tier-broadcast.md)).
The channel server stores posts as ciphertext for 30 days.

A public channel is meant to be read by anyone who joins, so treat what is posted in it
as public.

### How are calls encrypted?

Call keys come from the conversation's MLS group: every participant derives the same
call seed with the MLS exporter, so no extra key exchange runs over the server. Media
frames are sealed with SFrame ([RFC 9605](https://www.rfc-editor.org/rfc/rfc9605)), with
a separate key for each participant and each of their streams, and a random starting
counter, so no key and nonce pair is ever reused
([ADR-0035](https://github.com/lakkome/lakko/blob/main/docs/adr/0035-sframe-per-stream-kid-key.md),
[ADR-0069](https://github.com/lakkome/lakko/blob/main/docs/adr/0069-sframe-random-counter-start.md)).
When the group changes during a call, the call key is rotated with a short overlap
([ADR-0029](https://github.com/lakkome/lakko/blob/main/docs/adr/0029-mid-call-key-rotation.md)).

Group calls go through Lakko's own selective forwarding unit (SFU), written in Rust
([ADR-0011](https://github.com/lakkome/lakko/blob/main/docs/adr/0011-rust-sfu.md)). It
forwards the sealed packets without the keys. What it can read: packet sizes and timing,
which stream a packet belongs to, and, for VP8 video, the codec's first few bytes, which
stay in the clear so every browser can decode the frame: the frame type and, on a key
frame, the picture size
([ADR-0071](https://github.com/lakkome/lakko/blob/main/docs/adr/0071-codec-header-in-the-clear.md)).
It does not accept the audio-level header extension, which would tell it who speaks.

A one-to-one call is a WebRTC connection whose setup messages travel inside the
end-to-end encrypted chat. Every call shows a safety number derived from the call key;
people who read the same number to each other know nobody is in between.

### How are files encrypted?

Each attachment is encrypted on the sending device with its own random key, uploaded as
ciphertext, and the key travels inside the encrypted message. A file not opened for 365
days is deleted, and its sender can delete it sooner
([ADR-0065](https://github.com/lakkome/lakko/blob/main/docs/adr/0065-attachment-lifetime-and-access.md)).

## Accounts and sign-in

### How does sign-in work without the server seeing the password?

With OPAQUE, an asymmetric password-authenticated key exchange (Ristretto255, TripleDH,
Argon2id as the password stretching function). The server stores an OPAQUE record, not
the password or a hash of it, so a copy of the database cannot be used to test password
guesses without the server's own secret. Passkeys (WebAuthn) and authenticator codes
(TOTP) work as further ways in.

Signing in gives access to the account, not to its keys. Keys reach a new device only
from another device of the account, the recovery phrase, or a passkey that keeps them.

### How does finding someone by username work?

The app blinds the username before sending it, and the discovery server evaluates an
oblivious pseudorandom function (OPRF, Ristretto255-SHA512) without learning the name.
The server stores one-way lookup keys, not usernames, so a copy of its database does not
list who is registered. Two limits: the operator, who holds the OPRF key, can still read
the names of people who chose to be found by everyone; and anyone can try usernames one
by one, which costs them one anonymous token per lookup
([ADR-0060](https://github.com/lakkome/lakko/blob/main/docs/adr/0060-scoped-discovery.md)).

Knowing someone's username is not enough to write to them. Writing to a person's inbox
needs a reach key that person handed out (to contacts, to group or channel members, or to
everyone, as they chose in "Who can find me").

### What stops the server from handing me a fake key for someone?

Keys are published in a key transparency log: an append-only Merkle tree whose signed
roots let a client check that the key it was given is the one everyone else sees.
Independent witnesses can co-sign each root after checking it only grew, so the operator
could not show two different logs without the witnesses
([ADR-0019](https://github.com/lakkome/lakko/blob/main/docs/adr/0019-client-authorised-log-leaf.md),
[ADR-0020](https://github.com/lakkome/lakko/blob/main/docs/adr/0020-witness-cosigning.md),
[ADR-0039](https://github.com/lakkome/lakko/blob/main/docs/adr/0039-kt-log-witness-quorum.md)).
The directory accepts a key change only with a proof signed by the old key or an
attested key reset.

Today this is partly switched on: the log runs on the test server and the web version
checks keys against it, but no independent witness runs yet, so the check rests on the
operator's signature alone, and the phone apps do not check the log unless built with
its keys. The safety number, compared in person, does not depend on any of this.

## What the servers see

### What can Lakko's servers learn?

We separate three cases
([ADR-0078](https://github.com/lakkome/lakko/blob/main/docs/adr/0078-servers-cannot-link-accounts.md)):
**(a)** what is stored, which a database copy, a backup or a seized disk would show;
**(b)** what a service sees while it handles a request; **(c)** network addresses and
timing. The aim is that (a) and (b) contain no social graph. Network addresses and
timing (c) cannot be hidden by any change inside servers we run.

The pieces:

- **Messages.** A conversation's messages sit in an append-only journal on the delivery
  service. A claimed journal answers only requests signed with a key derived from the
  group's current MLS epoch, so the server knows a journal by a random identifier and its
  readers by key, not by account
  ([ADR-0053](https://github.com/lakkome/lakko/blob/main/docs/adr/0053-ds-journal-authorisation.md)).
- **Inboxes (sealed sender).** Contact requests and invitations into a person's inbox are
  sealed boxes padded to fixed sizes, with no sender in the clear.
- **Rate limits without accounts.** Services that must be protected from abuse take
  anonymous tokens instead of a session: a privately verifiable token in the style of
  Privacy Pass, built on a VOPRF, issued under a daily quota and spent once. The service
  can check a token is valid but not which account it was issued to
  ([ADR-0054](https://github.com/lakkome/lakko/blob/main/docs/adr/0054-anti-abuse-without-client-work.md)).
- **Calls.** A participant is admitted with an anonymous token; the call token names a
  room derived from the call and a random participant id, never an account. Participants
  name themselves to each other in signed, encrypted announcements the SFU cannot read.
- **Push notifications.** Each group has a routing id derived from a secret only its
  members hold. A device's notification tokens are stored sealed under a key derived from
  that secret, and a wake-up request is sealed to the push server and signed by a member
  key, so at rest the push server holds no list of who is in which group
  ([ADR-0042](https://github.com/lakkome/lakko/blob/main/docs/adr/0042-push-opaque-group-routing-id.md)).
- **Logs.** Services log route templates, not identifiers; a lint and capture tests
  enforce it.

[docs/legal/privacy.md](https://github.com/lakkome/lakko/blob/main/docs/legal/privacy.md)
lists every kind of data that is stored and for how long.

## Devices and recovery

### How do several devices work?

Every device has its own keys and is its own member (MLS leaf) in each conversation,
bound to the account's identity key by a signature that every other member checks. Up to
eight devices per account
([ADR-0050](https://github.com/lakkome/lakko/blob/main/docs/adr/0050-per-device-conversation-leaves.md)).
The account's devices also share a private MLS group of their own for syncing settings,
read state and device descriptions.

A new device is added from one that is already signed in. Without a camera, the old
device shows six random digits and the person types them on the new one; the two run a
password-authenticated key exchange (SPAKE2) over that code, so the relay in between
cannot guess or substitute it. One wrong code ends the attempt. All other devices are
told that a device was added, and removing a device signs it out and makes it erase its
data ([ADR-0074](https://github.com/lakkome/lakko/blob/main/docs/adr/0074-account-takeover-resistance.md)).

### How are keys protected on the device?

Local state is encrypted under a device key held by the platform's key store: the
Keychain on Apple devices, the Android Keystore, a non-extractable key in the browser,
and the operating system's key store in the desktop app. On a computer without hardware
key storage (every Linux computer today, and Windows for now), that key store is software
only; we record this as an exception to the rule that device keys are hardware-backed.

### What is the recovery phrase?

Twelve BIP39 words. The account's identity key is derived from them, so a password change
or a sign-in on a new device does not change your identity, and the phrase alone restores
the keys on a new device
([ADR-0017](https://github.com/lakkome/lakko/blob/main/docs/adr/0017-phrase-seeded-identity.md),
[ADR-0072](https://github.com/lakkome/lakko/blob/main/docs/adr/0072-recovery-model-simplification.md)).
A passkey that supports the WebAuthn PRF extension can keep the phrase for you: its PRF
output encrypts the phrase's entropy, and the server stores only that ciphertext.

The account's settings and contacts are backed up as one blob encrypted under a key
stretched from the phrase with Argon2id. A signature from the account server over the
newest backup stops the storage server from serving an older one
([ADR-0037](https://github.com/lakkome/lakko/blob/main/docs/adr/0037-backup-head-rollback-commitment.md)).
Message history is not backed up.

### What is a key reset?

The last resort when every device and the phrase are lost: the account starts over with
new keys under the same username. It needs the password and a second factor
(authenticator code, a code mailed to the recovery email, or a passkey); the server
attests the new key, signs out every other device and deletes the passkeys
([ADR-0073](https://github.com/lakkome/lakko/blob/main/docs/adr/0073-account-key-reset.md)).

Contacts' apps carry the conversations over to the new key only if the reset is sealed:
signed with a key the account announced in advance and derived from the password as it
was, a passkey, or the recovery phrase. An unsealed reset looks to contacts like a new
account under the same username
([ADR-0101](https://github.com/lakkome/lakko/blob/main/docs/adr/0101-reaching-a-reset-account.md)).
For 30 days after a reset, a device that held the old keys can take the account back
with the old password (ADR-0074).

## Blocking and censorship

### How does Lakko get past blocking?

In the iPhone, Android and desktop apps, Settings > Security > Anti-censorship sends all
traffic through an obfuscated tunnel to Lakko's relay: REALITY (TLS that presents a real
website's name), Shadowsocks-2022, or WebTransport, tried in turn. The list of relays is a
configuration signed with a key built into the app, found through a DNS-over-HTTPS
lookup; a configuration that does not verify is refused. When the setting is on and no tunnel can
be made, the app does not fall back to a direct connection
([ADR-0026](https://github.com/lakkome/lakko/blob/main/docs/adr/0026-anti-censorship-wiring.md)).
A browser cannot open raw connections, so the web version cannot do this.

The relays run on the test server, and each transport has reached the services from
outside over the internet. It has not been tested from inside a network that blocks
Lakko.

## Not finished yet

### What is not finished?

- **No independent cryptographic review yet.** It is a release gate: no production store
  listing and no general release while it is open. A beta of at most 1000 accounts,
  marked as unaudited, may run meanwhile
  ([ADR-0046](https://github.com/lakkome/lakko/blob/main/docs/adr/0046-external-crypto-review.md),
  [known gap G-39](https://github.com/lakkome/lakko/blob/main/docs/security/known-gaps.md#g-39)).
  The scope prepared for reviewers is in
  [external-review-scope.md](https://github.com/lakkome/lakko/blob/main/docs/security/external-review-scope.md).
- **Built, not yet run in real use.** Much of what this page describes is built and
  covered by tests but has not yet been exercised on real devices against a deployed
  server; [docs/PRODUCT-READINESS.md](https://github.com/lakkome/lakko/blob/main/docs/PRODUCT-READINESS.md)
  records feature by feature what has been seen working. Examples: the anonymous call
  admission and sealed push of ADR-0078, the second factor for a key reset and sealed
  resets (ADR-0101), anti-censorship from inside a blocked network.
- **What the servers can still learn.** At the moment it wakes a group, the push server
  opens that group's subscriptions and so sees which devices belong together. The timing
  of join requests and invitations is still visible to the delivery service. Network
  addresses and timing are visible to our servers and to Cloudflare, which sits in front
  of the website and the API (ADR-0078 lists these).
- **Key transparency** runs without an independent witness, and only the web version
  checks it.
- **No backup of message history.** Losing every device loses past messages.
- **Continuous integration** runs only by hand: of the repository's workflows, only the
  spec check runs on pull requests.
