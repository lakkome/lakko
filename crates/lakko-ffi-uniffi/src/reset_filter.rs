// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! UniFFI surface for the per-period reset filter ([ADR-0078] section 7,
//! as built 2026-11-30). Mirror of `crates/lakko-ffi-wasm/src/reset_filter.rs`.
//!
//! A client keeps the [`FfiResetFilterHead`] of the last batch it verified,
//! asks [`reset_filter_catch_up`] what to fetch, fetches
//! `GET /transparency/reset-filters/latest` or `.../since/{period}`, and
//! hands the decoded `batch_b64` to [`verify_reset_filter_batch`] with the
//! operator key and the witness keys it pins. On success it keeps the new
//! head and tests the `account_username_hash` of every person it knows with
//! [`ResetFilterResult::hits`]; only a hit leads to an identity fetch.
//!
//! Refusals are [`FfiError::ResetFilter`] with `"<code>: <reason>"`, the
//! frozen codes of `lakko_transparency::ResetFilterError`.
//!
//! [ADR-0078]: ../../../docs/adr/0078-servers-cannot-link-accounts.md

use std::sync::Arc;

use lakko_crypto::signing::VerifyingKey;
use lakko_transparency::{
    catch_up, period_at, verify_reset_filter_batch as rust_verify, CatchUp, ChainHead,
    ResetFilterError, VerifiedResetFilters, WitnessPolicy, RESET_FILTER_MAX_ABSENCE_PERIODS,
    RESET_FILTER_MAX_HEAD_LAG_PERIODS, RESET_FILTER_PERIOD_SECS,
};

use crate::FfiError;

fn err(e: &ResetFilterError) -> FfiError {
    FfiError::ResetFilter(format!("{}: {e}", e.code()))
}

fn bad(reason: &'static str) -> FfiError {
    err(&ResetFilterError::BadArgument(reason))
}

/// The last period a client verified and the chain value through it. Keep
/// it across launches (it is not secret).
#[derive(uniffi::Record, Debug, Clone, PartialEq, Eq)]
pub struct FfiResetFilterHead {
    /// The period (minutes since the Unix epoch).
    pub period: u64,
    /// The chain value, 32 bytes.
    pub chain: Vec<u8>,
}

/// What a client fetches next.
#[derive(uniffi::Enum, Debug, Clone, Copy, PartialEq, Eq)]
pub enum FfiResetFilterCatchUp {
    /// No head held: `GET /transparency/reset-filters/latest`.
    StartAtHead,
    /// `GET /transparency/reset-filters/since/{since}`.
    Filters {
        /// The held period.
        since: u64,
    },
    /// Away longer than 7 days: check every person known once, then start
    /// at the head.
    CheckContactsOnce,
}

/// A verified batch.
#[derive(uniffi::Object)]
pub struct ResetFilterResult {
    inner: VerifiedResetFilters,
}

#[uniffi::export]
impl ResetFilterResult {
    /// The head to keep in place of the one passed in.
    #[must_use]
    pub fn head(&self) -> FfiResetFilterHead {
        FfiResetFilterHead {
            period: self.inner.head.period,
            chain: self.inner.head.chain.to_vec(),
        }
    }

    /// More periods are waiting: ask again with the new head.
    #[must_use]
    pub fn more(&self) -> bool {
        self.inner.more
    }

    /// The new head is within 10 minutes of this device's clock.
    #[must_use]
    pub fn fresh(&self) -> bool {
        self.inner.fresh
    }

    /// Fresh and nothing more waiting: a person who does not hit has not
    /// reset. When `false`, no miss is to be trusted.
    #[must_use]
    pub fn up_to_date(&self) -> bool {
        self.inner.up_to_date()
    }

    /// The indexes of `username_hashes` (each the 32-byte
    /// `account_username_hash`) that hit a new period's filter: a reset, or
    /// a false positive at 2^-32 per test and period. A hash of another
    /// length never hits.
    #[must_use]
    pub fn hits(&self, username_hashes: Vec<Vec<u8>>) -> Vec<u32> {
        let keys: Vec<(u32, [u8; 32])> = username_hashes
            .iter()
            .enumerate()
            .filter_map(|(i, h)| {
                Some((
                    u32::try_from(i).ok()?,
                    <[u8; 32]>::try_from(h.as_slice()).ok()?,
                ))
            })
            .collect();
        let arrays: Vec<[u8; 32]> = keys.iter().map(|(_, k)| *k).collect();
        self.inner
            .hits(&arrays)
            .into_iter()
            .filter_map(|i| keys.get(i).map(|(orig, _)| *orig))
            .collect()
    }
}

/// Verify a reset-filter batch (the bytes of `batch_b64`) against the
/// operator key and, when `witness_keys` is not empty, a quorum of
/// `witness_threshold` of them; `held` is the head kept from the last batch
/// (none on first use).
///
/// # Errors
///
/// [`FfiError::ResetFilter`]: `malformed`, `malformedFilter`,
/// `badRootSignature`, `witnessQuorum`, `rollback`, `gap`, `forkedChain`,
/// `notIncluded`, `badArgument`.
#[uniffi::export]
pub fn verify_reset_filter_batch(
    batch: Vec<u8>,
    held: Option<FfiResetFilterHead>,
    operator_key: Vec<u8>,
    witness_keys: Vec<Vec<u8>>,
    witness_threshold: u32,
    now_unix_secs: u64,
) -> Result<Arc<ResetFilterResult>, FfiError> {
    let operator = VerifyingKey::from_bytes(&operator_key)
        .map_err(|_| bad("operator key must be 32 bytes"))?;
    let held = held
        .map(|h| {
            <[u8; 32]>::try_from(h.chain.as_slice())
                .map(|chain| ChainHead {
                    period: h.period,
                    chain,
                })
                .map_err(|_| bad("held chain must be 32 bytes"))
        })
        .transpose()?;
    let keys: Vec<&[u8]> = witness_keys.iter().map(Vec::as_slice).collect();
    let policy = (!keys.is_empty()).then(|| WitnessPolicy {
        keys: &keys,
        threshold: usize::try_from(witness_threshold).unwrap_or(usize::MAX),
    });
    let inner = rust_verify(&batch, held, &operator, policy, now_unix_secs).map_err(|e| err(&e))?;
    Ok(Arc::new(ResetFilterResult { inner }))
}

/// What to fetch next for the held period (`None` on first use).
#[uniffi::export]
#[must_use]
pub fn reset_filter_catch_up(
    held_period: Option<u64>,
    now_unix_secs: u64,
) -> FfiResetFilterCatchUp {
    match catch_up(held_period, now_unix_secs) {
        CatchUp::StartAtHead => FfiResetFilterCatchUp::StartAtHead,
        CatchUp::Filters { since } => FfiResetFilterCatchUp::Filters { since },
        CatchUp::CheckContactsOnce => FfiResetFilterCatchUp::CheckContactsOnce,
    }
}

/// The period length in seconds (60).
#[uniffi::export]
#[must_use]
pub fn reset_filter_period_secs() -> u64 {
    RESET_FILTER_PERIOD_SECS
}

/// The period a Unix time falls in.
#[uniffi::export]
#[must_use]
pub fn reset_filter_period_at(unix_secs: u64) -> u64 {
    period_at(unix_secs)
}

/// How many periods the newest verified one may lag the clock (10).
#[uniffi::export]
#[must_use]
pub fn reset_filter_max_head_lag_periods() -> u64 {
    RESET_FILTER_MAX_HEAD_LAG_PERIODS
}

/// How long an absence the filters still cover, in periods (10 080).
#[uniffi::export]
#[must_use]
pub fn reset_filter_max_absence_periods() -> u64 {
    RESET_FILTER_MAX_ABSENCE_PERIODS
}

#[cfg(test)]
mod tests {
    use super::*;
    use lakko_crypto::signing::SigningKey;
    use lakko_transparency::{
        InMemoryLog, LogEntry, ResetFilter, ResetFilterBatch, ResetFilterLeaf,
    };

    fn user(i: u8) -> [u8; 32] {
        lakko_crypto::hash::blake3(&[i])
    }

    /// One identity leaf, then two periods; user 1 reset in the second.
    fn batch() -> (Vec<u8>, Vec<u8>, u64) {
        let operator = SigningKey::from_seed(&[5; 32]);
        let mut log = InMemoryLog::new(operator.clone());
        log.append(LogEntry {
            username_hash: user(9),
            identity_pubkey: vec![1; 32],
            version: 1,
        });
        let p = 29_000_000u64;
        let l0 = ResetFilterLeaf::for_period(&[0; 32], p, None);
        log.append_reset_filter(&l0);
        let f = ResetFilter::build(&[user(1)]).unwrap();
        let l1 = ResetFilterLeaf::for_period(&l0.chain, p + 1, Some(&f));
        let idx = log.append_reset_filter(&l1);
        let root = log.sign_current_root(1);
        let b = ResetFilterBatch {
            root,
            cosigs: vec![],
            prev_chain: [0; 32],
            from_period: p,
            to_period: p + 1,
            head_period: p + 1,
            leaf_index: idx,
            audit_path: log.prove_inclusion(idx).unwrap().audit_path,
            entries: vec![lakko_transparency::BatchEntry {
                period: p + 1,
                filter: f.encode(),
            }],
        };
        (
            b.encode(),
            operator.verifying_key().to_bytes().to_vec(),
            (p + 2) * 60,
        )
    }

    #[test]
    fn verify_and_hit_through_the_ffi() {
        let (bytes, op, now) = batch();
        let r = verify_reset_filter_batch(bytes.clone(), None, op.clone(), vec![], 0, now).unwrap();
        assert!(r.up_to_date());
        assert_eq!(r.head().period, 29_000_001);
        assert_eq!(
            r.hits(vec![user(3).to_vec(), vec![1, 2], user(1).to_vec()]),
            vec![2]
        );
        // A held head that is not on this chain.
        let forked = FfiResetFilterHead {
            period: 29_000_000,
            chain: vec![7; 32],
        };
        let e = verify_reset_filter_batch(bytes.clone(), Some(forked), op.clone(), vec![], 0, now)
            .err()
            .unwrap();
        assert!(e.to_string().starts_with("forkedChain:"), "{e}");
        // A pinned witness that did not co-sign.
        let w = SigningKey::from_seed(&[6; 32])
            .verifying_key()
            .to_bytes()
            .to_vec();
        let e = verify_reset_filter_batch(bytes, None, op, vec![w], 1, now)
            .err()
            .unwrap();
        assert!(e.to_string().starts_with("witnessQuorum:"), "{e}");
    }

    #[test]
    fn catch_up_and_constants() {
        assert_eq!(reset_filter_period_secs(), 60);
        assert_eq!(reset_filter_period_at(125), 2);
        assert_eq!(
            reset_filter_catch_up(None, 600),
            FfiResetFilterCatchUp::StartAtHead
        );
        assert_eq!(
            reset_filter_catch_up(Some(5), 600),
            FfiResetFilterCatchUp::Filters { since: 5 }
        );
        assert_eq!(
            reset_filter_catch_up(Some(5), 60 * 20_000),
            FfiResetFilterCatchUp::CheckContactsOnce
        );
        assert_eq!(reset_filter_max_absence_periods(), 10_080);
        assert_eq!(reset_filter_max_head_lag_periods(), 10);
    }
}
