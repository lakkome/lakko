// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! Which part of a conversation's saved history to read next ([ADR-0064]
//! amendment of 2026-12-03, UX `docs/ux/storage.md` sections 3.2 and 3.3).
//!
//! A conversation's saved history is a head (with a tail of its newest
//! messages) and a table of chunks, each covering the id range
//! `first_id..=last_id`. A device reads one step at a time: the tail or one
//! chunk. Two questions, one answer shape ([`HistoryStep`]):
//!
//! - **Scrolling up** ([`next_older_step`]): the device holds messages down
//!   to some id; which step holds the next earlier messages?
//! - **Jumping** ([`step_holding`]): which step holds a given message?
//!
//! Neither function assumes the table is sorted or that ranges never
//! overlap: a table is whatever devices wrote. A chunk's number is its index
//! in the table (the storage route `chunk/{n}`).
//!
//! [ADR-0064]: ../../../docs/adr/0064-conversation-backup-and-device-re-entry.md

use crate::record::ChunkEntry;

/// One step of saved history to read.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum HistoryStep {
    /// The head's tail (read the head again).
    Tail,
    /// One chunk.
    Chunk {
        /// Its number: its index in the head's chunk table.
        number: u32,
        /// Its version on the storage service, from the chunk table.
        version: u64,
    },
    /// Nothing: no older step (scrolling), or the message is not in the
    /// saved history (jumping).
    Nothing,
}

/// The step holding the messages just older than `before_id`, the oldest
/// message this device holds (or `u64::MAX` when it holds none).
///
/// `tail_first_id` is the lowest message id in the head's tail, `None` when
/// the tail is empty. The tail is newer than every chunk, so when it holds
/// an id below `before_id` it is the next step. Otherwise the next step is
/// the chunk, among those with `first_id < before_id`, with the highest
/// `last_id` (on a tie, the higher number).
#[must_use]
pub fn next_older_step(
    chunks: &[ChunkEntry],
    tail_first_id: Option<u64>,
    before_id: u64,
) -> HistoryStep {
    if tail_first_id.is_some_and(|t| t < before_id) {
        return HistoryStep::Tail;
    }
    best_chunk(chunks, |c| c.first_id < before_id)
}

/// The step holding `message_id`. A chunk whose range covers it (the highest
/// such `last_id`, then the higher number); else the tail, when its lowest id
/// is at or below `message_id`; else [`HistoryStep::Nothing`].
///
/// A range covering the id does not prove the message is in it: a chunk
/// holds the messages of its range, and a non-message journal row has no
/// saved row. The caller reads the step and looks.
#[must_use]
pub fn step_holding(
    chunks: &[ChunkEntry],
    tail_first_id: Option<u64>,
    message_id: u64,
) -> HistoryStep {
    let chunk = best_chunk(chunks, |c| {
        c.first_id <= message_id && message_id <= c.last_id
    });
    if chunk != HistoryStep::Nothing {
        return chunk;
    }
    if tail_first_id.is_some_and(|t| t <= message_id) {
        return HistoryStep::Tail;
    }
    HistoryStep::Nothing
}

fn best_chunk(chunks: &[ChunkEntry], keep: impl Fn(&ChunkEntry) -> bool) -> HistoryStep {
    let mut best: Option<(usize, &ChunkEntry)> = None;
    for (i, chunk) in chunks.iter().enumerate() {
        if !keep(chunk) {
            continue;
        }
        // `>=` so a later entry wins a tie on `last_id`.
        if best.map_or(true, |(_, b)| chunk.last_id >= b.last_id) {
            best = Some((i, chunk));
        }
    }
    match best {
        Some((i, chunk)) => match u32::try_from(i) {
            Ok(number) => HistoryStep::Chunk {
                number,
                version: chunk.version,
            },
            // More than u32::MAX entries cannot be decoded; unreachable for
            // a table the codec accepted.
            Err(_) => HistoryStep::Nothing,
        },
        None => HistoryStep::Nothing,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use proptest::prelude::*;

    fn chunk(first_id: u64, last_id: u64, version: u64) -> ChunkEntry {
        ChunkEntry {
            count: 1,
            first_id,
            last_id,
            version,
        }
    }

    fn table() -> Vec<ChunkEntry> {
        vec![chunk(1, 100, 5), chunk(101, 200, 6), chunk(201, 300, 7)]
    }

    #[test]
    fn scrolling_up_walks_the_tail_then_the_chunks_newest_first() {
        let t = table();
        assert_eq!(next_older_step(&t, Some(301), u64::MAX), HistoryStep::Tail);
        assert_eq!(
            next_older_step(&t, Some(301), 301),
            HistoryStep::Chunk {
                number: 2,
                version: 7
            }
        );
        assert_eq!(
            next_older_step(&t, Some(301), 201),
            HistoryStep::Chunk {
                number: 1,
                version: 6
            }
        );
        assert_eq!(
            next_older_step(&t, Some(301), 150),
            HistoryStep::Chunk {
                number: 1,
                version: 6
            }
        );
        assert_eq!(next_older_step(&t, Some(301), 1), HistoryStep::Nothing);
        assert_eq!(next_older_step(&[], None, u64::MAX), HistoryStep::Nothing);
    }

    #[test]
    fn a_jump_finds_the_chunk_or_the_tail() {
        let t = table();
        assert_eq!(
            step_holding(&t, Some(305), 150),
            HistoryStep::Chunk {
                number: 1,
                version: 6
            }
        );
        assert_eq!(step_holding(&t, Some(305), 400), HistoryStep::Tail);
        assert_eq!(step_holding(&t, Some(305), 302), HistoryStep::Nothing);
        assert_eq!(step_holding(&t, None, 400), HistoryStep::Nothing);
        assert_eq!(step_holding(&t, None, 0), HistoryStep::Nothing);
    }

    #[test]
    fn order_of_the_table_does_not_change_the_chunk_picked() {
        let mut t = table();
        t.reverse();
        assert_eq!(
            next_older_step(&t, None, 250),
            HistoryStep::Chunk {
                number: 0,
                version: 7
            }
        );
    }

    proptest! {
        #[test]
        fn a_step_found_matches_its_question(
            ranges in proptest::collection::vec((0u64..1_000, 0u64..200, 0u64..10), 0..40),
            tail in proptest::option::of(0u64..1_500),
            probe in 0u64..1_500,
        ) {
            let chunks: Vec<ChunkEntry> = ranges
                .iter()
                .map(|&(first, span, v)| chunk(first, first + span, v))
                .collect();
            match next_older_step(&chunks, tail, probe) {
                HistoryStep::Tail => prop_assert!(tail.is_some_and(|t| t < probe)),
                HistoryStep::Chunk { number, version } => {
                    let c = chunks[number as usize];
                    prop_assert!(c.first_id < probe);
                    prop_assert_eq!(c.version, version);
                    prop_assert!(chunks.iter().filter(|o| o.first_id < probe).all(|o| o.last_id <= c.last_id));
                }
                HistoryStep::Nothing => {
                    prop_assert!(!tail.is_some_and(|t| t < probe));
                    prop_assert!(chunks.iter().all(|c| c.first_id >= probe));
                }
            }
            match step_holding(&chunks, tail, probe) {
                HistoryStep::Chunk { number, .. } => {
                    let c = chunks[number as usize];
                    prop_assert!(c.first_id <= probe && probe <= c.last_id);
                }
                HistoryStep::Tail => {
                    prop_assert!(tail.is_some_and(|t| t <= probe));
                    prop_assert!(chunks.iter().all(|c| !(c.first_id <= probe && probe <= c.last_id)));
                }
                HistoryStep::Nothing => {
                    prop_assert!(chunks.iter().all(|c| !(c.first_id <= probe && probe <= c.last_id)));
                }
            }
        }
    }
}
