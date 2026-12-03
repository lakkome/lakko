<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- SPDX-FileCopyrightText: 2026 Lakko Contributors -->
<!-- GENERATED SPEC (codespeak) for crates/lakko-vault/src/retention.rs — behavioral contract, reviewer-facing. Keep in lock-step with the module; the spec-drift gate fails CI if retention.rs changes and this file does not. -->

# `retention` — which message rows a device may let go (spec)

**Module:** `crates/lakko-vault/src/retention.rs`
**One line:** Given a conversation's held rows, the saved-history watermark and the keep count, name the rows the device may delete locally.

## Why this module exists

Since the ADR-0064 amendment of 2026-12-03 every device keeps only the newest messages of each conversation and reads older ones back from the conversation's vault (UX `docs/ux/storage.md` 3.1). Letting a row go that the vault does not hold would lose it for good, so the rule is written once and every client calls it.

## Public contract

- `KEEP_NEWEST_MESSAGES` = 1,000 (chosen, not measured).
- `HeldRow { message_id, pending, pinned }`: one held row. For a message not sent yet, `message_id` is whatever order key the client sorts it by.
- `rows_to_let_go(rows, watermark, keep, history_full) -> Vec<usize>`: indices into `rows`, ascending, each once. The rows are ranked newest first by `message_id` (a stable sort, so equal ids keep their input order); the first `keep` stay. Of the others, a row goes only if the watermark is `Some(w)` with `message_id <= w`, it is not `pending` and not `pinned`. Nothing goes when `watermark` is `None` or `history_full` is true.

## Invariants upheld

- A row above the watermark, a pending row and a pinned row are never named.
- At least `min(keep, rows.len())` rows stay, and every row let go is no newer than every row in the kept window.
- The set of message ids let go does not depend on the input order (proptest over reversed input).
- Pending and pinned rows count toward the `keep` window; they are kept in addition to it, not in place of it.

## Failure modes

None. Total over any input; no panic, no allocation beyond the index vectors.

## What this module does NOT do

It does not delete anything, read a store, or know how the watermark was established; the client records the watermark from a successful vault write or read ([`history_layout`] returns it after a write). It does not decide when a tidy-up runs (the client runs it on going to the background or starting, and not while the conversation is open).

## Attacker exposure

None: every input is the device's own state.

## References

ADR-0064 amendment 2026-12-03 item 1 and 3; UX `docs/ux/storage.md` 3.1, section 8 "The keep rule". Tests: `retention::tests` incl. proptests `never_lets_go_of_what_must_stay`, `the_same_rows_go_whatever_the_input_order`.
