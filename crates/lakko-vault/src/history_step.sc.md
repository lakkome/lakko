<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- SPDX-FileCopyrightText: 2026 Lakko Contributors -->
<!-- GENERATED SPEC (codespeak) for crates/lakko-vault/src/history_step.rs — behavioral contract, reviewer-facing. Keep in lock-step with the module; the spec-drift gate fails CI if history_step.rs changes and this file does not. -->

# `history_step` — which part of the saved history to read next (spec)

**Module:** `crates/lakko-vault/src/history_step.rs`
**One line:** From a head's chunk table and its tail, name the step (tail or chunk number and version) holding the next older messages, or holding a given message.

## Why this module exists

A device holds only the newest messages of a conversation; scrolling up and jumping to an older message read the vault one step at a time (UX `docs/ux/storage.md` 3.2, 3.3). Every client must ask for the same step, so the choice is written once.

## Public contract

- `HistoryStep::{Tail, Chunk { number, version }, Nothing}`. A chunk's number is its index in the head's chunk table (the storage route `chunk/{n}`); its version comes from the table.
- `next_older_step(chunks, tail_first_id, before_id)`: `before_id` is the oldest message the device holds (`u64::MAX` when none). If the tail's lowest id is below `before_id`, the tail (it is newer than every chunk). Otherwise the chunk, among those with `first_id < before_id`, with the highest `last_id`, a later table entry winning a tie. `Nothing` when no chunk qualifies.
- `step_holding(chunks, tail_first_id, message_id)`: the chunk whose range `first_id..=last_id` covers the id (highest `last_id`, later entry on a tie); else the tail when its lowest id is at or below the id; else `Nothing`.

## Invariants upheld

- Neither function assumes the table is sorted or non-overlapping; the answer depends only on the ranges (proptest `a_step_found_matches_its_question`).
- A returned chunk satisfies the question asked (`first_id < before_id`, or covers the id).
- A covering range does not prove the message is in the chunk (a non-message journal row has no saved row); the caller reads the step and looks.

## Failure modes

None. A table with more than `u32::MAX` entries (which the codec cannot decode) would yield `Nothing` rather than a truncated number.

## What this module does NOT do

It does not fetch, open or merge; merging a read step into the timeline is `merge_messages`. It does not track loading, offline or failed states.

## Attacker exposure

The chunk table comes from the account's own vault, opened under the account's key; a hostile storage tier can only serve an older genuine head. The functions are total on any table.

## References

ADR-0064 amendment 2026-12-03 item 1; UX `docs/ux/storage.md` 3.2, 3.3, section 8 "Older-step paging". Tests: `history_step::tests`.
