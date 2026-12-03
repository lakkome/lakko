// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! How a conversation's messages are laid out for writing ([ADR-0064]
//! amendment of 2026-12-03, UX `docs/ux/storage.md` section 8, "Saving").
//!
//! A conversation's saved history is a head with a tail of the newest
//! messages and a table of chunks of older ones. Every batch rewrites the
//! head; a chunk, once written, keeps its id range for good. New messages
//! join the tail, and when the tail grows too large its oldest messages roll
//! into a new chunk. So an ordinary save writes the head and, now and then,
//! one new chunk; it never rewrites an older chunk. (An edit, deletion or
//! reaction to a message already in a chunk rewrites that chunk, found with
//! [`crate::history_step::step_holding`]; that is not this module.)
//!
//! ## The rule
//!
//! Input: the head's current chunk table, the encoded length of the head
//! with an empty tail, and the rows to save above the last chunk: every
//! message this device would have in the tail, merged with the vault's tail
//! ([`crate::merge::merge_messages`]), strictly ascending by id, each above
//! every chunk's `last_id`, with its [`encoded_message_len`].
//!
//! The tail is too large while it holds more than [`MAX_TAIL_MESSAGES`]
//! rows or more bytes than its budget: [`TAIL_TARGET_BYTES`], or less when
//! the rest of the head leaves less room in one record. While it is too
//! large, its oldest rows become a new chunk: rows are taken oldest first
//! while the chunk holds fewer than [`MAX_CHUNK_MESSAGES`] and its encoding
//! stays within [`CHUNK_TARGET_BYTES`]; a chunk always takes at least one
//! row, and a single row larger than the target still fits one record.
//!
//! Output: the new chunks (index ranges into the rows, with their numbers),
//! where the tail starts, and the watermark a successful write establishes:
//! the highest id written, or the newest chunk's `last_id` when there are no
//! rows.
//!
//! [ADR-0064]: ../../../docs/adr/0064-conversation-backup-and-device-re-entry.md
//! [`encoded_message_len`]: crate::record::encoded_message_len

use crate::record::{
    ChunkEntry, CHUNK_FRAME_BYTES, MAX_CHUNKS, MAX_CHUNK_MESSAGES, MAX_RECORD_BYTES,
    MAX_TAIL_MESSAGES,
};

/// A tail larger than this rolls into a chunk, so a head rewritten every
/// batch stays small. Chosen, not measured.
pub const TAIL_TARGET_BYTES: usize = 256 * 1024;

/// A new chunk stops growing at this encoded size (a single larger message
/// still makes a chunk of its own). Chosen, not measured.
pub const CHUNK_TARGET_BYTES: usize = 1024 * 1024;

/// One message to save, as the layout sees it.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct LayoutRow {
    /// The message's journal id.
    pub message_id: u64,
    /// Its [`crate::record::encoded_message_len`].
    pub encoded_len: usize,
}

/// A chunk to write.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct NewChunk {
    /// Its number: its index in the new chunk table.
    pub number: u32,
    /// The first row it holds (index into the rows passed).
    pub start: usize,
    /// One past the last row it holds.
    pub end: usize,
    /// Its lowest message id.
    pub first_id: u64,
    /// Its highest message id.
    pub last_id: u64,
}

/// What to write.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HistoryLayout {
    /// New chunks, oldest first, numbered after the existing table.
    pub new_chunks: Vec<NewChunk>,
    /// The tail is `rows[tail_start..]`.
    pub tail_start: usize,
    /// The watermark once the head (and the new chunks) are written: the
    /// highest id saved; `None` when nothing is saved at all.
    pub watermark: Option<u64>,
}

/// Why a layout cannot be made.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum LayoutError {
    /// The rows are not strictly ascending by id.
    #[error("rows are not strictly ascending by message id")]
    RowsNotAscending,
    /// A row is at or below an existing chunk's `last_id`.
    #[error("a row is at or below an existing chunk")]
    RowInsideChunks,
    /// One row alone does not fit a record.
    #[error("a message does not fit one record")]
    RowTooLarge,
    /// The head without a tail does not fit a record.
    #[error("the head does not fit one record")]
    HeadTooLarge,
    /// The chunk table would pass its bound.
    #[error("the chunk table would pass its bound")]
    TooManyChunks,
}

impl LayoutError {
    /// A stable kebab-case code for the FFI.
    #[must_use]
    pub const fn code(self) -> &'static str {
        match self {
            Self::RowsNotAscending => "rows-not-ascending",
            Self::RowInsideChunks => "row-inside-chunks",
            Self::RowTooLarge => "row-too-large",
            Self::HeadTooLarge => "head-too-large",
            Self::TooManyChunks => "too-many-chunks",
        }
    }
}

/// Lay out `rows` for writing. See the module documentation.
///
/// `head_fixed_bytes` is the encoded length of the head with an empty tail
/// (which already counts the tail's two-byte count).
///
/// # Errors
///
/// [`LayoutError`] when the input breaks the contract above, a single row
/// cannot fit a record, the head without a tail does not fit, or the chunk
/// table would pass [`MAX_CHUNKS`].
pub fn plan_history_layout(
    chunks: &[ChunkEntry],
    head_fixed_bytes: usize,
    rows: &[LayoutRow],
) -> Result<HistoryLayout, LayoutError> {
    if head_fixed_bytes > MAX_RECORD_BYTES {
        return Err(LayoutError::HeadTooLarge);
    }
    if rows.windows(2).any(|w| w[0].message_id >= w[1].message_id) {
        return Err(LayoutError::RowsNotAscending);
    }
    let chunks_last = chunks.iter().map(|c| c.last_id).max();
    if let (Some(last), Some(first)) = (chunks_last, rows.first()) {
        if first.message_id <= last {
            return Err(LayoutError::RowInsideChunks);
        }
    }
    let chunk_hard = MAX_RECORD_BYTES - CHUNK_FRAME_BYTES;
    if rows.iter().any(|r| r.encoded_len > chunk_hard) {
        return Err(LayoutError::RowTooLarge);
    }
    let tail_budget = TAIL_TARGET_BYTES.min(MAX_RECORD_BYTES - head_fixed_bytes);
    let chunk_budget = CHUNK_TARGET_BYTES - CHUNK_FRAME_BYTES;

    let mut new_chunks = Vec::new();
    let mut start = 0usize;
    let mut tail_bytes: usize = rows.iter().map(|r| r.encoded_len).sum();
    while rows.len() - start > MAX_TAIL_MESSAGES || tail_bytes > tail_budget {
        let mut end = start;
        let mut bytes = 0usize;
        while end < rows.len() && end - start < MAX_CHUNK_MESSAGES {
            let len = rows[end].encoded_len;
            if end > start && bytes + len > chunk_budget {
                break;
            }
            bytes += len;
            end += 1;
        }
        let number = chunks.len() + new_chunks.len();
        if number >= MAX_CHUNKS {
            return Err(LayoutError::TooManyChunks);
        }
        new_chunks.push(NewChunk {
            number: u32::try_from(number).map_err(|_| LayoutError::TooManyChunks)?,
            start,
            end,
            first_id: rows[start].message_id,
            last_id: rows[end - 1].message_id,
        });
        tail_bytes -= bytes;
        start = end;
    }
    let watermark = rows.last().map(|r| r.message_id).or(chunks_last);
    Ok(HistoryLayout {
        new_chunks,
        tail_start: start,
        watermark,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use proptest::prelude::*;

    fn rows(n: u64, len: usize) -> Vec<LayoutRow> {
        (1..=n)
            .map(|message_id| LayoutRow {
                message_id,
                encoded_len: len,
            })
            .collect()
    }

    #[test]
    fn a_small_conversation_is_all_tail() {
        let plan = plan_history_layout(&[], 100, &rows(10, 50)).unwrap();
        assert!(plan.new_chunks.is_empty());
        assert_eq!(plan.tail_start, 0);
        assert_eq!(plan.watermark, Some(10));
    }

    #[test]
    fn a_long_tail_rolls_its_oldest_into_full_chunks() {
        let plan = plan_history_layout(&[], 100, &rows(1_000, 100)).unwrap();
        assert_eq!(plan.new_chunks.len(), 1);
        let c = plan.new_chunks[0];
        assert_eq!((c.number, c.start, c.end), (0, 0, MAX_CHUNK_MESSAGES));
        assert_eq!((c.first_id, c.last_id), (1, 512));
        assert_eq!(plan.tail_start, 512);
        assert_eq!(plan.watermark, Some(1_000));
    }

    #[test]
    fn new_chunks_are_numbered_after_the_table_and_old_chunks_are_never_touched() {
        let table = vec![ChunkEntry {
            count: 512,
            first_id: 1,
            last_id: 600,
            version: 3,
        }];
        let new_rows: Vec<LayoutRow> = (601..=1_200)
            .map(|message_id| LayoutRow {
                message_id,
                encoded_len: 10,
            })
            .collect();
        let plan = plan_history_layout(&table, 100, &new_rows).unwrap();
        assert_eq!(plan.new_chunks[0].number, 1);
        assert_eq!(plan.new_chunks[0].first_id, 601);
        assert_eq!(
            plan_history_layout(&table, 100, &rows(10, 10)),
            Err(LayoutError::RowInsideChunks)
        );
        // No rows: the watermark is the table's.
        assert_eq!(
            plan_history_layout(&table, 100, &[]).unwrap().watermark,
            Some(600)
        );
        assert_eq!(plan_history_layout(&[], 100, &[]).unwrap().watermark, None);
    }

    #[test]
    fn large_rows_roll_by_bytes() {
        // 40 rows of 10 KiB: 400 KiB > 256 KiB tail target.
        let plan = plan_history_layout(&[], 100, &rows(40, 10 * 1024)).unwrap();
        let tail: usize = 40 - plan.tail_start;
        assert!(tail * 10 * 1024 <= TAIL_TARGET_BYTES);
        assert!(!plan.new_chunks.is_empty());
    }

    #[test]
    fn a_big_head_leaves_less_room_for_the_tail() {
        let head = MAX_RECORD_BYTES - 1_000;
        let plan = plan_history_layout(&[], head, &rows(30, 100)).unwrap();
        assert!((30 - plan.tail_start) * 100 <= 1_000);
        assert_eq!(
            plan_history_layout(&[], MAX_RECORD_BYTES + 1, &[]),
            Err(LayoutError::HeadTooLarge)
        );
    }

    #[test]
    fn bad_input_is_refused() {
        let mut r = rows(3, 10);
        r.swap(0, 1);
        assert_eq!(
            plan_history_layout(&[], 0, &r),
            Err(LayoutError::RowsNotAscending)
        );
        let huge = [LayoutRow {
            message_id: 1,
            encoded_len: MAX_RECORD_BYTES,
        }];
        assert_eq!(
            plan_history_layout(&[], 0, &huge),
            Err(LayoutError::RowTooLarge)
        );
    }

    proptest! {
        #[test]
        fn every_layout_fits_its_records(
            lens in proptest::collection::vec(1usize..400_000, 0..1_500),
            head in 10usize..3_000_000,
            existing in 0usize..4,
        ) {
            let table: Vec<ChunkEntry> = (0..existing)
                .map(|i| ChunkEntry { count: 1, first_id: i as u64, last_id: i as u64, version: 0 })
                .collect();
            let base = existing as u64;
            let rows: Vec<LayoutRow> = lens
                .iter()
                .enumerate()
                .map(|(i, &encoded_len)| LayoutRow { message_id: base + i as u64, encoded_len })
                .collect();
            let plan = plan_history_layout(&table, head, &rows).unwrap();
            // The chunks and the tail partition the rows in order.
            let mut next = 0;
            for (k, c) in plan.new_chunks.iter().enumerate() {
                prop_assert_eq!(c.start, next);
                prop_assert!(c.end > c.start);
                prop_assert!(c.end - c.start <= MAX_CHUNK_MESSAGES);
                prop_assert_eq!(c.number as usize, existing + k);
                let bytes: usize = rows[c.start..c.end].iter().map(|r| r.encoded_len).sum();
                prop_assert!(CHUNK_FRAME_BYTES + bytes <= MAX_RECORD_BYTES);
                prop_assert!(c.end - c.start == 1 || bytes <= CHUNK_TARGET_BYTES - CHUNK_FRAME_BYTES);
                next = c.end;
            }
            prop_assert_eq!(plan.tail_start, next);
            let tail = &rows[plan.tail_start..];
            prop_assert!(tail.len() <= MAX_TAIL_MESSAGES);
            let tail_bytes: usize = tail.iter().map(|r| r.encoded_len).sum();
            prop_assert!(head + tail_bytes <= MAX_RECORD_BYTES);
            prop_assert!(tail_bytes <= TAIL_TARGET_BYTES);
            if let Some(last) = rows.last() {
                prop_assert_eq!(plan.watermark, Some(last.message_id));
            }
        }

        #[test]
        fn successive_batches_only_append_chunks(
            batches in proptest::collection::vec(
                proptest::collection::vec(1usize..20_000, 0..700), 1..6),
        ) {
            // Each batch saves its new rows with the previous tail; written
            // chunks join the table and are never part of a later layout.
            let mut table: Vec<ChunkEntry> = Vec::new();
            let mut tail: Vec<LayoutRow> = Vec::new();
            let mut next_id = 0u64;
            let mut all = 0usize;
            for batch in &batches {
                for &encoded_len in batch {
                    tail.push(LayoutRow { message_id: next_id, encoded_len });
                    next_id += 1;
                }
                all += batch.len();
                let plan = plan_history_layout(&table, 1_000, &tail).unwrap();
                for c in &plan.new_chunks {
                    prop_assert_eq!(c.number as usize, table.len());
                    table.push(ChunkEntry {
                        count: u16::try_from(c.end - c.start).unwrap(),
                        first_id: c.first_id,
                        last_id: c.last_id,
                        version: 1,
                    });
                }
                tail = tail[plan.tail_start..].to_vec();
            }
            // Every row is in exactly one chunk or the tail, in order.
            let counted: usize = table.iter().map(|c| usize::from(c.count)).sum::<usize>() + tail.len();
            prop_assert_eq!(counted, all);
            prop_assert!(table.windows(2).all(|w| w[0].last_id < w[1].first_id));
        }
    }
}
