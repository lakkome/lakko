<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- SPDX-FileCopyrightText: 2026 Lakko Contributors -->
<!-- GENERATED SPEC (codespeak) for crates/lakko-vault/src/history_layout.rs — behavioral contract, reviewer-facing. Keep in lock-step with the module; the spec-drift gate fails CI if history_layout.rs changes and this file does not. -->

# `history_layout` — laying a conversation out for writing (spec)

**Module:** `crates/lakko-vault/src/history_layout.rs`
**One line:** Split the messages above the last chunk into new chunks and the head's tail, within the record limits, and report the watermark the write establishes.

## Why this module exists

Every save batch rewrites a conversation's head; the head's tail must stay small and within one record, and chunks must keep their id ranges so an ordinary save never rewrites an older chunk (ADR-0064 amendment 2026-12-03, UX `docs/ux/storage.md` section 8 "Saving"). One rule so every device lays out the same way.

## Public contract

- `TAIL_TARGET_BYTES` = 256 KiB, `CHUNK_TARGET_BYTES` = 1 MiB (both chosen, not measured).
- `LayoutRow { message_id, encoded_len }`; `encoded_len` is `record::encoded_message_len` of the message.
- `plan_history_layout(chunks, head_fixed_bytes, rows) -> Result<HistoryLayout, LayoutError>`. `rows` are every message to save above the existing chunks (the device's rows merged with the vault's tail), strictly ascending; `head_fixed_bytes` is the head encoded with an empty tail.
- The tail is too large while it has more than `MAX_TAIL_MESSAGES` (512) rows or more bytes than `min(TAIL_TARGET_BYTES, MAX_RECORD_BYTES - head_fixed_bytes)`. While too large, its oldest rows become a new chunk: rows taken oldest first while the chunk has fewer than `MAX_CHUNK_MESSAGES` (512) and stays within `CHUNK_TARGET_BYTES` (frame included); at least one row each time.
- `HistoryLayout { new_chunks: Vec<NewChunk { number, start, end, first_id, last_id }>, tail_start, watermark }`. New chunks are numbered after the existing table, oldest first; the tail is `rows[tail_start..]`; `watermark` is the last row's id, or the highest existing `last_id` when there are no rows, or `None`.

## Invariants upheld

- The new chunks and the tail partition the rows, in order.
- Every new chunk fits one record (`CHUNK_FRAME_BYTES` + its rows <= `MAX_RECORD_BYTES`) and holds at most 512 messages; only a chunk of one row may exceed `CHUNK_TARGET_BYTES`.
- The tail holds at most 512 rows and, with the head, fits one record and `TAIL_TARGET_BYTES`.
- Existing chunks are never part of the output: successive batches only append chunks, and the table stays in ascending id order (proptest `successive_batches_only_append_chunks`).

## Failure modes

`LayoutError` with a stable `code()`: `rows-not-ascending`, `row-inside-chunks` (a row at or below an existing chunk's `last_id`), `row-too-large` (one row does not fit a chunk record), `head-too-large` (the head without a tail exceeds a record), `too-many-chunks` (would pass `MAX_CHUNKS`). No panic.

## What this module does NOT do

It does not encode, seal or send; it does not rewrite an older chunk for a late edit, deletion or reaction (the caller finds that chunk with `history_step::step_holding`). It does not enforce the storage service's per-vault limits (256 chunks, 64 MiB), which are lower than the codec's and are the server's to answer.

## Attacker exposure

None: the inputs are the device's own rows and its own vault's head.

## References

ADR-0064 amendment 2026-12-03; UX `docs/ux/storage.md` section 8 "Saving"; `record::encoded_message_len`, `CHUNK_FRAME_BYTES`. Tests: `history_layout::tests` incl. proptests `every_layout_fits_its_records`, `successive_batches_only_append_chunks`.
