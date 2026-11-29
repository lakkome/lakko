<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- SPDX-FileCopyrightText: 2026 Lakko Contributors -->

# ADR-0075: A recovery email, an account without a saved phrase, and taking an account back with the phrase

- **Status:** Accepted (2026-10-12; the maintainer decided D1 to D8 below,
  including the exception to security invariant #2, and asked for it to be
  built). Core, `services/auth` and the three clients are built and
  unit-tested, see "As built"; nothing was walked on a device, against a
  server or through a mail relay.
- **Date:** 2026-10-12
- **Amended 2026-11-26 (maintainer; designed, not built):** D7 is replaced
  by D9: one of a recovery email, an authenticator app or a passkey is
  required at sign-up; see "Amended 2026-11-26" below.
- **Amended 2026-11-29 (maintainer):** the recovery phrase left the
  "Protect your account" step (D9 below).
- **Amended 2026-11-26 (second; maintainer; designed, not built):** the
  email vault is removed, D3 and D4 and the exception to invariant #2 are
  withdrawn, and a mailed code never returns keys; see "Amended 2026-11-26
  (second)" below.
- **Context:** account recovery, Part 6 (after
  [ADR-0072](0072-recovery-model-simplification.md),
  [ADR-0073](0073-account-key-reset.md) and
  [ADR-0074](0074-account-takeover-resistance.md))
- **Amends (when built):** [ADR-0072](0072-recovery-model-simplification.md)
  (the phrase is no longer shown at sign-up; an email route returns),
  [ADR-0018](0018-recovery-factor-cascade.md) (the list of server factors),
  [ADR-0074](0074-account-takeover-resistance.md) (recall gains a phrase
  arm), and **security invariant #2** (one stated exception, section 2).
- **UX spec:** [`docs/ux/identity-recovery.md`](../ux/identity-recovery.md)
  section 19.

Renumbered from 0067 on 2026-10-13: the main branch had taken 0064 to 0071 for
other decisions. Commit messages before that date name this ADR as 0067, and so do the
migration files of this work, whose bytes are checksummed and were left as written.

## Context

The recovery phrase is hard for ordinary people. Today a person who did not
write it down, has no passkey and no authenticator cannot get back in after
forgetting the password, and loses the account with its username after
losing the only phone. ADR-0072 removed the email one-time code because the
server sees the address when it sends a letter and a mailed code cannot
bring keys.

What a restore brings today, verified in `lakko-backup::BackupPayload`: the
identity seed, the contacts, the MLS group state and the synced state
(folders, pins, read positions). It does not hold message text; past
messages come only from another device.

## Maintainer decisions (2026-10-12)

- **D1.** The server keeps a value derived from the **username and the
  address together**, never the address.
- **D2.** The phrase is **not shown at sign-up**. An account starts without
  a saved phrase and the person may save one later in Settings.
- **D3.** While **no phrase is saved**, a mailed code restores **full
  access**: the same keys, contacts and chats. The person is told plainly
  that this protection is only as strong as the mailbox. *(Withdrawn
  2026-11-26: the email vault is removed.)*
- **D4.** The exception to invariant #2 that D3 requires is accepted
  (section 2). *(Withdrawn 2026-11-26 with D3.)*
- **D5.** Once **a phrase is saved**, a mailed code changes the password
  only; a key reset remains possible afterwards as its own action.
- **D6.** A person who holds the phrase can **take the account back for a
  limited time** after such a reset.
- **D7.** Adding an email may be skipped, with a warning. *(Replaced by D9,
  2026-11-26: a second factor is required.)*
- **D8.** When the account has an authenticator, its code is required in
  addition to the mailed code, in both modes.

## Decision

### 1. Two modes of an account

| | **Mail-protected** (no phrase saved) | **Phrase-protected** (phrase saved) |
|---|---|---|
| Mailed code gives | new password and the keys | new password only |
| Keys on a new device | another device, passkey with keys, the mailed code | another device, passkey with keys, the phrase |
| Server holds | `email_key` and an **email vault** | `email_key` only (if an email was added) |
| After a hostile reset | ADR-0074 recall from an old device | that, or recall with the phrase from any device |

A third state exists: no phrase saved and no email added. Such an account
rests on the password and the devices that hold it; the person was warned
(D7).

The device still generates the 12-word phrase at sign-up and derives the
identity from it (ADR-0017 is unchanged); it just does not show it.

### 2. The email vault, and the exception to invariant #2

In mail-protected mode the client seals the 16-byte phrase entropy and the
server stores it:

```
vault_key = Argon2id(login_handle(32) ‖ len ‖ normalised address,
                     salt = "lakko/email-vault/v1" ‖ vault_salt(16))
sealed    = lakko_mnemonic::vault seal (44 bytes, as the passkey vault)
```

`email_vaults(account_id PK, vault_salt, sealed_entropy)`, wrapped again at
rest under `LAKKO_VAULT_ENC_KEY`. The server releases `(vault_salt,
sealed_entropy)` only in the answer to a verified mailed code (and TOTP
code, D8). The client re-derives the key from the username and address the
person typed, opens the vault, rebuilds the phrase and runs the **existing**
phrase restore: the fail-closed bundle check, the recovery login, the backup
restore and "Choose a new password". Nothing downstream is new.

**The exception, stated as it is.** The server handles the address in the
clear when it sends a letter, at enrolment and at every recovery, and it
holds the salt and the blob. An operator who records the address can open
the vault and derive the account's keys. So for a mail-protected account
invariant #2 ("the server only sees ciphertext and public artefacts; no
root keys") does not hold against the operator, nor against anyone who
controls the mailbox and knows the username. It still holds against a copy
of the database taken without the addresses (the attacker must guess the
address per account through Argon2id and, for a live database, unwrap the
at-rest key).

Proposed wording for invariant #2, for the maintainer to apply to
`CLAUDE.md`: "Exception (ADR-0075): for an account whose owner has not saved
a recovery phrase, the server holds the phrase entropy sealed under a key
derived from the username and the recovery email address; the operator, who
sees that address when sending mail, can open it. Saving a phrase ends the
exception for that account."

### 3. Saving a phrase ends the exception by changing the keys

Deleting the vault is not enough: a copy taken earlier still opens the same
phrase. So "Save a recovery phrase" in Settings is the ADR-0074 key
**rotation** (a new phrase and identity, the other devices kept, contacts
see nothing), followed by deleting the vault. The words shown are the new
ones. From then on the account is phrase-protected. Needs the fresh-auth
grant, as rotation does.

Going back (discarding the phrase to return to mail-protected mode) is not
offered.

**Amended 2026-11-01 (maintainer).** The reason above holds only for an
account that had an email vault: a phrase that never left its devices has no
earlier copy to outrun. So the rotation is now conditional:

- **The current phrase was never in an email vault:** "Save a recovery
  phrase" shows the words the device already holds, runs the same three-word
  check and calls `POST /account/phrase/saved`, which needs the fresh-auth
  grant, sets `accounts.phrase_saved` and writes the notice. Nothing else
  changes: no new identity, no key generation, no predecessor.
- **The current phrase was ever sealed in an email vault**
  (`accounts.phrase_in_vault`, set on the vault write and cleared only by what
  changes the phrase, so removing the email does not reopen the cheap path):
  the rotation of this section, unchanged. `POST /account/phrase/saved`
  answers `409 phrase-save-needs-rotation`.

`GET /account/phrase` (bearer) answers `{saved, rotation_needed}`, on a server
with no mail set up too, so the client knows which path it is on before any
word is shown. A client that does not hold the phrase rotates.

Found walking the base scenarios: every account that saved its phrase at
sign-up had rotated, and so talked under a key its phrase did not hold
(ADR-0074 section 3.7). The rotation there bought nothing, since no vault
existed.

### 4. What the server stores for the address

`recovery_emails(account_id PK, email_key BINARY(32), created_at)` with

`email_key = keyed-BLAKE3(LAKKO_AUTH_EMAIL_PEPPER,
"lakko/auth/recovery-email/v1" ‖ login_handle(32) ‖ len(2 BE) ‖ address)`

The address is normalised (trimmed, lower-cased as a whole, one `@`, 3 to
254 bytes, no control characters or inner white space, a non-empty part on
each side of the `@`; no provider rules). It is never stored or
logged. With the database and the pepper, a suspected (username, address)
pair can be confirmed; without the pepper it cannot. Pepper unset: every
route here answers `503 recovery-email-disabled` and an anonymous
`GET /recovery-email/available` answers `{available: false}`.

### 5. Codes

`email_challenges(id, account_id, purpose, code_key, pending_key NULL,
attempts, expires_at)`: six digits by rejection sampling, stored as a keyed
hash, 10 minutes, five tries, one live challenge per (account, purpose).

### 6. Enrol, replace, remove (bearer, fresh-auth grant)

- `POST /recovery-email/enrol/start {fresh_grant, handle, address}` ->
  `{challenge_id, vault_salt, resend_after_secs}` (the handle must be the
  account's bound handle).
- `POST /recovery-email/enrol/finish {challenge_id, code,
  sealed_entropy?}` upserts `email_key` and, in mail-protected mode, the
  vault. The client seals after start, so the vault is bound to the address
  being confirmed.
- `DELETE /recovery-email {fresh_grant}` removes both rows.
- `GET /recovery-email` -> `{enabled, vault}` for the session's account.
- Re-binding the login handle deletes both rows in the same transaction.

Sign-up counts as fresh auth, so the email step right after it asks for
nothing more.

### 7. Recover (anonymous)

- `POST /recovery-email/recover/start {handle, address}` always answers
  `{challenge_id, resend_after_secs}`; an unknown handle resolves to a
  stand-in (ADR-0054 S5); the letter is queued only on a match and sent
  asynchronously, so a match and a miss answer alike.
- `POST /recovery-email/recover/verify {challenge_id, code}` -> `{ticket,
  totp_required}` or one uniform `401 code-refused`.
- `POST /recovery-email/recover/totp {ticket, code}` when required.
- `POST /recovery-email/recover/open {ticket}` -> either
  `{mode: "vault", vault_salt, sealed_entropy}` (the client continues with
  the phrase restore; the ticket is spent) or `{mode: "password"}`.
- `POST /recovery-email/recover/password/{start,finish}` (password mode
  only): OPAQUE registration for `KIND_PASSWORD` under the ticket; `finish`
  in one transaction under the account row lock captures the ADR-0074 recall
  anchor, replaces the password envelope, writes the account notice and
  answers the session pair. It mints no fresh-auth grant.

In vault mode the password is changed by the existing `/password/reset/*`
on the recovered recovery credential, which already captures the anchor.

### 8. Taking the account back with the phrase (D6)

ADR-0074's recall needs an old device (for the old seed) and the old
password (checked against the anchored envelope). A person who holds the
phrase has the old seed without a device and may not know the old password.
So:

- The recall anchor also keeps the **recovery envelope** in force at
  capture (it is derived from the phrase).
- `POST /account/recall/{status,start,finish}` accept a second proof: the
  statement signed by the anchor key, as today, plus an OPAQUE login
  against the anchored **recovery** envelope instead of the password one.
- A device with no cached account names it by login handle on these
  routes; the answer stays the one uniform `recall-refused`.
- The window is the anchor's, 30 days. The outcome is the existing recall:
  the reset transaction with a new password, TOTP and passkeys cleared.

This arm exists only for a phrase-protected account. In mail-protected mode
whoever recovers by mail holds the same phrase as the owner, so the phrase
proves nothing; there the owner has ADR-0074's device recall only.

### 9. Telling the account's own devices

`account_notices(id, account_id, kind, at)`, kinds: password changed by
email, account restored by email, recovery email added / replaced /
removed. `GET /account/notices?after=<id>` (bearer), fetched at session
landing, a local seen cursor, pruned after 60 days. No address, no device
detail. A server table because the acting device may hold no keys.

### 10. Limits, sending

New `Scope` numbers (6 to 8 stay retired): letters per login handle,
letters per account, verify attempts per handle, vault opens per account,
plus the per-address bucket. Defaults chosen, not measured. A `MailSender`
trait with a log-only default and an SMTP sender (`lettre` returns as a
dependency of `services/auth` only); letter text from the l10n catalog in
the requesting device's language.

### 11. Clients

UX section 19: sign-up without the phrase, the "Protect your account" step,
the Settings rows, "Save a recovery phrase", the email row in **Get back
in**, the notices, and the phrase arm of "take the account back". The
three-word row is shown only on a device of a phrase-protected account.
Core: a seal / open pair for the email vault in `lakko-mnemonic` (the
Argon2id derivation, parameters to be measured), on both FFI surfaces.

## Stated costs

- **A mail-protected account is as safe as its mailbox and as its
  operator.** Whoever reads the mailbox and knows the username becomes the
  owner, with the keys, and reads what is sent to the account from then on.
  The owner's signed-in devices show a notice; from there the owner can
  choose a new password, remove the email and save a phrase (which changes
  the keys). It is a race between two parties holding the same keys, and
  the document does not claim otherwise.
- **A phrase-protected account loses the password to the mailbox**, and
  through it a key reset in two steps. TOTP, the notice, device recall and
  now phrase recall stand against it.
- Saving a phrase depends on key rotation (ADR-0074 T5/T6), which is built
  and unit-tested but has never been walked.
- No phrase and no email: a forgotten password with no passkey or
  authenticator cannot be recovered, and a lost only phone loses the
  account.
- An authenticator on the lost phone blocks the mail route (D8). The
  enrolment screens say so.
- Changing the username drops the email and the vault. A forgotten address
  or username cannot be looked up.
- The server sees (handle, address) for the length of a request; the mail
  relay sees the address.

## Invariants

- **#1** holds: a hash for recovery, the address never stored.
- **#2** gains the exception of section 2, limited to accounts without a
  saved phrase.
- **#3** untouched (no `lakko-mls` change). **#6** holds: saving a phrase
  is a proven rotation.
- **#4, #5, #7** untouched.

A gap entry is to be minted in `docs/security/known-gaps.md` when this is
built, naming the exception and its two adversaries.

## Alternatives considered

- **A recovery file the person mails to themselves.** No server trust; the
  maintainer rejected it as unusable.
- **Mail as a notification channel.** Rejected: the server would hold the
  address.
- **A mailed code that only resets the keys for everyone.** No exception to
  #2, but a person without a phrase loses contacts, folders and group state
  on every lost phone; the maintainer rejected that.
- **Sealing the vault under the password as well.** The route exists for a
  forgotten password.
- **An OPRF-derived vault key.** Rate-limits guessing, but the operator
  evaluates its own OPRF and sees the address, so it does not remove the
  exception.
- **Keeping the same keys when a phrase is saved.** Leaves every earlier
  copy of the vault valid.

## Sprint plan

1. Core: the email-vault seal / open in `lakko-mnemonic`, FFI, fuzz of the
   open path; Argon2id parameters measured on the three platforms.
2. `services/auth`: migrations, enrol / recover / open / password routes,
   notices, limits, log-only sender; the recall anchor's recovery envelope
   and the phrase arm; DB-gated tests (a match and a miss are
   indistinguishable; the vault leaves only after the code and TOTP; the
   anchor is captured).
3. SMTP sender, letter templates, infra configuration.
4. Web, iOS and Android per UX section 19, in one pass, including sign-up
   without the phrase and "Save a recovery phrase" over rotation.
5. `lakko-security` on request; the invariant wording and the gap entry.

## As built (2026-10-12): core and server

Host-tested only: `lakko-mnemonic` 43 tests, `lakko-ffi-uniffi` 338,
`lakko-ffi-wasm` 228, `lakko-svc-auth` 188 + 2 against the local MariaDB. No
letter was ever sent through a real relay (`SmtpSender` only compiles); no
fuzzer was run; bindings and native libraries were not rebuilt by these
sprints.

**Core** (`lakko-mnemonic`): `recovery_email::normalize_recovery_email` (the
one address rule, used by the vault and by auth) and
`vault::{seal,open}_entropy_under_email`; on UniFFI and wasm as
`normalizeRecoveryEmail`, `emailVaultSeal`, `emailVaultOpen`; fuzz target
`email_vault_open` (skips Argon2id). Differs from section 2: an HKDF step
with its own `info` sits between Argon2id and the seal, so a passkey blob
and an email blob never open each other; the address rule also refuses
inner white space and an empty part before or after `@`; Argon2id runs at
the backup's parameter set (64 MiB, t=3, p=4), not measured for this use and
not carried in the blob.

**Server** (`services/auth`, migration `0033`): the routes of sections 6, 7
and 9, the recall phrase arm, `lettre` 0.11 for SMTP (rustls), scopes 17 to
20. Differs from the text above:

- The feature needs `LAKKO_AUTH_EMAIL_PEPPER`, `LAKKO_VAULT_ENC_KEY` and
  `LAKKO_AUTH_HANDLE_PEPPER`.
- `accounts.phrase_saved` records the mode, since a second device cannot
  learn it otherwise. It is set by `phrase_saved: true` on
  `POST /account/keys/rotate/finish` (a fresh-auth grant does not survive
  the rotation, so a separate call could not carry one) or by
  `DELETE /recovery-email/vault`.
- A ticket table (`email_tickets`) rather than a rewritten challenge row.
- A key rotation and a key reset delete the email vault (it seals the old
  phrase); a reset keeps `recovery_emails`, a recall deletes it too. **A
  mail-protected account therefore has no vault after a reset until the
  person types the address again**, because no device keeps the address.
- The recovery letter counter per account, when spent, sends nothing and
  answers as usual (a `429` there would reveal a match).
- `recover/verify` charges its per-handle counter after the challenge
  lookup (it carries no handle).
- Recall by handle: the statement carries the first 16 bytes of the handle
  in its account field (the statement format was not changed).
- Letters are English only; `lang` is accepted and ignored.

**Accepted cost (maintainer, 2026-10-12).** ADR-0072 keeps the phrase on
every device of the account, wrapped under the device's hardware-backed key.
With the phrase arm, the old seed alone recalls a phrase-protected account,
so ADR-0074's rule that a device's stored keys without the password are not
enough no longer holds for these accounts. Reaching the seed needs code
running as the app on an unlocked device (the storage cannot be decrypted
elsewhere, and the app never shows the phrase without the password). The
maintainer accepted this; an extra mailed code was considered and not added,
since it would do nothing for an account with no email.

## As built (2026-10-12): the three clients

Unit tests only: web vitest 4921, iOS `LakkoTests` 3430 (0 failures, 2
skipped), Android 3619 on the host JVM (the native `.so` was not rebuilt, so
the vault seal / open, OPAQUE and the rotation are compiled there, never
executed). The server suite is 190 + 2 after two additions the clients
needed: `totp` on `GET /recovery-email` and `since_ms` on
`GET /account/notices`. Nothing was walked; no passkey ceremony ran; the new
routes are exercised on iOS and web through scripted ports, not against a
stubbed server.

One behaviour on the three clients:

- Sign-up shows no phrase. The step after it has three rows, email, passkey
  (added the same day at the maintainer's request, where the device can use
  passkeys) and phrase; a confirmed email or a created passkey returns to the
  step with the row marked done, `Continue` replaces `Not now` once a row is
  done, a saved phrase ends the step. A guest account (call-link join) sees
  neither the phrase nor the step.
- `accountProtection(enabled, vault, phraseSaved)`: phrase, else email when
  `enabled && vault`, else none; "add your email again" when
  `enabled && !vault && !phraseSaved`. The no-way-back banner is not shown to
  an account with a passkey.
- The email flow: start, code, authenticator when required, new password,
  and only then `recover/open`; vault mode runs the existing phrase restore,
  password mode the ticket routes. A vault that does not open shows one line
  and returns to the list. Vault calls run off the main thread.
- Saving a phrase is the ADR-0074 rotation with no device removed and
  `phrase_saved: true`; the words appear after the commit.
- **New words are shown only to a phrase-protected account.** After a
  remove-and-change-keys rotation, a reset or a recall, an account without a
  saved phrase sees no words and is asked to add its email again.
- The three-word surfaces and `Show phrase` exist only for a
  phrase-protected account. Restore your keys hides the phrase row for an
  account without one and offers `Email code` when a vault exists.
- Notices: fetched at each landing; a device with no cursor asks for the
  last 30 days; a device's own action is suppressed by a per-kind marker
  for 10 minutes; `It was not me` opens one screen where the password can be
  changed without another proof for ten minutes (reached from a notice
  only), with remove-email and save-phrase under it.
- Take back with the phrase on the 18.4 form and from Get back in.

Not built, or different:

- The username-change warning and a button behind "Choose a username
  first": no client has a username-change or claim-username screen.
- A reset started while the account's mode cannot be read (offline) treats
  the account as not phrase-protected and shows no words there; they stay
  on the device and the flag corrects at the next landing.
- The device-less phrase recall does not replay an unanswered `finish` on
  Android.
- Android: the done mark is text in the row title; the email row of
  Restore your keys uses another icon; the wordless publish-owed screen's
  title and second paragraph are stand-in strings.
- Web: the passkey screen opened from the step still carries the sign-up
  era title; the passkey list is read once when the step opens.
- No component-level tests of the new screens on any client; the pure rules
  and step machines are tested.
- Translations: the 85 new catalog keys are machine-translated into the ten
  languages (2026-10-13); the 29 security-critical ones render in English
  until a native review. Letters are English only.
- Deployed to the test stack on 2026-10-13 with letters through Zoho
  (`smtppro.zoho.eu`, a dedicated mailbox; SPF, DKIM and DMARC published);
  no letter had been sent and nothing had been walked there at the time of
  writing.
- No client can change a username, and a guest cannot claim one. The auth
  side of a rename exists (handle replace, which drops the recovery email);
  discovery treats names as immutable and the username certificate cannot
  be superseded, so a rename needs its own decision.

## Amended 2026-10-13: the account's devices keep the address

Maintainer's decision. As first built, no device kept the address, so every
event that drops the email vault (a key reset, a rotation, saving nothing)
left a mail-protected account without one until the person typed the
address again. The address is now kept by the account's own devices:

- On the device, wrapped under the device key; between the account's
  devices and in the phrase-sealed backup as one register of the synced
  state (`lakko-sync`, carried like the lineage register). The server
  stores what it stored before: the keyed hash, never the address.
- `PUT /recovery-email/vault {address, vault_salt, sealed_entropy}`
  (bearer, no fresh-auth grant): the server recomputes the key from the
  account's bound handle and the address, requires it to equal the stored
  one, requires that no vault exists and that no phrase is saved, and
  stores the vault under the client-chosen 16-byte salt. No letter: the
  address is the one already confirmed. A session that also knows the
  address can therefore install a vault only where none exists; one sealing
  the wrong entropy fails the restore's bundle check later, so the worst
  case is a recovery that does not work, not a takeover.
- After a reset, a rotation that is not "save a phrase", or a restore, a
  device that holds the address re-seals at once. "Add your email again"
  remains only where no device holds the address, and after a recall (which
  deletes the stored key, so the address must be confirmed by a letter
  again; the form is pre-filled).
- Settings shows the address on a device that holds it.

Cost: the address is on the account's devices and in its backup; someone
who gets into an unlocked device learns it.

Built 2026-10-13 on the core (`lakko-sync` recovery-email register, entry
tag 11, envelope `lakko/sync/recovery-email/v1\0`), `services/auth`
(`PUT /recovery-email/vault`, which also takes `handle`; its own limit scope,
10 a day, charged before the address is compared) and the three clients;
unit tests only. On every client a write made before the synced state has
loaded waits in memory, so an app closed in that moment loses the address
and asks for it again. A username change keeps the recovery email when the
device holds the address ([ADR-0076](0076-username-change.md)).

## Amended 2026-10-16: what keeps the vault from whom, and the logs

What protects a mail-protected account's vault, stated per party:

- **A copy of the database alone** opens nothing: the vault body is wrapped
  at rest under `LAKKO_VAULT_ENC_KEY`, and the address is stored only as
  `email_key`, keyed by `LAKKO_AUTH_EMAIL_PEPPER`; both live in the
  environment, not in the database. A thief with the database and the
  environment still has to know the person's address; that stops a mass
  opening, not a targeted one.
- **The operator** sees the address whenever a letter is sent (enrol and
  recovery) and holds both environment secrets, so it can open the vault of
  any account whose address it records. Nothing but not recording it stands
  in the way; this is the invariant #2 exception this ADR states, unchanged.
- **The mail relay** (on the test stack, an external SMTP provider) sees
  every address it delivers to and keeps whatever logs it keeps; it does not
  see the vault or the account.

What changed: the recovery-email log lines no longer carry the account id
(seven `info!` lines and the password-replaced line). With the account id
beside the moment a letter left, the service log and the relay's log
together named the address of the account. A route test drives enrol, a
recovery by mailed code and the vault release under a log capture and
fails if the output holds the address (as typed or normalised) or the
account id (URL-safe base64, standard base64, hex): `recovery_email_tests::
the_recovery_flow_logs_neither_the_address_nor_the_account`. The address
itself was never logged, and a relay error is reduced to its kind because
the relay's answer can quote the recipient. The client logs carry error
types only.

## Amended 2026-11-26: a second factor is required at sign-up

Maintainer decision, 2026-11-26. Designed, not built. UX:
`identity-recovery.md` 19.1a (the step), 19.1b (the authenticator setup),
19.1c (the landing rule and the last factor); plan: ADR-0101 "Plan amended
2026-11-26". Taken together with [ADR-0073](0073-account-key-reset.md)'s
amendment of the same day: a key reset now needs the password and a second
factor, so an account without one could never reset.

- **D9 (replaces D7).** The "Protect your account" step requires one of: a
  recovery email, an authenticator app, a passkey. The 12-word phrase stays
  on the step as an optional extra and does not count: with the phrase no
  reset is needed, and a person who loses it is left with no factor. There
  is no `Not now`, no "Continue without protection?" and no "This account
  has no way back in." banner. The authenticator row is new on the step.
  **Amended 2026-11-29 (maintainer):** the phrase is no longer on the
  step; the step offers the three factors only. The phrase is offered in
  the "Your chats depend on your password" dialog after the step and in
  Settings (UX `identity-recovery.md` 19.1a, 19.1d).
- **Section 1's third state is gone.** "No phrase saved and no email added"
  used to mean "rests on the password and the devices; the person was
  warned". Now such an account has an authenticator or a passkey, and its
  way back after losing every device is a key reset (password and that
  factor), after which ADR-0101 brings its conversations back. The two
  account modes of section 1 are unchanged: an email added on the step makes
  the account mail-protected (the email vault, D3) as today; an account
  protected by an authenticator or a passkey only has no vault.
- **The authenticator is always offered.** `services/auth` refuses to start
  without `LAKKO_TOTP_ENC_KEY` (ADR-0073, amended 2026-11-26), so every
  sign-up has at least that row, whether mail is set up and whether the
  device can use passkeys.
- **Enforcement.** The clients give the step no exit and show it again at
  every session landing to an account with a username and none of the three
  (UX 19.1c); this also catches an account left with none after a reset that
  deleted its only passkey, or after a recall. The server refuses to remove
  the last of the three (`409 last-factor` on `DELETE /recovery-email`,
  `DELETE /webauthn/credentials/{id}`, and a handle change that would drop
  the recovery email). The server does not refuse a session to an account
  without a factor; see the open question below.
- **The username change** drops the recovery email (section 6). When it is
  the last factor, the change must carry the address (ADR-0076 section 2:
  the key moves to the new handle with no letter), else it is refused.
- **The email as a reset factor.** The reset's email factor uses its own
  challenge purpose and never releases the vault. On a mail-protected
  account the client offers the section 7 restore beside it, which brings
  the keys back without a reset. When a reset was confirmed by email, the
  resetting device still holds the typed address and stores the new
  phrase's vault through `PUT /recovery-email/vault` (no letter), since the
  reset deletes the old one.
- **D8 unchanged.** A mailed code still asks for the authenticator code when
  the account has one. More accounts will have one now; when it lives only
  on the lost phone, the email route ends at that step. The sign-up row says
  so ("If the app is only on this device, you lose it with the device.").
- **Guest accounts** (ADR-0032) have no username and no step; `Create
  account` after a call ends on the required step like any sign-up.

**Decided 2026-11-26 (maintainer): no server refusal or sweep.** An
account with a username and no factor gets no refusal and is not swept. The
clients already give the step no exit, the server keeps the last factor, and
the only way to an account without one is a modified client, whose own
account then cannot reset; a server refusal would also have to exempt the
seconds between the username bind and the first factor, and the account
after a reset, which is exactly where it would misfire.

**Decided 2026-11-26 (maintainer): the authenticator may be the only
factor**, with a warning. When it is the account's only second factor and no
phrase is saved, the sign-up step and Settings say that losing the app loses
the account; with a phrase saved, that losing both does (UX 19.1a, 19.1c).

**Owned channels and the two account modes** (ADR-0101 section 7, settled
2026-11-26). The list of the channels an account owns is under two locks:
one opened by the password, a server half and a second factor, one opened
by the account keys. A mail-protected account that lost every device and
forgot the password gets its keys back from the email vault (section 7 of
this ADR) and so opens the keys lock: its channels come back without a
reset, and the operator, which can already open the vault (section 2), gains
nothing new. A phrase-protected account that lost the phrase, every device
and the password gets only a new password by mail; the password lock was
made with the old one, so its owned channels are lost, while its chats and
groups still come back from contacts after a reset.

**Invariants.** #1 and #2 unchanged (an authenticator secret is an ACCESS
verifier in the OPAQUE-envelope trust class, ADR-0018; a passkey is a public
key). No `lakko-mls` change.

## Amended 2026-11-26 (second): the email vault is removed

Maintainer decision, 2026-11-26. Designed, not built. Where this section
and anything above it differ, this one holds; it supersedes, in the first
2026-11-26 amendment, the bullet "The email as a reset factor" (its vault
re-seal) and the paragraph "Owned channels and the two account modes".

**Why.** The vault was sealed under a key stretched from the login handle,
the address and a server-held salt. The operator sees the address at
enrolment and at every recovery, and can guess it (usernames are public,
addresses follow from them often enough), and holds the salt and the
at-rest key: the vault was in effect protected by server secrets only. With
ADR-0101 (contacts give a reset account its conversations back) the same
operator could also have minted resets; ADR-0101 section 10 closes that with
a reset seal, and a vault the operator can open would undo it.

**Decision.**

- **D3 and D4 are withdrawn.** A mailed code never returns keys. The
  exception to invariant #2 of section 2 is **withdrawn**; its text in
  CLAUDE.md is the maintainer's to remove.
- **One kind of account.** The two modes of section 1 collapse: for every
  account a mailed code gives a new password (D5, now for every account),
  signs in, and serves as a second factor for a key reset (ADR-0073,
  amended 2026-11-26). Keys come back from another device, a passkey that
  restores keys, or the phrase; conversations come back after a reset only
  when the reset is sealed (ADR-0101 section 10).
- **Section 3 (saving a phrase changes the keys) is withdrawn:** no copy of
  the phrase ever left the device, so saving it shows the words, checks
  three, and republishes the account's seal announcement with a phrase seal
  (ADR-0101 section 10). No rotation.
- **Section 8 (recall with the phrase) applies to every account:** nobody
  gets the words by email any more. It serves, in practice, a person who
  saved the phrase.
- **D6, D8 and D9 stand.**

**Removed in the build** (flag day; nothing deployed for users):

- `services/auth`: the `email_vaults` table, `vault_salt` in
  `email_challenges`, the columns `accounts.phrase_in_vault` and
  `accounts.phrase_saved`; the routes `PUT /recovery-email/vault`,
  `DELETE /recovery-email/vault`, `POST /recovery-email/recover/open` (a
  verified code, and the authenticator code when required, lead straight to
  `/recovery-email/recover/password/{start,finish}` under the ticket),
  `GET /account/phrase` and `POST /account/phrase/saved`; `vault_salt` in the
  enrol start answer and `sealed_entropy` in the enrol finish body; `vault`
  and `phrase_saved` in `GET /recovery-email` (which answers `{available,
  enabled, totp}`); `phrase_saved` in `/account/keys/rotate/finish`; the
  `409 phrase-saved` and `409 phrase-save-needs-rotation` refusals; the
  notice kinds `AccountOpenedByEmail` (2) and `PhraseSaved` (6), retired and
  not reused (another device learns that a phrase was saved from the seal
  announcement); `Scope::EmailVaultOpen` (20) and `Scope::EmailVaultStore`
  (21), retired and not reused. The recovery email is on with
  `LAKKO_AUTH_EMAIL_PEPPER` and `LAKKO_AUTH_HANDLE_PEPPER`;
  `LAKKO_VAULT_ENC_KEY` stays for the passkey vault only.
- `lakko-mnemonic`: `vault::seal_entropy_under_email`,
  `open_entropy_under_email`, `EMAIL_VAULT_SALT_LEN`,
  `EMAIL_VAULT_SEALED_LEN`; on both FFI surfaces `emailVaultSeal` and
  `emailVaultOpen`. `normalizeRecoveryEmail` stays (it builds the address
  the server's `email_key` is made from).
- The clients: the vault seal at enrolment, the vault re-seal after a reset
  or a rotation, the vault open on recovery, every "mail-protected" branch
  and its copy (UX `identity-recovery.md` 19, amended 2026-11-26).

**What "a phrase is saved" means now.** The account's current seal
announcement lists a phrase seal. The server keeps no flag; every client
reads the announcement (its own account's, from the bundle it publishes).

**Stated cost.** A person who forgets the password, saved no phrase and has
no passkey that keeps the chats can still get in (a mailed code) and reset,
but the reset is unsealed: the account starts over and its conversations
and owned channels do not come back. The app says so in advance (UX 19.1d).

**Invariants.** #2: the section 2 exception is withdrawn. #1 unchanged (the
server still keeps only `email_key`). No `lakko-mls` change.

**As built in the services, 2026-11-27 (S7; `services/auth`, DB-tested
against a local MariaDB, not deployed; the clients still call the removed
routes until S8 / S9).** Migration `0045_remove_email_vault.sql` drops
`email_vaults`, `email_challenges.vault_salt`, `email_tickets.password_mode`,
`accounts.phrase_saved`, `accounts.phrase_in_vault` and
`recall_anchors.mail_protected`, and deletes stored notices of kinds 2 and
6. Removed as listed above, plus what followed from it:

- `enrol/start` answers `{challenge_id, resend_after_secs, expires_in_secs}`,
  `enrol/finish` takes `{challenge_id, code}` and answers `{enabled}`,
  `GET /recovery-email` answers `{available, enabled, totp}`.
- `recover/verify` answers `{ticket, totp_required, expires_in_secs}` as
  before; the password routes need only that the authenticator step, when
  required, passed (`403 totp-required`); `409 wrong-mode` is gone with the
  ticket's mode.
- `PUT /auth/login-handle`'s `recovery_email` object is `{address}`.
- The recall's phrase arm serves every anchor that kept a recovery envelope
  (it was refused for an account that had a vault at capture).
- `src/phrase_saved.rs` is deleted; a key rotation no longer takes
  `phrase_saved` (an unknown field in the body is ignored).
- The recovery email is on with `LAKKO_AUTH_EMAIL_PEPPER` and
  `LAKKO_AUTH_HANDLE_PEPPER`.
- The last factor: `DELETE /recovery-email` and a handle change that would
  drop the email answer `409 {"error":"last-factor"}` when the account has
  no confirmed authenticator and no passkey (ADR-0073's note of the same
  date has the rule).
- The email as a reset factor: ADR-0073's note of the same date.

## References

ADR-0017, ADR-0049 (the passkey vault's blob shape), ADR-0054 (login handle,
stand-ins, limits), ADR-0072, ADR-0073 (fresh-auth grant, key reset),
ADR-0074 (recall anchor, rotation).
