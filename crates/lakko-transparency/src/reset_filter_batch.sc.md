<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- SPDX-FileCopyrightText: 2026 Lakko Contributors -->
<!-- GENERATED SPEC: codespeak behavioral spec for crates/lakko-transparency/src/reset_filter_batch.rs; keep in lock-step with the source (just spec-check). -->

# `reset_filter_batch` — the reset-filter leaf, chain and batch (spec)

**Module:** `crates/lakko-transparency/src/reset_filter_batch.rs`   **One
line:** the KT-log leaf a period's reset filter is committed by, the hash chain
across periods, and the client-side verification of a downloaded batch against
the witnessed root (ADR-0078 section 7, as built 2026-11-30).

## Why this module exists

A filter the server could change per client would let it hide one person's
reset from one contact. Putting a leaf per period in the witnessed log, chained
from period to period, makes the filters single-valued for every client that
verifies them.

## Public contract

- `filter_hash(bytes)` = `BLAKE3("lakko/transparency/reset-filter-hash/v1\0" ‖
  bytes)`; an empty period hashes zero bytes.
- `next_chain(prev, period, count, filter_hash)` =
  `BLAKE3("lakko/transparency/reset-filter-chain/v1\0" ‖ prev ‖ period(8 BE) ‖
  count(4 BE) ‖ filter_hash)`; the first period's `prev` is 32 zero bytes.
- `ResetFilterLeaf::canonical_bytes()` =
  `"lakko/transparency/reset-filter-leaf/v1\0" ‖ period ‖ count ‖ filter_hash
  ‖ chain`, 116 bytes; `for_period(prev, period, filter)` builds it.
- `ResetFilterBatch::{encode, decode}`: the wire form in the module docs;
  decode refuses a wrong version, a range over 1440 periods, `head < to`, a
  leaf index outside the root, more than 32 co-signatures, a path longer than
  64, more entries than periods, entries out of order or outside the range, an
  empty or oversized filter, more than 16 MiB of filters, and trailing bytes.
- `verify_reset_filter_batch(bytes, held, operator, witness, now)`: decode;
  operator signature; witness quorum (log `Kt`) when a policy is given, a
  threshold of 0 refused; against `held`: `Rollback` when the batch ends
  before it, `Gap` when it starts later than the period after it,
  `ForkedChain` when the recomputed chain differs at the held period (or
  `prev_chain` differs when the batch starts right after it); the leaf of
  `to_period`, rebuilt from the recomputed chain, must be included in the root
  (`NotIncluded`); every filter must decode. Returns the new head, `more`
  (`head_period > to_period`), `fresh` (the head within 10 periods of the
  clock) and the filters of the periods after `held`.
- `VerifiedResetFilters::hits(hashes)` returns the indexes that hit;
  `up_to_date()` is `fresh && !more`.
- `catch_up(held, now)`: `StartAtHead` with no head, `CheckContactsOnce` when
  the held period is more than 10 080 periods (7 days) behind, else
  `Filters { since: held }`.

## Invariants upheld

- No false negatives through the pipeline: every reset of a new period hits
  (proptest).
- Dropping, replacing or adding a filter, a forged `prev_chain`, or a leaf
  index of another leaf all end in `NotIncluded`.
- No rollback check against other roots: a cached batch's root may be older
  than one the client saw, and every witnessed root is the one log.

## Failure modes

`ResetFilterError::{Filter, Malformed, BadRootSignature, WitnessQuorum,
Rollback, Gap, ForkedChain, NotIncluded, BadArgument}` with frozen codes. No
panic on any input.

## What this module does NOT do

- It cannot prove a filter complete: `is_reset` is the operator's flag beside
  the identity leaf, not in its bytes. An omission is the same for every
  client and visible to a monitor holding the flags.
- It cannot force the server to serve new periods; staleness is reported
  through `fresh`.

## References

ADR-0078 section 7. Tests: `the_leaf_is_pinned_and_differs_from_the_other_kinds`,
`a_fresh_client_starts_at_the_head_and_a_held_one_catches_up`,
`the_witness_quorum_is_required_when_pinned`, `every_failure_is_refused`,
`staleness_and_catch_up`, `decode_refuses_malformed_shapes`,
`every_new_reset_is_a_hit`, `decode_and_verify_are_total`. Fuzz:
`reset_filter_open`.
