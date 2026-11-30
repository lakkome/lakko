// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! The per-period reset filters ([ADR-0078] section 7, as built
//! 2026-11-30): closing periods into the log, and serving them.
//!
//! ## Closing
//!
//! A background task ([`spawn_closer`]) runs every
//! [`CLOSE_INTERVAL`] and closes every period that has ended on this
//! server's clock: for each one, under the log's lock, it appends one
//! [`ResetFilterLeaf`] and writes its `log_reset_filters` row. The first
//! period after the reset leaves appended since the previous filter leaf
//! carries their filter; a period with none (and every period of a
//! catch-up after a stop, but the first) is empty: a leaf with a count of 0
//! and no filter bytes. The first period this log ever closes is empty
//! (resets logged before the filters began are in no filter). Periods are
//! never skipped. At most [`MAX_CLOSE_PER_RUN`] periods are closed per run,
//! so a long catch-up releases the lock between runs.
//!
//! The consistency model is the store's: the leaf is appended in memory
//! first, then the row is written; a failed write leaves the process out of
//! step with the database until a restart (logged at `error`).
//!
//! ## Serving
//!
//! - `GET /transparency/reset-filters/latest`: the newest closed period
//!   alone, for a client holding no head.
//! - `GET /transparency/reset-filters/since/{period}`: from `period` (the
//!   one the client holds, served again so it can check its chain value)
//!   to the newest, at most [`RESET_FILTER_MAX_BATCH_PERIODS`] periods and
//!   [`RESET_FILTER_MAX_BATCH_FILTER_BYTES`] of filters.
//! - `GET /transparency/reset-filters/period/{period}`: one closed period's
//!   row.
//!
//! The first two answer `{batch_b64, from_period, to_period, head_period}`,
//! the batch proven in the root `GET /transparency/root` serves now, with
//! `Cache-Control: public, max-age=30` (every client asking the same
//! `since` gets the same answer, so a cache in front serves them); the
//! third, immutable once closed, with a year's `max-age`. No request names
//! an account.
//!
//! [ADR-0078]: ../../../docs/adr/0078-servers-cannot-link-accounts.md

use std::sync::Arc;
use std::time::Duration;

use lakko_transparency::{
    last_closed_period, BatchEntry, ResetFilter, ResetFilterBatch, ResetFilterLeaf,
    RESET_FILTER_MAX_BATCH_FILTER_BYTES, RESET_FILTER_MAX_BATCH_PERIODS,
};
use sqlx::MySqlPool;

use crate::store::{FilterHead, LogStore, StoreError};
use crate::witness_client::WitnessClient;

/// How often the closer looks for ended periods. **Chosen:** a period's
/// leaf is in the log within about this long after the period ends.
pub(crate) const CLOSE_INTERVAL: Duration = Duration::from_secs(5);

/// Most periods one run closes (a day). **Chosen.**
pub(crate) const MAX_CLOSE_PER_RUN: u64 = 1440;

/// Job name of the closer heartbeat (ADR-0096).
pub(crate) const JOB: &str = "reset_filter_close";

/// One `log_reset_filters` row without its filter bytes:
/// `(period, idx, reset_count, chain, filter_len)`.
type MetaRow = (u64, u64, u32, Vec<u8>, Option<u64>);

impl LogStore {
    /// Close every period that has ended at `now_unix_secs` and has no
    /// leaf yet, up to [`MAX_CLOSE_PER_RUN`]. Returns how many were closed.
    ///
    /// # Errors
    ///
    /// [`StoreError::Db`] on a query or insert failure,
    /// [`StoreError::Filter`] when a filter cannot be built (the period
    /// stays open and the next run tries again).
    pub(crate) async fn close_due_periods(
        &self,
        pool: &MySqlPool,
        now_unix_secs: u64,
    ) -> Result<u64, StoreError> {
        let Some(target) = last_closed_period(now_unix_secs) else {
            return Ok(0);
        };
        let mut log = self.inner.lock().await;
        let mut filters = self.filters.lock().await;
        let (first, mut prev_chain, after_idx) = match filters.head {
            Some(h) => (h.period.saturating_add(1), h.chain, Some(h.idx)),
            None => (target, [0u8; 32], None),
        };
        if first > target {
            return Ok(0);
        }
        let last = target.min(first.saturating_add(MAX_CLOSE_PER_RUN - 1));

        // Resets appended since the newest filter leaf. None at the first
        // period this log closes. No append can run while the log's lock is
        // held, so one query serves the whole run.
        let keys: Vec<[u8; 32]> = match after_idx {
            Some(after) => {
                let rows: Vec<Vec<u8>> = sqlx::query_scalar(
                    "SELECT DISTINCT username_hash FROM log_entries \
                     WHERE is_reset = TRUE AND idx > ?",
                )
                .bind(after)
                .fetch_all(pool)
                .await?;
                rows.iter()
                    .filter_map(|r| <[u8; 32]>::try_from(r.as_slice()).ok())
                    .collect()
            },
            None => Vec::new(),
        };
        let mut pending = if keys.is_empty() {
            None
        } else {
            Some(ResetFilter::build(&keys)?)
        };

        let mut closed = 0u64;
        for period in first..=last {
            let filter = pending.take();
            let leaf = ResetFilterLeaf::for_period(&prev_chain, period, filter.as_ref());
            let idx = log.append_reset_filter(&leaf);
            let bytes = filter.as_ref().map(ResetFilter::encode);
            let insert = sqlx::query(
                "INSERT INTO log_reset_filters \
                 (idx, period, reset_count, filter_hash, chain, filter) \
                 VALUES (?, ?, ?, ?, ?, ?)",
            )
            .bind(idx)
            .bind(period)
            .bind(leaf.count)
            .bind(&leaf.filter_hash[..])
            .bind(&leaf.chain[..])
            .bind(bytes.as_deref())
            .execute(pool)
            .await;
            if let Err(e) = insert {
                tracing::error!(
                    idx,
                    error = %e,
                    "FATAL: log_reset_filters INSERT failed after in-memory append — \
                     in-memory tree and DB are now out of sync; restart to re-sync"
                );
                return Err(StoreError::Db(e));
            }
            filters.first_period.get_or_insert(period);
            filters.head = Some(FilterHead {
                period,
                idx,
                chain: leaf.chain,
            });
            filters.pending_resets = 0;
            prev_chain = leaf.chain;
            closed += 1;
            crate::metrics::reset_filter_closed(leaf.count);
        }
        crate::metrics::log_size(log.size());
        crate::metrics::reset_filter_head(last);
        Ok(closed)
    }

    /// The newest filter leaf and the first period, if any period closed.
    pub(crate) async fn filter_head(&self) -> Option<(FilterHead, u64)> {
        let filters = self.filters.lock().await;
        filters.head.zip(filters.first_period)
    }

    /// An inclusion proof for `idx` in the tree of the first `size` leaves.
    ///
    /// # Errors
    ///
    /// [`StoreError::Log`] when out of range.
    pub(crate) async fn inclusion_at(
        &self,
        idx: u64,
        size: u64,
    ) -> Result<Vec<[u8; 32]>, StoreError> {
        let log = self.inner.lock().await;
        Ok(log.prove_inclusion_at(idx, size)?.audit_path)
    }
}

/// A served batch and its range.
#[derive(Debug)]
pub(crate) struct ServedBatch {
    /// The wire form.
    pub(crate) batch: Vec<u8>,
    /// First period.
    pub(crate) from_period: u64,
    /// Last period.
    pub(crate) to_period: u64,
    /// The newest closed period.
    pub(crate) head_period: u64,
}

/// Why no batch was served.
#[derive(Debug, thiserror::Error)]
pub(crate) enum ServeError {
    /// No period has closed yet.
    #[error("no period closed yet")]
    NotYet,
    /// A store or database failure.
    #[error(transparent)]
    Store(#[from] StoreError),
    /// A database failure.
    #[error(transparent)]
    Db(#[from] sqlx::Error),
}

/// Build the batch from `since` (or the newest period alone) to the newest.
///
/// # Errors
///
/// [`ServeError`].
pub(crate) async fn serve_batch(
    store: &LogStore,
    pool: &MySqlPool,
    witnesses: &[WitnessClient],
    since: Option<u64>,
    now_unix_secs: u64,
) -> Result<ServedBatch, ServeError> {
    let (head, first) = store.filter_head().await.ok_or(ServeError::NotYet)?;
    let from = match since {
        None => head.period,
        Some(s) => s.clamp(first, head.period),
    };
    let to_cap = head
        .period
        .min(from.saturating_add(RESET_FILTER_MAX_BATCH_PERIODS - 1));

    // Metadata first, so the byte budget is known before any filter is read.
    let meta: Vec<MetaRow> = sqlx::query_as(
        "SELECT period, idx, reset_count, chain, CAST(LENGTH(filter) AS UNSIGNED) \
         FROM log_reset_filters WHERE period >= ? AND period <= ? ORDER BY period ASC",
    )
    .bind(from.saturating_sub(1))
    .bind(to_cap)
    .fetch_all(pool)
    .await?;

    let prev_chain = if from == first {
        [0u8; 32]
    } else {
        meta.first()
            .filter(|m| m.0 + 1 == from)
            .and_then(|m| <[u8; 32]>::try_from(m.3.as_slice()).ok())
            .ok_or(StoreError::FilterCorrupt { db_idx: 0 })?
    };
    let mut to = from;
    let mut to_idx = None;
    let mut budget = 0usize;
    let mut wanted: Vec<u64> = Vec::new();
    for (period, idx, count, _, len) in meta.iter().filter(|m| m.0 >= from) {
        let len = usize::try_from(len.unwrap_or(0)).unwrap_or(usize::MAX);
        if *period > from && budget.saturating_add(len) > RESET_FILTER_MAX_BATCH_FILTER_BYTES {
            break;
        }
        budget = budget.saturating_add(len);
        to = *period;
        to_idx = Some(*idx);
        if *count > 0 {
            wanted.push(*period);
        }
    }
    let to_idx = to_idx.ok_or(StoreError::FilterCorrupt { db_idx: 0 })?;

    let mut entries = Vec::with_capacity(wanted.len());
    if let (Some(lo), Some(hi)) = (wanted.first(), wanted.last()) {
        let rows: Vec<(u64, Vec<u8>)> = sqlx::query_as(
            "SELECT period, filter FROM log_reset_filters \
             WHERE period >= ? AND period <= ? AND filter IS NOT NULL ORDER BY period ASC",
        )
        .bind(lo)
        .bind(hi)
        .fetch_all(pool)
        .await?;
        for (period, filter) in rows {
            entries.push(BatchEntry { period, filter });
        }
    }

    let (root, cosigs) = store.root_with_cosig(pool, witnesses, now_unix_secs).await;
    let audit_path = store.inclusion_at(to_idx, root.log_size).await?;
    let batch = ResetFilterBatch {
        root,
        cosigs,
        prev_chain,
        from_period: from,
        to_period: to,
        head_period: head.period,
        leaf_index: to_idx,
        audit_path,
        entries,
    };
    Ok(ServedBatch {
        batch: batch.encode(),
        from_period: from,
        to_period: to,
        head_period: head.period,
    })
}

/// One closed period's row: `(idx, reset_count, filter_hash, chain,
/// filter)`.
pub(crate) type PeriodRow = (u64, u32, Vec<u8>, Vec<u8>, Option<Vec<u8>>);

/// One closed period's row, if closed.
///
/// # Errors
///
/// A database failure.
pub(crate) async fn period_row(
    pool: &MySqlPool,
    period: u64,
) -> Result<Option<PeriodRow>, sqlx::Error> {
    sqlx::query_as(
        "SELECT idx, reset_count, filter_hash, chain, filter \
         FROM log_reset_filters WHERE period = ?",
    )
    .bind(period)
    .fetch_optional(pool)
    .await
}

/// Spawn the closer: once now (a catch-up after a stop), then every
/// [`CLOSE_INTERVAL`].
pub(crate) fn spawn_closer(store: Arc<LogStore>, pool: MySqlPool) -> tokio::task::JoinHandle<()> {
    lakko_metrics::job_registered(JOB);
    tokio::spawn(async move {
        let mut interval = tokio::time::interval(CLOSE_INTERVAL);
        interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        loop {
            interval.tick().await;
            match store
                .close_due_periods(&pool, crate::handlers::now_unix_secs())
                .await
            {
                Ok(_) => lakko_metrics::job_succeeded(JOB),
                Err(e) => {
                    lakko_metrics::job_failed(JOB);
                    tracing::error!(error = %e, "closing a reset-filter period failed");
                },
            }
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use lakko_crypto::signing;
    use lakko_transparency::{
        account_username_hash, verify_reset_filter_batch, ChainHead, InMemoryLog,
    };
    use sqlx::mysql::MySqlPoolOptions;

    async fn pool() -> Option<MySqlPool> {
        let Ok(url) = std::env::var("LAKKO_TRANSPARENCY_TEST_DATABASE_URL") else {
            eprintln!("skipping reset-filter DB test: LAKKO_TRANSPARENCY_TEST_DATABASE_URL unset");
            return None;
        };
        let pool = MySqlPoolOptions::new()
            .max_connections(4)
            .connect(&url)
            .await
            .expect("connect test DB");
        crate::MIGRATIONS.run(&pool).await.expect("run migrations");
        for clear in [
            "DELETE FROM log_entries",
            "DELETE FROM log_announcements",
            "DELETE FROM log_reset_filters",
        ] {
            sqlx::query(clear).execute(&pool).await.expect("clear");
        }
        Some(pool)
    }

    async fn reset(store: &LogStore, pool: &MySqlPool, user: [u8; 32], key: u8) {
        store
            .append(
                pool,
                user,
                vec![key; 32],
                true,
                None,
                crate::store::GenesisAttestGate::default(),
                0,
            )
            .await
            .expect("append reset");
    }

    /// Close periods with resets in some of them, serve batches, verify
    /// them with the client code, survive a reload with a catch-up, and
    /// refuse nothing a client should accept.
    #[tokio::test]
    #[allow(clippy::too_many_lines)]
    async fn close_serve_verify_and_reload() {
        let Some(pool) = pool().await else {
            return;
        };
        let operator = signing::SigningKey::from_seed(&[0x23; 32]);
        let op_key = operator.verifying_key();
        let store = LogStore::from_log(InMemoryLog::new(operator.clone()));
        let alice = account_username_hash(&[1u8; 16]);
        let bob = account_username_hash(&[2u8; 16]);
        let carol = account_username_hash(&[3u8; 16]);
        let base = 1_800_000_000u64 / 60 * 60;

        // Nothing closed: nothing served.
        assert!(matches!(
            serve_batch(&store, &pool, &[], None, base).await,
            Err(ServeError::NotYet)
        ));

        // A reset before the first period is in no filter (first is empty).
        reset(&store, &pool, carol, 9).await;
        assert_eq!(store.close_due_periods(&pool, base).await.unwrap(), 1);
        let p0 = base / 60 - 1;
        // Same clock: nothing more to close.
        assert_eq!(store.close_due_periods(&pool, base + 30).await.unwrap(), 0);

        // Alice resets in p0 + 1, then three periods pass at once.
        reset(&store, &pool, alice, 1).await;
        assert_eq!(
            store.close_due_periods(&pool, base + 3 * 60).await.unwrap(),
            3
        );
        // Bob in p0 + 4.
        reset(&store, &pool, bob, 2).await;
        assert_eq!(
            store.close_due_periods(&pool, base + 4 * 60).await.unwrap(),
            1
        );
        let now = base + 4 * 60 + 10;

        // A fresh client starts at the head.
        let served = serve_batch(&store, &pool, &[], None, now).await.unwrap();
        assert_eq!((served.from_period, served.to_period), (p0 + 4, p0 + 4));
        let v = verify_reset_filter_batch(&served.batch, None, &op_key, None, now).unwrap();
        assert_eq!(v.hits(&[alice, bob, carol]), vec![1]);
        assert!(v.up_to_date());

        // A client holding p0 catches up and sees alice and bob, not carol.
        let first = serve_batch(&store, &pool, &[], Some(p0), now)
            .await
            .unwrap();
        let held = verify_reset_filter_batch(&first.batch, None, &op_key, None, now)
            .unwrap()
            .head;
        assert_eq!(held.period, p0 + 4);
        let p0_head = {
            let row = period_row(&pool, p0).await.unwrap().unwrap();
            ChainHead {
                period: p0,
                chain: <[u8; 32]>::try_from(row.3.as_slice()).unwrap(),
            }
        };
        let v = verify_reset_filter_batch(&first.batch, Some(p0_head), &op_key, None, now).unwrap();
        assert_eq!(v.hits(&[alice, bob, carol]), vec![0, 1]);
        assert_eq!(v.head, held);

        // Reload: the tree and the chain come back; a catch-up after a
        // stop closes the missed periods consecutively.
        let reloaded = LogStore::load(&pool, operator.clone()).await.unwrap();
        assert_eq!(
            reloaded.signed_root(5).await.tree_root,
            store.signed_root(5).await.tree_root
        );
        assert_eq!(
            reloaded
                .close_due_periods(&pool, base + 10 * 60)
                .await
                .unwrap(),
            6
        );
        let later = base + 10 * 60 + 5;
        let served = serve_batch(&reloaded, &pool, &[], Some(held.period), later)
            .await
            .unwrap();
        let v = verify_reset_filter_batch(&served.batch, Some(held), &op_key, None, later).unwrap();
        assert_eq!(v.head.period, p0 + 10);
        assert_eq!(v.hits(&[alice, bob, carol]), Vec::<usize>::new());
        assert!(v.up_to_date());

        // The period row is what the batch commits to.
        let row = period_row(&pool, p0 + 1).await.unwrap().unwrap();
        assert_eq!(row.1, 1);
        assert!(row.4.is_some());
        assert!(period_row(&pool, p0 + 2)
            .await
            .unwrap()
            .unwrap()
            .4
            .is_none());

        for clear in [
            "DELETE FROM log_entries",
            "DELETE FROM log_announcements",
            "DELETE FROM log_reset_filters",
        ] {
            sqlx::query(clear).execute(&pool).await.expect("clear");
        }
        pool.close().await;
    }
}
