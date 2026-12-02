// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! What the answerer of a history request serves ([ADR-0101] section 9).
//!
//! After a key reset the person's new device asks for the history of a
//! conversation ([`crate::history_request`]). A conversation is a lineage of
//! segments (one MLS group per segment: the root, then one successor per key
//! reset or re-founding). After two resets the earlier history lives in more
//! than one earlier segment, and each of them may hold rows. Until 2026-11-29
//! each client served exactly one earlier segment and the three disagreed on
//! which (iOS and Android the newest earlier one, web the oldest), so a second
//! reset brought back nothing when the newest earlier segment was empty.
//!
//! This module is the one rule, written once and consumed over both FFI
//! surfaces:
//!
//! - [`history_answer_segments`]: every earlier segment of the lineage the
//!   requester's account was in and this device holds, newest first. Empty
//!   means: do not answer.
//! - [`history_page_rows`]: from the rows of those segments, the page below
//!   the request's `before_message_id`, newest first, at most
//!   [`HISTORY_PAGE_SIZE`], returned oldest first.
//! - [`history_row_author`]: the author key a served row carries. A row the
//!   requester wrote under a key its resets retired is attributed to the
//!   requester's current key, so the requester draws it as its own.
//!
//! ## Why one `before` cursor is enough across segments
//!
//! A Delivery Service message id is one `AUTO_INCREMENT` counter over the
//! whole `ds_group_messages` table (`services/ds/migrations/0001_init.sql`),
//! not a per-journal sequence: ids of different segments never collide and
//! a later message always has a larger id. So merging the rows of every
//! served segment and paging them by id below `before` crosses segment
//! boundaries with no segment field in the request, and "newest segment
//! first, newest messages first" is the id order. The requester's next
//! `before` stays the oldest id it filed. If the Delivery Service ever stops
//! numbering journals from one counter, the request needs a segment field
//! and this module a per-segment cursor.
//!
//! ## Re-sends across segments
//!
//! A message this account sent into an old one-to-one after the other
//! person's reset was sent again into the successor with a re-send marker
//! naming the original's id (ADR-0073 R.7 case 1). Serving both segments
//! would hand the requester the original and its copy. A row whose re-send
//! origin is itself among the candidates is left out, so the original is
//! served once, at its own position.
//!
//! ## Authors of returned rows
//!
//! The answerer stores each row under the key it attributed the row to at
//! receipt. A row the requester wrote before its resets therefore carries a
//! key the requester no longer holds, and after more than one reset the
//! requester may not know that key at all: a reset runs on a device without
//! keys, which learns only the immediately previous key from the directory.
//! The answerer does know the whole chain, since it accepted every one of
//! the requester's resets. So the answerer writes the requester's current
//! key in place of any retired one, and the requester matches its own rows
//! on the key it holds now. This gives the answerer no new power: the author
//! key of a returned row is already its free choice, and the page is
//! accepted only from a signer the requester trusts for it (the own account,
//! an owner or admin, the other person of a one-to-one).
//!
//! [ADR-0101]: ../../../docs/adr/0101-reaching-a-reset-account.md

use std::collections::HashSet;

/// Rows per history page (chosen, not measured). The clients used 200
/// before the rule moved here.
pub const HISTORY_PAGE_SIZE: u32 = 200;

/// The length of a group id.
pub const HISTORY_GROUP_ID_LEN: usize = 32;

/// One segment of a conversation's lineage, as the answering device sees it.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct HistorySegment {
    /// The segment's MLS group id.
    pub group_id: [u8; HISTORY_GROUP_ID_LEN],
    /// This device holds the segment's group (and so its message log).
    pub held: bool,
    /// The requester's account was in the segment's roster: one of the keys
    /// its accepted reset retired is a person key of that roster.
    pub requester_was_member: bool,
}

/// The earlier segments to serve, newest first.
///
/// `lineage` is the conversation's segments oldest first (the root, then the
/// successors), as every client's lineage register orders them. The earlier
/// segments are those before `request_group_id` in it; when the request's
/// group is not in the lineage, every segment but that group. Of those, a
/// segment is served when it is held and the requester was in it. A group id
/// listed twice is served once. An empty result means the device does not
/// answer.
#[must_use]
pub fn history_answer_segments(
    lineage: &[HistorySegment],
    request_group_id: &[u8; HISTORY_GROUP_ID_LEN],
) -> Vec<[u8; HISTORY_GROUP_ID_LEN]> {
    let earlier = lineage
        .iter()
        .position(|s| &s.group_id == request_group_id)
        .map_or(lineage, |at| &lineage[..at]);
    let mut seen = HashSet::new();
    let mut out: Vec<[u8; HISTORY_GROUP_ID_LEN]> = earlier
        .iter()
        .filter(|s| &s.group_id != request_group_id)
        .filter(|s| seen.insert(s.group_id))
        .filter(|s| s.held && s.requester_was_member)
        .map(|s| s.group_id)
        .collect();
    out.reverse();
    out
}

/// One row a served segment holds, after the caller's own filters (a
/// bookkeeping row and, in a one-to-one, a row the successor receives as a
/// re-send are already left out).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct HistoryCandidate {
    /// The row's Delivery Service id. Not above 0 = not served.
    pub message_id: i64,
    /// The DS id of the original this row re-sends (ADR-0073 R.7), if any.
    pub resend_origin_message_id: Option<i64>,
}

/// The page to serve: the indices into `candidates` of the rows with an id
/// below `before_message_id` (0: no bound), the newest `page_size` of them,
/// in ascending id order.
///
/// Left out: an id not above 0; a second row with an id already taken; a
/// re-send whose origin id is the id of another candidate. A negative
/// `before_message_id` or a `page_size` of 0 serves nothing.
#[must_use]
pub fn history_page_rows(
    candidates: &[HistoryCandidate],
    before_message_id: i64,
    page_size: u32,
) -> Vec<usize> {
    if page_size == 0 || before_message_id < 0 {
        return Vec::new();
    }
    let ids: HashSet<i64> = candidates
        .iter()
        .map(|c| c.message_id)
        .filter(|&id| id > 0)
        .collect();
    let mut taken = HashSet::new();
    let mut picked: Vec<(i64, usize)> = candidates
        .iter()
        .enumerate()
        .filter(|(_, c)| c.message_id > 0)
        .filter(|(_, c)| before_message_id == 0 || c.message_id < before_message_id)
        .filter(|(_, c)| {
            c.resend_origin_message_id.map_or(true, |origin| {
                origin == c.message_id || !ids.contains(&origin)
            })
        })
        .filter(|(_, c)| taken.insert(c.message_id))
        .map(|(i, c)| (c.message_id, i))
        .collect();
    picked.sort_unstable();
    let keep = usize::try_from(page_size).unwrap_or(usize::MAX);
    let skip = picked.len().saturating_sub(keep);
    picked.into_iter().skip(skip).map(|(_, i)| i).collect()
}

/// The author key a served history row carries.
///
/// `stored_author` is the key the answering device attributed the row to at
/// receipt. When it is one of `requester_retired` (the keys the requester's
/// accepted resets retired, in any order), the row is returned under
/// `requester_current`, the key the request's sender resolves to. Any other
/// author, the answerer's own key included, is returned unchanged. For the
/// rows of a history page only; the ADR-0091 re-entry bundle serves a device
/// whose identity did not change.
#[must_use]
pub fn history_row_author(
    stored_author: &[u8; 32],
    requester_retired: &[[u8; 32]],
    requester_current: &[u8; 32],
) -> [u8; 32] {
    if requester_retired.contains(stored_author) {
        *requester_current
    } else {
        *stored_author
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use proptest::prelude::*;

    fn seg(id: u8, held: bool, member: bool) -> HistorySegment {
        HistorySegment {
            group_id: [id; 32],
            held,
            requester_was_member: member,
        }
    }

    fn row(id: i64) -> HistoryCandidate {
        HistoryCandidate {
            message_id: id,
            resend_origin_message_id: None,
        }
    }

    #[test]
    fn a_second_reset_serves_both_earlier_segments_newest_first() {
        // G0 (key0), G1 (key1), G2 the request's group.
        let lineage = [seg(0, true, true), seg(1, true, true), seg(2, true, false)];
        assert_eq!(
            history_answer_segments(&lineage, &[2; 32]),
            vec![[1; 32], [0; 32]]
        );
    }

    #[test]
    fn only_earlier_held_segments_the_requester_was_in_are_served() {
        let lineage = [
            seg(0, false, true),
            seg(1, true, false),
            seg(2, true, true),
            seg(3, true, true),
            seg(4, true, true),
        ];
        assert_eq!(history_answer_segments(&lineage, &[3; 32]), vec![[2; 32]]);
        assert!(history_answer_segments(&lineage, &[2; 32]).is_empty());
        assert!(history_answer_segments(&[], &[2; 32]).is_empty());
    }

    #[test]
    fn a_request_group_outside_the_lineage_sees_every_segment() {
        let lineage = [seg(0, true, true), seg(1, true, true), seg(0, true, true)];
        assert_eq!(
            history_answer_segments(&lineage, &[9; 32]),
            vec![[1; 32], [0; 32]]
        );
    }

    #[test]
    fn rows_of_two_segments_page_across_the_boundary() {
        // G0 rows 10, 11; G1 rows 20, 21 (one counter for every journal).
        let rows = [row(20), row(10), row(21), row(11)];
        assert_eq!(history_page_rows(&rows, 0, 3), vec![3, 0, 2]);
        assert_eq!(history_page_rows(&rows, 20, 3), vec![1, 3]);
        assert!(history_page_rows(&rows, 10, 3).is_empty());
    }

    #[test]
    fn an_empty_newer_segment_does_not_hide_an_older_one() {
        // The walk of 2026-11-29: G1 holds nothing, G0 two rows.
        let rows = [row(10), row(11)];
        assert_eq!(history_page_rows(&rows, 0, 200), vec![0, 1]);
    }

    #[test]
    fn a_resend_whose_original_is_served_is_left_out() {
        let rows = [
            row(10),
            HistoryCandidate {
                message_id: 20,
                resend_origin_message_id: Some(10),
            },
            HistoryCandidate {
                message_id: 21,
                resend_origin_message_id: Some(5),
            },
        ];
        assert_eq!(history_page_rows(&rows, 0, 10), vec![0, 2]);
        // Still left out on a page that no longer reaches the original.
        assert_eq!(history_page_rows(&rows, 21, 1), vec![0]);
    }

    #[test]
    fn bad_bounds_and_ids_serve_nothing() {
        let rows = [row(0), row(-3), row(7), row(7)];
        assert_eq!(history_page_rows(&rows, 0, 5), vec![2]);
        assert!(history_page_rows(&rows, -1, 5).is_empty());
        assert!(history_page_rows(&rows, 0, 0).is_empty());
    }

    #[test]
    fn a_row_written_before_three_resets_returns_under_the_current_key() {
        // Eve: key0 -> key1 -> key2 -> key3; Boris stored "Hi" under key0.
        let retired = [[0u8; 32], [1; 32], [2; 32]];
        let current = [3u8; 32];
        for k in &retired {
            assert_eq!(history_row_author(k, &retired, &current), current);
        }
        // Boris's own row and a third member's row keep their author.
        assert_eq!(history_row_author(&[9; 32], &retired, &current), [9; 32]);
        assert_eq!(history_row_author(&current, &retired, &current), current);
        // Nothing retired: nothing changes.
        assert_eq!(history_row_author(&[0; 32], &[], &current), [0; 32]);
    }

    fn candidates() -> impl Strategy<Value = Vec<HistoryCandidate>> {
        proptest::collection::vec(
            (-3i64..200, proptest::option::of(-3i64..200)).prop_map(|(id, origin)| {
                HistoryCandidate {
                    message_id: id,
                    resend_origin_message_id: origin,
                }
            }),
            0..80,
        )
    }

    proptest! {
        #[test]
        fn a_page_is_the_newest_rows_below_before_in_order(
            rows in candidates(), before in 0i64..220, size in 0u32..40,
        ) {
            let page = history_page_rows(&rows, before, size);
            prop_assert!(page.len() <= size as usize);
            let ids: Vec<i64> = page.iter().map(|&i| rows[i].message_id).collect();
            prop_assert!(ids.windows(2).all(|w| w[0] < w[1]));
            prop_assert!(ids.iter().all(|&id| id > 0 && (before == 0 || id < before)));
            // Nothing newer than the page's oldest row was skipped.
            let all = history_page_rows(&rows, before, u32::MAX);
            let all_ids: Vec<i64> = all.iter().map(|&i| rows[i].message_id).collect();
            prop_assert_eq!(&all_ids[all_ids.len() - ids.len()..], ids.as_slice());
        }

        #[test]
        fn paging_by_the_oldest_id_serves_every_row_once(
            rows in candidates(), size in 1u32..15,
        ) {
            let everything = history_page_rows(&rows, 0, u32::MAX);
            let mut served = Vec::new();
            let mut before = 0i64;
            for _ in 0..1000 {
                let page = history_page_rows(&rows, before, size);
                let Some(&oldest) = page.first() else { break };
                served.extend(page.iter().map(|&i| rows[i].message_id));
                before = rows[oldest].message_id;
            }
            served.sort_unstable();
            let mut expected: Vec<i64> = everything.iter().map(|&i| rows[i].message_id).collect();
            expected.sort_unstable();
            prop_assert_eq!(served, expected);
        }

        #[test]
        fn no_served_row_resends_another_served_row(rows in candidates()) {
            let page = history_page_rows(&rows, 0, u32::MAX);
            let ids: HashSet<i64> = rows.iter().map(|c| c.message_id).filter(|&id| id > 0).collect();
            for i in page {
                if let Some(origin) = rows[i].resend_origin_message_id {
                    prop_assert!(origin == rows[i].message_id || !ids.contains(&origin));
                }
            }
        }

        #[test]
        fn a_row_author_moves_only_from_a_retired_key_to_the_current_one(
            stored in any::<[u8; 32]>(),
            retired in proptest::collection::vec(any::<[u8; 32]>(), 0..8),
            current in any::<[u8; 32]>(),
            include in any::<bool>(),
        ) {
            let mut retired = retired;
            if include {
                retired.push(stored);
            }
            let out = history_row_author(&stored, &retired, &current);
            if retired.contains(&stored) {
                prop_assert_eq!(out, current);
            } else {
                prop_assert_eq!(out, stored);
            }
            // The order of the retired keys never matters.
            let mut reversed = retired.clone();
            reversed.reverse();
            prop_assert_eq!(history_row_author(&stored, &reversed, &current), out);
        }

        #[test]
        fn segments_are_earlier_eligible_and_newest_first(
            flags in proptest::collection::vec((any::<bool>(), any::<bool>()), 0..12),
            at in 0usize..14,
        ) {
            let lineage: Vec<HistorySegment> = flags
                .iter()
                .enumerate()
                .map(|(i, &(held, member))| seg(u8::try_from(i).unwrap_or(0), held, member))
                .collect();
            let request = [u8::try_from(at).unwrap_or(0); 32];
            let out = history_answer_segments(&lineage, &request);
            let bound = lineage.iter().position(|s| s.group_id == request).unwrap_or(lineage.len());
            let expected: Vec<[u8; 32]> = lineage[..bound]
                .iter()
                .rev()
                .filter(|s| s.held && s.requester_was_member)
                .map(|s| s.group_id)
                .collect();
            prop_assert_eq!(out, expected);
        }
    }
}
