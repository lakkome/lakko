<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- SPDX-FileCopyrightText: 2026 Lakko Contributors -->
<!-- GENERATED SPEC: codespeak behavioral spec for crates/lakko-contacts/src/carried_profile.rs; keep in lock-step with the source (just spec-check). -->

# `carried_profile` — which held profile is carried back after a reset (spec)

**Module:** `crates/lakko-contacts/src/carried_profile.rs`   **One line:** of the
profile envelopes a peer holds under a reset person's retired keys, the one
it carries back to the person (ADR-0101 section 8).

## Why this module exists

A reset device holds no display name. A peer that accepted the reset posts
the profile envelope it holds for the person into the successor conversation
(and a channel return), and the reset device adopts it only when it verifies
under the one previous key the device knows: a reset runs on a device
without keys, which reads only the immediately previous key from the
directory.

An adopted profile keeps its original stamp, so after two or more resets a
peer holds the same stamp under several retired keys. The clients picked the
newest stamp and broke the tie by input order (base64 order on iOS and
Android, oldest first on web), so after a second reset the carried envelope
was usually not the one the reset device could verify, and the name did not
come back.

## Public contract

`RetiredProfile { key, stamp }`: a retired key and the `updated_at_ms` of the
envelope held under it (`None`: none held).

`carried_profile_index(retired_oldest_first) -> Option<index>`:

- The input lists the person's retired keys in retirement order, oldest
  first.
- Walks from the last entry (most recently retired) to the first and returns
  the first entry whose stamp is above 0.
- A missing envelope and a stamp of 0 (a profile never set) are passed over.
- `None` when no entry qualifies: nothing is carried.
- Retirement order beats the stamp: a newer stamp under an older key is not
  chosen while a more recently retired key holds a set envelope.

`carried_profile_key(retired_oldest_first) -> Option<key>`: the key of that
entry.

The same rule serves the channel-return callers that carry a profile
envelope.

## Invariants

- The chosen entry has a stamp above 0 and every later entry has none or 0
  (property test).
- Appending older entries before a list that already has a qualifying entry
  never changes the choice (property test).
- Pure: no clock, no I/O, no secret. It verifies nothing; the receiver still
  verifies the envelope under its previous key.

## Not here

Holding, verifying and adopting the envelope stay with the clients
(`newestHeldEnvelope` callers, `adoptsReturnedProfile`).
