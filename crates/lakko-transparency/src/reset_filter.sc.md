<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- SPDX-FileCopyrightText: 2026 Lakko Contributors -->
<!-- GENERATED SPEC: codespeak behavioral spec for crates/lakko-transparency/src/reset_filter.rs; keep in lock-step with the source (just spec-check). -->

# `reset_filter` — the per-period filter of key resets (spec)

**Module:** `crates/lakko-transparency/src/reset_filter.rs`   **One line:** a
binary fuse filter with 32-bit fingerprints over the `username_hash` of every
reset logged in one 60-second period, and the period arithmetic (ADR-0078
section 7, as built 2026-11-30).

## Why this module exists

A contact's device must learn that a person it knows reset their keys without
asking the directory about each person it knows. Every client downloads the
same filters and tests its own people locally.

## Public contract

- `period_at(unix_secs)` = `unix_secs / 60`; `last_closed_period(unix_secs)`
  is the period before it, `None` in the first minute of 1970.
- `ResetFilter::build(keys)`: folds duplicates, refuses an empty set
  (`Empty`) and more than 65 536 distinct keys (`TooMany`), tries seeds 0 to
  63 in order and keeps the first that builds (`BuildFailed` if none).
  Deterministic: the same set gives the same bytes whatever the input order.
- `contains(key)`: `true` for every member; `true` for a non-member with
  probability 2^-32 per test.
- Wire: `0x01 ‖ seed(8 BE) ‖ count(4 BE) ‖ fingerprint(4 BE) × array_len`,
  where `array_len` follows from `count` alone by integer arithmetic (a
  segment-length table and a Q16 `log2`), so `encode` / `decode` round-trip
  and `encoded_len(count)` is exact.
- `decode`: version `0x01`, count in 1..=65 536, length exactly
  `encoded_len(count)`, else `Malformed`; nothing is allocated before the
  length check.

## Invariants upheld

- No false negatives.
- Sizes are pinned by a test (12 slots for 1 entry, 48 for 19, 77 824 for
  65 536), so a sizing change breaks the build rather than every client.
- A key's three slots are always distinct and in bounds.

## Failure modes

`FilterError::{Empty, TooMany, BuildFailed, Malformed}` with codes `empty`,
`tooMany`, `buildFailed`, `malformedFilter`. No panic on any input.

## What this module does NOT do

- It does not know which keys are resets, nor bind a filter to the log: that
  is `reset_filter_batch`.
- Fingerprint width, period length, the entry bound and the attempt bound are
  chosen, not measured.

## References

ADR-0078 section 7. Tests: `sizes_are_pinned`, `few_attempts_suffice`,
`false_positives_are_rare`, `members_always_hit_and_build_is_deterministic`,
`decode_is_total`, `decode_refuses_every_malformed_shape`. Fuzz:
`reset_filter_open`.
