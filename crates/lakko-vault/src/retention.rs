// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! Which message rows a device may let go ([ADR-0064] amendment of
//! 2026-12-03, UX `docs/ux/storage.md` section 3.1).
//!
//! A device keeps the newest messages of each conversation and lets an older
//! row go once the conversation's saved history holds it. One function, so
//! every client lets go of the same rows.
//!
//! ## The rule
//!
//! The rows are ranked by `message_id`, newest first (equal ids keep their
//! input order). The first `keep` rows are kept. Of the rest, a row is let go
//! only when all of these hold:
//!
//! - the saved-history watermark is known and the row's id is at or below
//!   it (the saved history holds it);
//! - it is not waiting to be sent, held or failed (`pending`);
//! - it is not pinned, for everyone or for this account (`pinned`);
//! - the conversation's saved history is not full (`history_full`): while it
//!   is, nothing is let go at all.
//!
//! A pending or pinned row still counts toward the `keep` newest: "the
//! newest 1,000 messages" is a count of messages, and the rows never let go
//! are kept on top of it.
//!
//! [ADR-0064]: ../../../docs/adr/0064-conversation-backup-and-device-re-entry.md

/// Messages a device keeps per conversation (UX `storage.md` 3.1). Chosen,
/// not measured.
pub const KEEP_NEWEST_MESSAGES: usize = 1_000;

/// One row this device holds, as the keep rule sees it.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct HeldRow {
    /// The Delivery Service journal id; for a message not sent yet, the
    /// order key the client sorts it by.
    pub message_id: u64,
    /// Waiting to be sent, held, or failed with Retry.
    pub pending: bool,
    /// Pinned in the conversation, for everyone or for this account.
    pub pinned: bool,
}

/// The indices of `rows` this device may let go, ascending. See the module
/// documentation for the rule.
///
/// `watermark` is the highest message id the saved history is confirmed to
/// hold together with every id below it (`None` when nothing is confirmed:
/// nothing is let go). `keep` is how many of the newest rows stay; clients
/// pass [`KEEP_NEWEST_MESSAGES`].
#[must_use]
pub fn rows_to_let_go(
    rows: &[HeldRow],
    watermark: Option<u64>,
    keep: usize,
    history_full: bool,
) -> Vec<usize> {
    let Some(watermark) = watermark else {
        return Vec::new();
    };
    if history_full || rows.len() <= keep {
        return Vec::new();
    }
    let mut order: Vec<usize> = (0..rows.len()).collect();
    // Newest first; equal ids keep their input order (a stable sort).
    order.sort_by(|&a, &b| rows[b].message_id.cmp(&rows[a].message_id));
    let mut out: Vec<usize> = order
        .into_iter()
        .skip(keep)
        .filter(|&i| {
            let row = rows[i];
            !row.pending && !row.pinned && row.message_id <= watermark
        })
        .collect();
    out.sort_unstable();
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use proptest::prelude::*;

    fn row(message_id: u64) -> HeldRow {
        HeldRow {
            message_id,
            pending: false,
            pinned: false,
        }
    }

    #[test]
    fn the_newest_are_kept_and_the_rest_under_the_watermark_go() {
        let rows: Vec<HeldRow> = (1..=10).map(row).collect();
        // Keep the newest 4 (7..=10); 1..=6 are saved up to 5.
        assert_eq!(
            rows_to_let_go(&rows, Some(5), 4, false),
            vec![0, 1, 2, 3, 4]
        );
    }

    #[test]
    fn nothing_goes_without_a_watermark_or_with_a_full_history() {
        let rows: Vec<HeldRow> = (1..=10).map(row).collect();
        assert!(rows_to_let_go(&rows, None, 2, false).is_empty());
        assert!(rows_to_let_go(&rows, Some(100), 2, true).is_empty());
    }

    #[test]
    fn pending_and_pinned_rows_stay_whatever_their_age() {
        let mut rows: Vec<HeldRow> = (1..=6).map(row).collect();
        rows[0].pinned = true;
        rows[1].pending = true;
        assert_eq!(rows_to_let_go(&rows, Some(6), 2, false), vec![2, 3]);
    }

    #[test]
    fn input_order_does_not_matter() {
        let rows = vec![row(3), row(9), row(1), row(7)];
        // Newest two (9, 7) stay; 3 and 1 go.
        assert_eq!(rows_to_let_go(&rows, Some(9), 2, false), vec![0, 2]);
    }

    #[test]
    fn a_row_above_the_watermark_is_kept() {
        let rows = vec![row(1), row(2), row(3), row(4)];
        assert_eq!(rows_to_let_go(&rows, Some(1), 1, false), vec![0]);
    }

    proptest! {
        #[test]
        fn never_lets_go_of_what_must_stay(
            raw in proptest::collection::vec((0u64..2_000, any::<bool>(), any::<bool>()), 0..300),
            watermark in proptest::option::of(0u64..2_000),
            keep in 0usize..100,
            full in any::<bool>(),
        ) {
            let rows: Vec<HeldRow> = raw
                .iter()
                .map(|&(message_id, pending, pinned)| HeldRow { message_id, pending, pinned })
                .collect();
            let out = rows_to_let_go(&rows, watermark, keep, full);
            // Ascending, unique, in range.
            prop_assert!(out.windows(2).all(|w| w[0] < w[1]));
            prop_assert!(out.iter().all(|&i| i < rows.len()));
            for &i in &out {
                let r = rows[i];
                prop_assert!(!r.pending && !r.pinned);
                prop_assert!(!full);
                prop_assert!(watermark.is_some_and(|w| r.message_id <= w));
            }
            // At least `keep` rows stay, and every kept-window row is newer
            // than or equal to every row let go.
            prop_assert!(rows.len() - out.len() >= keep.min(rows.len()));
            let gone: std::collections::BTreeSet<usize> = out.iter().copied().collect();
            let newest_gone = out.iter().map(|&i| rows[i].message_id).max();
            if let Some(newest_gone) = newest_gone {
                let newer_kept = (0..rows.len())
                    .filter(|i| !gone.contains(i) && rows[*i].message_id >= newest_gone)
                    .count();
                prop_assert!(newer_kept >= keep);
            }
        }

        #[test]
        fn the_same_rows_go_whatever_the_input_order(
            ids in proptest::collection::btree_set(0u64..5_000, 0..200),
            watermark in 0u64..5_000,
            keep in 0usize..50,
        ) {
            let forward: Vec<HeldRow> = ids.iter().copied().map(row).collect();
            let backward: Vec<HeldRow> = ids.iter().rev().copied().map(row).collect();
            let a: std::collections::BTreeSet<u64> = rows_to_let_go(&forward, Some(watermark), keep, false)
                .into_iter().map(|i| forward[i].message_id).collect();
            let b: std::collections::BTreeSet<u64> = rows_to_let_go(&backward, Some(watermark), keep, false)
                .into_iter().map(|i| backward[i].message_id).collect();
            prop_assert_eq!(a, b);
        }
    }
}
