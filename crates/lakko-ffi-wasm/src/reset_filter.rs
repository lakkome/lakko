// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! wasm-bindgen surface for the per-period reset filter ([ADR-0078]
//! section 7, as built 2026-11-30). Mirror of
//! `crates/lakko-ffi-uniffi/src/reset_filter.rs`.
//!
//! - `verifyResetFilterBatch(batch, heldPeriod?, heldChain?, operatorKey,
//!   witnessKeys, witnessThreshold, nowUnixSecs)` -> `ResetFilterResult`
//!   (`headPeriod`, `headChain`, `more`, `fresh`, `upToDate`,
//!   `hits(usernameHashes)`). `witnessKeys` is the pinned keys flat (32
//!   bytes each); empty is the operator-only posture. `heldPeriod` and
//!   `heldChain` go together or not at all.
//! - `resetFilterCatchUp(heldPeriod?, nowUnixSecs)` -> `ResetFilterCatchUp`
//!   (`kind`: `"start-at-head"`, `"filters"` with `since`, or
//!   `"check-contacts-once"`).
//! - `resetFilterPeriodSecs()`, `resetFilterPeriodAt(unixSecs)`,
//!   `resetFilterMaxHeadLagPeriods()`, `resetFilterMaxAbsencePeriods()`.
//!
//! Every refusal throws a string `"resetFilter.<code>: <reason>"` with the
//! frozen codes of `lakko_transparency::ResetFilterError`.
//!
//! [ADR-0078]: ../../../docs/adr/0078-servers-cannot-link-accounts.md

use lakko_crypto::signing::VerifyingKey;
use lakko_transparency::{
    catch_up, period_at, verify_reset_filter_batch as rust_verify, CatchUp, ChainHead,
    ResetFilterError, VerifiedResetFilters, WitnessPolicy, RESET_FILTER_MAX_ABSENCE_PERIODS,
    RESET_FILTER_MAX_HEAD_LAG_PERIODS, RESET_FILTER_PERIOD_SECS,
};
use wasm_bindgen::prelude::*;

fn err(e: &ResetFilterError) -> String {
    format!("resetFilter.{}: {e}", e.code())
}

fn bad(reason: &'static str) -> String {
    err(&ResetFilterError::BadArgument(reason))
}

/// A verified reset-filter batch.
#[wasm_bindgen]
pub struct ResetFilterResult {
    inner: VerifiedResetFilters,
}

#[wasm_bindgen]
impl ResetFilterResult {
    /// The period of the head to keep.
    #[wasm_bindgen(getter, js_name = headPeriod)]
    #[must_use]
    pub fn head_period(&self) -> u64 {
        self.inner.head.period
    }

    /// The chain value of the head to keep (32 bytes).
    #[wasm_bindgen(getter, js_name = headChain)]
    #[must_use]
    pub fn head_chain(&self) -> Vec<u8> {
        self.inner.head.chain.to_vec()
    }

    /// More periods are waiting: ask again with the new head.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn more(&self) -> bool {
        self.inner.more
    }

    /// The new head is within 10 minutes of this device's clock.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn fresh(&self) -> bool {
        self.inner.fresh
    }

    /// Fresh and nothing more waiting: a miss means no reset.
    #[wasm_bindgen(getter, js_name = upToDate)]
    #[must_use]
    pub fn up_to_date(&self) -> bool {
        self.inner.up_to_date()
    }

    /// The indexes of the 32-byte `account_username_hash` values in
    /// `usernameHashes` (flat) that hit a new period's filter.
    ///
    /// # Errors
    ///
    /// `resetFilter.badArgument` when the length is not a multiple of 32.
    pub fn hits(&self, username_hashes: &[u8]) -> Result<Vec<u32>, String> {
        if username_hashes.len() % 32 != 0 {
            return Err(bad("usernameHashes must be 32 bytes each"));
        }
        let keys: Vec<[u8; 32]> = username_hashes
            .chunks_exact(32)
            .filter_map(|c| <[u8; 32]>::try_from(c).ok())
            .collect();
        Ok(self
            .inner
            .hits(&keys)
            .into_iter()
            .filter_map(|i| u32::try_from(i).ok())
            .collect())
    }
}

/// Verify a reset-filter batch. See the module docs.
///
/// # Errors
///
/// `resetFilter.<code>: <reason>`.
#[wasm_bindgen(js_name = verifyResetFilterBatch)]
pub fn verify_reset_filter_batch(
    batch: &[u8],
    held_period: Option<u64>,
    held_chain: Option<Vec<u8>>,
    operator_key: &[u8],
    witness_keys: &[u8],
    witness_threshold: u32,
    now_unix_secs: u64,
) -> Result<ResetFilterResult, String> {
    let operator =
        VerifyingKey::from_bytes(operator_key).map_err(|_| bad("operator key must be 32 bytes"))?;
    let held = match (held_period, held_chain) {
        (None, None) => None,
        (Some(period), Some(chain)) => Some(ChainHead {
            period,
            chain: <[u8; 32]>::try_from(chain.as_slice())
                .map_err(|_| bad("held chain must be 32 bytes"))?,
        }),
        _ => return Err(bad("heldPeriod and heldChain go together")),
    };
    if witness_keys.len() % 32 != 0 {
        return Err(bad("witnessKeys must be 32 bytes each"));
    }
    let keys: Vec<&[u8]> = witness_keys.chunks_exact(32).collect();
    let policy = (!keys.is_empty()).then(|| WitnessPolicy {
        keys: &keys,
        threshold: usize::try_from(witness_threshold).unwrap_or(usize::MAX),
    });
    let inner = rust_verify(batch, held, &operator, policy, now_unix_secs).map_err(|e| err(&e))?;
    Ok(ResetFilterResult { inner })
}

/// What to fetch next.
#[wasm_bindgen]
pub struct ResetFilterCatchUp {
    kind: &'static str,
    since: Option<u64>,
}

#[wasm_bindgen]
impl ResetFilterCatchUp {
    /// `"start-at-head"`, `"filters"` or `"check-contacts-once"`.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn kind(&self) -> String {
        self.kind.to_string()
    }

    /// The held period to ask from, for `"filters"`.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn since(&self) -> Option<u64> {
        self.since
    }
}

/// What to fetch next for the held period (absent on first use).
#[wasm_bindgen(js_name = resetFilterCatchUp)]
#[must_use]
pub fn reset_filter_catch_up(held_period: Option<u64>, now_unix_secs: u64) -> ResetFilterCatchUp {
    match catch_up(held_period, now_unix_secs) {
        CatchUp::StartAtHead => ResetFilterCatchUp {
            kind: "start-at-head",
            since: None,
        },
        CatchUp::Filters { since } => ResetFilterCatchUp {
            kind: "filters",
            since: Some(since),
        },
        CatchUp::CheckContactsOnce => ResetFilterCatchUp {
            kind: "check-contacts-once",
            since: None,
        },
    }
}

/// The period length in seconds (60).
#[wasm_bindgen(js_name = resetFilterPeriodSecs)]
#[must_use]
pub fn reset_filter_period_secs() -> u64 {
    RESET_FILTER_PERIOD_SECS
}

/// The period a Unix time falls in.
#[wasm_bindgen(js_name = resetFilterPeriodAt)]
#[must_use]
pub fn reset_filter_period_at(unix_secs: u64) -> u64 {
    period_at(unix_secs)
}

/// How many periods the newest verified one may lag the clock (10).
#[wasm_bindgen(js_name = resetFilterMaxHeadLagPeriods)]
#[must_use]
pub fn reset_filter_max_head_lag_periods() -> u64 {
    RESET_FILTER_MAX_HEAD_LAG_PERIODS
}

/// How long an absence the filters still cover, in periods (10 080).
#[wasm_bindgen(js_name = resetFilterMaxAbsencePeriods)]
#[must_use]
pub fn reset_filter_max_absence_periods() -> u64 {
    RESET_FILTER_MAX_ABSENCE_PERIODS
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn arguments_are_checked() {
        let op = [0u8; 31];
        let e = verify_reset_filter_batch(&[], None, None, &op, &[], 0, 0)
            .err()
            .unwrap();
        assert!(e.starts_with("resetFilter.badArgument:"), "{e}");
        let op = lakko_crypto::signing::SigningKey::from_seed(&[1; 32])
            .verifying_key()
            .to_bytes();
        let e = verify_reset_filter_batch(&[], Some(1), None, &op, &[], 0, 0)
            .err()
            .unwrap();
        assert!(e.starts_with("resetFilter.badArgument:"), "{e}");
        let e = verify_reset_filter_batch(&[1], None, None, &op, &[], 0, 0)
            .err()
            .unwrap();
        assert!(e.starts_with("resetFilter.malformed:"), "{e}");
        assert_eq!(reset_filter_catch_up(None, 0).kind(), "start-at-head");
        assert_eq!(reset_filter_catch_up(Some(3), 600).since(), Some(3));
        assert_eq!(reset_filter_period_at(61), 1);
    }
}
