// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! The reset-filter leaf, its chain across periods, and the batch a client
//! downloads and verifies against the witnessed root ([ADR-0078] section 7,
//! "As built 2026-11-30").
//!
//! ## The leaf and the chain
//!
//! When a period closes the transparency service appends one leaf to the KT
//! log, for every period, an empty one included:
//!
//! ```text
//! leaf  = "lakko/transparency/reset-filter-leaf/v1\0"
//!         ‖ period(8 BE) ‖ count(4 BE) ‖ filter_hash(32) ‖ chain(32)
//! filter_hash = BLAKE3("lakko/transparency/reset-filter-hash/v1\0" ‖ filter bytes)
//!               (zero filter bytes for an empty period)
//! chain = BLAKE3("lakko/transparency/reset-filter-chain/v1\0"
//!                ‖ previous chain(32) ‖ period(8 BE) ‖ count(4 BE) ‖ filter_hash(32))
//! ```
//!
//! 116 bytes. The first leaf's previous chain is 32 zero bytes. Periods are
//! consecutive: the service never skips one (after a stop it closes the
//! missed periods as empty, since no reset can be appended while it is
//! down). A period's filter holds the resets appended between the previous
//! period's leaf and its own, by position in the log.
//!
//! ## Why a leaf per period, and why a chain
//!
//! The leaf puts the filter under the operator's signed root and the
//! witnesses' co-signatures (ADR-0020 / ADR-0039), so every client is served
//! the same root and the operator cannot show one client a root without a
//! period's leaf. The chain lets one inclusion proof (for the last period of
//! a batch) bind every filter in the batch, and makes a period's content
//! single-valued for a client: a client keeps the chain value of the last
//! period it verified, and every later batch must reproduce it. To show two
//! clients different filters for one period the operator must append two
//! leaves for that period and keep two chains going for every later period,
//! both in the one witnessed log, where any monitor reading the log sees two
//! leaves for one period. A leaf for an empty period is what lets a client
//! tell "nothing happened" from "the operator stopped telling me": the
//! client requires the newest period it verified to be recent
//! ([`RESET_FILTER_MAX_HEAD_LAG_PERIODS`]).
//!
//! ## What this does not prove
//!
//! - That a filter is complete. `is_reset` is the operator's flag, stored
//!   beside the identity leaf and not in its bytes, so a filter that leaves
//!   out a reset still verifies; it leaves it out for every client alike,
//!   and a monitor holding the flags can see it. A device that reset can
//!   check its own `username_hash` hits the filter of the period after its
//!   reset (self-monitoring).
//! - That a client is told promptly: the operator can withhold new leaves.
//!   The client notices when its newest verified period falls more than
//!   [`RESET_FILTER_MAX_HEAD_LAG_PERIODS`] behind its own clock, and then
//!   trusts no miss.
//!
//! ## The batch
//!
//! ```text
//! batch = version(1) = 0x01
//!       ‖ tree_root(32) ‖ log_size(8 BE) ‖ timestamp(8 BE) ‖ root_signature(64)
//!       ‖ cosig_count(1) ‖ cosig(105) × cosig_count
//!       ‖ prev_chain(32)
//!       ‖ from_period(8 BE) ‖ to_period(8 BE) ‖ head_period(8 BE)
//!       ‖ leaf_index(8 BE) ‖ path_len(1) ‖ node(32) × path_len
//!       ‖ entry_count(4 BE) ‖ (period(8 BE) ‖ filter_len(4 BE) ‖ filter) × entry_count
//! ```
//!
//! `from..=to` is at most [`RESET_FILTER_MAX_BATCH_PERIODS`] periods; the
//! entries are the non-empty ones, strictly ascending inside the range;
//! `prev_chain` is the chain value of the period before `from`;
//! `leaf_index` and the path prove the leaf of `to` in the root;
//! `head_period` is the newest closed period the server holds (a hint: the
//! client asks again when `to` is below it). The root is the one
//! `GET /transparency/root` serves, operator-signed and co-signed.
//!
//! [ADR-0078]: ../../../docs/adr/0078-servers-cannot-link-accounts.md

use lakko_crypto::{hash, signing};

use crate::log::SignedRoot;
use crate::merkle::{self, TreeHash};
use crate::reset_filter::{
    last_closed_period, max_encoded_len, FilterError, ResetFilter, RESET_FILTER_PERIOD_SECS,
};
use crate::witness::{verify_witness_quorum, LogId, WITNESS_COSIG_LEN};

/// Domain separator opening every reset-filter leaf. Frozen.
pub const RESET_FILTER_LEAF_DOMAIN: &[u8] = b"lakko/transparency/reset-filter-leaf/v1\0";

/// Domain of the filter hash. Frozen.
pub const RESET_FILTER_HASH_DOMAIN: &[u8] = b"lakko/transparency/reset-filter-hash/v1\0";

/// Domain of the chain. Frozen.
pub const RESET_FILTER_CHAIN_DOMAIN: &[u8] = b"lakko/transparency/reset-filter-chain/v1\0";

/// Length of a reset-filter leaf: 116 bytes.
pub const RESET_FILTER_LEAF_LEN: usize = RESET_FILTER_LEAF_DOMAIN.len() + 8 + 4 + 32 + 32;

const _: () = assert!(RESET_FILTER_LEAF_LEN == 116);

/// Version byte of the batch wire form.
pub const RESET_FILTER_BATCH_VERSION: u8 = 0x01;

/// The most periods one batch spans: one day. **Chosen.**
pub const RESET_FILTER_MAX_BATCH_PERIODS: u64 = 1440;

/// The most filter bytes one batch carries; the server ends a batch early
/// rather than exceed it. **Chosen:** 16 MiB, about 50 full filters.
pub const RESET_FILTER_MAX_BATCH_FILTER_BYTES: usize = 16 * 1024 * 1024;

/// How far the newest verified period may fall behind the client's clock
/// before the client trusts no miss: 10 periods (10 minutes). **Chosen:**
/// room for clock skew and a slow close, short enough to notice withholding.
pub const RESET_FILTER_MAX_HEAD_LAG_PERIODS: u64 = 10;

/// A client absent longer than this stops catching up through filters and
/// checks the people it knows once instead: 7 days (10 080 periods, at most
/// 7 batches). **Chosen:** at the assumed reset rate a week of filters is a
/// few MB, while one check of every contact names each of them to the
/// directory once.
pub const RESET_FILTER_MAX_ABSENCE_PERIODS: u64 = 7 * 24 * 60;

/// Most co-signatures one batch carries.
pub const RESET_FILTER_MAX_COSIGS: usize = 32;

/// Longest audit path accepted (a tree of up to 2^64 leaves).
pub const RESET_FILTER_MAX_PATH: usize = 64;

const _: () = assert!(RESET_FILTER_PERIOD_SECS == 60);

/// Errors decoding or verifying a batch. Codes are frozen; the FFI surfaces
/// carry them first in their messages.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum ResetFilterError {
    /// A filter inside the batch, or the filter set, was refused.
    #[error("filter: {0}")]
    Filter(#[from] FilterError),
    /// The batch wire form is malformed.
    #[error("malformed batch")]
    Malformed,
    /// The root's operator signature does not verify.
    #[error("root signature does not verify")]
    BadRootSignature,
    /// The witness quorum over the root is not met.
    #[error("witness quorum not met")]
    WitnessQuorum,
    /// The batch ends before the period the client already verified.
    #[error("batch ends before the held period")]
    Rollback,
    /// The batch starts after the period following the held one.
    #[error("batch leaves a gap after the held period")]
    Gap,
    /// The chain does not reproduce the value the client holds.
    #[error("chain differs from the held chain")]
    ForkedChain,
    /// The leaf of the last period is not in the root.
    #[error("leaf not included in the root")]
    NotIncluded,
    /// A malformed argument (key length, threshold).
    #[error("bad argument: {0}")]
    BadArgument(&'static str),
}

impl ResetFilterError {
    /// The frozen code of this error.
    #[must_use]
    pub const fn code(&self) -> &'static str {
        match self {
            Self::Filter(f) => f.code(),
            Self::Malformed => "malformed",
            Self::BadRootSignature => "badRootSignature",
            Self::WitnessQuorum => "witnessQuorum",
            Self::Rollback => "rollback",
            Self::Gap => "gap",
            Self::ForkedChain => "forkedChain",
            Self::NotIncluded => "notIncluded",
            Self::BadArgument(_) => "badArgument",
        }
    }
}

/// The hash of a period's filter bytes (zero bytes for an empty period).
#[must_use]
pub fn filter_hash(filter: &[u8]) -> [u8; 32] {
    let mut input = Vec::with_capacity(RESET_FILTER_HASH_DOMAIN.len() + filter.len());
    input.extend_from_slice(RESET_FILTER_HASH_DOMAIN);
    input.extend_from_slice(filter);
    hash::blake3(&input)
}

/// The chain value of `period` after `prev`.
#[must_use]
pub fn next_chain(prev: &[u8; 32], period: u64, count: u32, filter_hash: &[u8; 32]) -> [u8; 32] {
    let mut input = Vec::with_capacity(RESET_FILTER_CHAIN_DOMAIN.len() + 32 + 8 + 4 + 32);
    input.extend_from_slice(RESET_FILTER_CHAIN_DOMAIN);
    input.extend_from_slice(prev);
    input.extend_from_slice(&period.to_be_bytes());
    input.extend_from_slice(&count.to_be_bytes());
    input.extend_from_slice(filter_hash);
    hash::blake3(&input)
}

/// One period's leaf.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ResetFilterLeaf {
    /// The period.
    pub period: u64,
    /// Distinct resets in the filter (0 for an empty period).
    pub count: u32,
    /// [`filter_hash`] of the filter bytes.
    pub filter_hash: [u8; 32],
    /// The chain value through this period.
    pub chain: [u8; 32],
}

impl ResetFilterLeaf {
    /// The leaf after `prev_chain` for `period`, whose filter is `filter`
    /// (`None` for an empty period).
    #[must_use]
    pub fn for_period(prev_chain: &[u8; 32], period: u64, filter: Option<&ResetFilter>) -> Self {
        let (count, bytes) = filter.map_or((0, Vec::new()), |f| (f.count(), f.encode()));
        let fh = filter_hash(&bytes);
        Self {
            period,
            count,
            filter_hash: fh,
            chain: next_chain(prev_chain, period, count, &fh),
        }
    }

    /// The leaf bytes the Merkle tree hashes.
    #[must_use]
    pub fn canonical_bytes(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(RESET_FILTER_LEAF_LEN);
        out.extend_from_slice(RESET_FILTER_LEAF_DOMAIN);
        out.extend_from_slice(&self.period.to_be_bytes());
        out.extend_from_slice(&self.count.to_be_bytes());
        out.extend_from_slice(&self.filter_hash);
        out.extend_from_slice(&self.chain);
        out
    }
}

/// One non-empty period of a batch.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct BatchEntry {
    /// The period.
    pub period: u64,
    /// Its filter's wire form.
    pub filter: Vec<u8>,
}

/// A batch as served (see the module docs for the wire form).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ResetFilterBatch {
    /// The root the leaf of `to_period` is proven in.
    pub root: SignedRoot,
    /// Witness co-signatures over the root, 105 bytes each.
    pub cosigs: Vec<Vec<u8>>,
    /// The chain value of `from_period - 1`.
    pub prev_chain: [u8; 32],
    /// First period of the range.
    pub from_period: u64,
    /// Last period of the range; its leaf is proven.
    pub to_period: u64,
    /// The newest closed period the server holds (a hint).
    pub head_period: u64,
    /// Log index of the leaf of `to_period`.
    pub leaf_index: u64,
    /// Its audit path in `root`.
    pub audit_path: Vec<TreeHash>,
    /// The non-empty periods, ascending.
    pub entries: Vec<BatchEntry>,
}

struct Reader<'a> {
    bytes: &'a [u8],
    at: usize,
}

impl<'a> Reader<'a> {
    fn take(&mut self, n: usize) -> Result<&'a [u8], ResetFilterError> {
        let end = self.at.checked_add(n).ok_or(ResetFilterError::Malformed)?;
        let out = self
            .bytes
            .get(self.at..end)
            .ok_or(ResetFilterError::Malformed)?;
        self.at = end;
        Ok(out)
    }

    fn array<const N: usize>(&mut self) -> Result<[u8; N], ResetFilterError> {
        let mut out = [0u8; N];
        out.copy_from_slice(self.take(N)?);
        Ok(out)
    }

    fn u8(&mut self) -> Result<u8, ResetFilterError> {
        Ok(self.take(1)?[0])
    }

    fn u32(&mut self) -> Result<u32, ResetFilterError> {
        Ok(u32::from_be_bytes(self.array()?))
    }

    fn u64(&mut self) -> Result<u64, ResetFilterError> {
        Ok(u64::from_be_bytes(self.array()?))
    }
}

impl ResetFilterBatch {
    /// The wire form.
    #[must_use]
    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::new();
        out.push(RESET_FILTER_BATCH_VERSION);
        out.extend_from_slice(&self.root.tree_root);
        out.extend_from_slice(&self.root.log_size.to_be_bytes());
        out.extend_from_slice(&self.root.timestamp_unix.to_be_bytes());
        out.extend_from_slice(&self.root.signature.to_bytes());
        out.push(u8::try_from(self.cosigs.len()).unwrap_or(u8::MAX));
        for c in &self.cosigs {
            out.extend_from_slice(c);
        }
        out.extend_from_slice(&self.prev_chain);
        out.extend_from_slice(&self.from_period.to_be_bytes());
        out.extend_from_slice(&self.to_period.to_be_bytes());
        out.extend_from_slice(&self.head_period.to_be_bytes());
        out.extend_from_slice(&self.leaf_index.to_be_bytes());
        out.push(u8::try_from(self.audit_path.len()).unwrap_or(u8::MAX));
        for node in &self.audit_path {
            out.extend_from_slice(node);
        }
        out.extend_from_slice(
            &u32::try_from(self.entries.len())
                .unwrap_or(u32::MAX)
                .to_be_bytes(),
        );
        for e in &self.entries {
            out.extend_from_slice(&e.period.to_be_bytes());
            out.extend_from_slice(
                &u32::try_from(e.filter.len())
                    .unwrap_or(u32::MAX)
                    .to_be_bytes(),
            );
            out.extend_from_slice(&e.filter);
        }
        out
    }

    /// Decode a wire form. Bounded: every count is checked against its
    /// limit before anything is read for it, and nothing may follow the last
    /// entry. The filters are not decoded here (see
    /// [`verify_reset_filter_batch`]).
    ///
    /// # Errors
    ///
    /// [`ResetFilterError::Malformed`].
    pub fn decode(bytes: &[u8]) -> Result<Self, ResetFilterError> {
        let mut r = Reader { bytes, at: 0 };
        if r.u8()? != RESET_FILTER_BATCH_VERSION {
            return Err(ResetFilterError::Malformed);
        }
        let tree_root: TreeHash = r.array()?;
        let log_size = r.u64()?;
        let timestamp_unix = r.u64()?;
        let sig: [u8; 64] = r.array()?;
        let signature =
            signing::Signature::from_bytes(&sig).map_err(|_| ResetFilterError::Malformed)?;
        let cosig_count = usize::from(r.u8()?);
        if cosig_count > RESET_FILTER_MAX_COSIGS {
            return Err(ResetFilterError::Malformed);
        }
        let mut cosigs = Vec::with_capacity(cosig_count);
        for _ in 0..cosig_count {
            cosigs.push(r.take(WITNESS_COSIG_LEN)?.to_vec());
        }
        let prev_chain: [u8; 32] = r.array()?;
        let from_period = r.u64()?;
        let to_period = r.u64()?;
        let head_period = r.u64()?;
        if to_period < from_period
            || to_period - from_period >= RESET_FILTER_MAX_BATCH_PERIODS
            || head_period < to_period
        {
            return Err(ResetFilterError::Malformed);
        }
        let leaf_index = r.u64()?;
        if leaf_index >= log_size {
            return Err(ResetFilterError::Malformed);
        }
        let path_len = usize::from(r.u8()?);
        if path_len > RESET_FILTER_MAX_PATH {
            return Err(ResetFilterError::Malformed);
        }
        let mut audit_path = Vec::with_capacity(path_len);
        for _ in 0..path_len {
            audit_path.push(r.array()?);
        }
        let entry_count = r.u32()?;
        let span = to_period - from_period + 1;
        if u64::from(entry_count) > span {
            return Err(ResetFilterError::Malformed);
        }
        let mut entries = Vec::new();
        let mut filter_bytes = 0usize;
        let mut last: Option<u64> = None;
        for _ in 0..entry_count {
            let period = r.u64()?;
            if period < from_period || period > to_period || last.is_some_and(|l| period <= l) {
                return Err(ResetFilterError::Malformed);
            }
            last = Some(period);
            let len = r.u32()? as usize;
            if len == 0 || len > max_encoded_len() {
                return Err(ResetFilterError::Malformed);
            }
            filter_bytes = filter_bytes.saturating_add(len);
            if filter_bytes > RESET_FILTER_MAX_BATCH_FILTER_BYTES {
                return Err(ResetFilterError::Malformed);
            }
            entries.push(BatchEntry {
                period,
                filter: r.take(len)?.to_vec(),
            });
        }
        if r.at != bytes.len() {
            return Err(ResetFilterError::Malformed);
        }
        Ok(Self {
            root: SignedRoot {
                tree_root,
                log_size,
                timestamp_unix,
                signature,
            },
            cosigs,
            prev_chain,
            from_period,
            to_period,
            head_period,
            leaf_index,
            audit_path,
            entries,
        })
    }
}

/// The period and chain value a client last verified.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ChainHead {
    /// The period.
    pub period: u64,
    /// The chain value through it.
    pub chain: [u8; 32],
}

/// The witnesses a client pins and how many must co-sign.
#[derive(Clone, Copy, Debug)]
pub struct WitnessPolicy<'a> {
    /// The pinned witness keys, 32 bytes each.
    pub keys: &'a [&'a [u8]],
    /// How many distinct keys must co-sign (at least 1).
    pub threshold: usize,
}

/// A verified batch.
#[derive(Clone, Debug)]
pub struct VerifiedResetFilters {
    /// The new chain head to keep: the last period of the batch.
    pub head: ChainHead,
    /// Whether more periods are waiting (the batch ended before the
    /// server's newest closed period).
    pub more: bool,
    /// Whether the new head is within [`RESET_FILTER_MAX_HEAD_LAG_PERIODS`]
    /// of the client's clock. When `false`, no miss is trusted.
    pub fresh: bool,
    /// Filters of the periods after the previously held head.
    filters: Vec<(u64, ResetFilter)>,
}

impl VerifiedResetFilters {
    /// The indexes of `username_hashes` that hit a filter of this batch (a
    /// reset, or a false positive at 2^-32 per test and period).
    #[must_use]
    pub fn hits(&self, username_hashes: &[[u8; 32]]) -> Vec<usize> {
        username_hashes
            .iter()
            .enumerate()
            .filter(|(_, h)| self.filters.iter().any(|(_, f)| f.contains(h)))
            .map(|(i, _)| i)
            .collect()
    }

    /// Whether this batch holds no new period and nothing more is waiting
    /// and the head is fresh: a miss of every person means nobody known
    /// reset.
    #[must_use]
    pub const fn up_to_date(&self) -> bool {
        self.fresh && !self.more
    }

    /// Number of non-empty new periods.
    #[must_use]
    pub fn filter_count(&self) -> usize {
        self.filters.len()
    }
}

/// Whether `head` is within [`RESET_FILTER_MAX_HEAD_LAG_PERIODS`] of the
/// newest period closed at `now_unix_secs` on the client's clock.
#[must_use]
pub fn head_is_fresh(head_period: u64, now_unix_secs: u64) -> bool {
    last_closed_period(now_unix_secs).map_or(true, |closed| {
        closed.saturating_sub(head_period) <= RESET_FILTER_MAX_HEAD_LAG_PERIODS
    })
}

/// What a client does next.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CatchUp {
    /// No head held: fetch the newest period only, keep it as the head.
    StartAtHead,
    /// Fetch the periods after the held one.
    Filters {
        /// The held period (`since` in the request).
        since: u64,
    },
    /// Absent too long: check every person known once, then start at the
    /// head.
    CheckContactsOnce,
}

/// The client's next step for a held period (or none) at `now_unix_secs`.
#[must_use]
pub fn catch_up(held_period: Option<u64>, now_unix_secs: u64) -> CatchUp {
    match held_period {
        None => CatchUp::StartAtHead,
        Some(held) => {
            let closed = last_closed_period(now_unix_secs).unwrap_or(0);
            if closed.saturating_sub(held) > RESET_FILTER_MAX_ABSENCE_PERIODS {
                CatchUp::CheckContactsOnce
            } else {
                CatchUp::Filters { since: held }
            }
        },
    }
}

/// Verify a batch and return its new filters.
///
/// 1. Decode (bounded, fail-closed).
/// 2. The root's operator signature under `operator`.
/// 3. The witness quorum over `(tree_root, log_size)` when `witness` is
///    given (`None` is the operator-only posture of a client that pins no
///    witness).
/// 4. Against `held`: the batch may not end before it (`Rollback`) nor start
///    more than one period after it (`Gap`), and the recomputed chain must
///    equal the held value at the held period (`ForkedChain`).
/// 5. The leaf of `to_period`, rebuilt from the recomputed chain, must be
///    included at `leaf_index` in the root (`NotIncluded`).
/// 6. Every filter decodes.
///
/// No rollback check against the client's other roots: the batch is
/// CDN-cached and its root may be older than one the client saw elsewhere,
/// and any root the witnesses co-signed is part of the one log.
///
/// # Errors
///
/// [`ResetFilterError`], never a panic.
pub fn verify_reset_filter_batch(
    bytes: &[u8],
    held: Option<ChainHead>,
    operator: &signing::VerifyingKey,
    witness: Option<WitnessPolicy<'_>>,
    now_unix_secs: u64,
) -> Result<VerifiedResetFilters, ResetFilterError> {
    let batch = ResetFilterBatch::decode(bytes)?;
    batch
        .root
        .verify(operator)
        .map_err(|_| ResetFilterError::BadRootSignature)?;
    if let Some(policy) = witness {
        if policy.threshold == 0 {
            return Err(ResetFilterError::BadArgument(
                "threshold must be at least 1",
            ));
        }
        let cosigs: Vec<&[u8]> = batch.cosigs.iter().map(Vec::as_slice).collect();
        verify_witness_quorum(
            &cosigs,
            policy.keys,
            policy.threshold,
            LogId::Kt,
            &batch.root.tree_root,
            batch.root.log_size,
        )
        .map_err(|_| ResetFilterError::WitnessQuorum)?;
    }
    if let Some(h) = held {
        if batch.to_period < h.period {
            return Err(ResetFilterError::Rollback);
        }
        if batch.from_period > h.period.saturating_add(1) {
            return Err(ResetFilterError::Gap);
        }
        if batch.from_period == h.period.saturating_add(1) && batch.prev_chain != h.chain {
            return Err(ResetFilterError::ForkedChain);
        }
    }

    let mut decoded: Vec<(u64, ResetFilter, [u8; 32])> = Vec::with_capacity(batch.entries.len());
    for e in &batch.entries {
        let f = ResetFilter::decode(&e.filter)?;
        decoded.push((e.period, f, filter_hash(&e.filter)));
    }

    let empty_hash = filter_hash(&[]);
    let mut chain = batch.prev_chain;
    let mut next = decoded.iter().peekable();
    let mut last_leaf = None;
    for period in batch.from_period..=batch.to_period {
        let (count, fh) = match next.peek() {
            Some((p, f, h)) if *p == period => {
                let out = (f.count(), *h);
                next.next();
                out
            },
            _ => (0, empty_hash),
        };
        chain = next_chain(&chain, period, count, &fh);
        if let Some(h) = held {
            if period == h.period && chain != h.chain {
                return Err(ResetFilterError::ForkedChain);
            }
        }
        if period == batch.to_period {
            last_leaf = Some(ResetFilterLeaf {
                period,
                count,
                filter_hash: fh,
                chain,
            });
        }
    }
    let leaf = last_leaf.ok_or(ResetFilterError::Malformed)?;
    if !merkle::verify_inclusion(
        &leaf.canonical_bytes(),
        batch.leaf_index,
        batch.root.log_size,
        &batch.audit_path,
        &batch.root.tree_root,
    ) {
        return Err(ResetFilterError::NotIncluded);
    }

    let held_period = held.map(|h| h.period);
    let filters = decoded
        .into_iter()
        .filter(|(p, _, _)| held_period.map_or(true, |h| *p > h))
        .map(|(p, f, _)| (p, f))
        .collect();
    Ok(VerifiedResetFilters {
        head: ChainHead {
            period: leaf.period,
            chain: leaf.chain,
        },
        more: batch.head_period > batch.to_period,
        fresh: head_is_fresh(leaf.period, now_unix_secs),
        filters,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::log::{InMemoryLog, LogEntry};
    use crate::witness::sign_witness_cosig;
    use lakko_crypto::signing::SigningKey;
    use proptest::prelude::*;

    fn user(i: u32) -> [u8; 32] {
        hash::blake3(&i.to_be_bytes())
    }

    /// A log with an identity leaf, then one filter leaf per period from
    /// `first`, the resets of `resets[k]` in period `first + k`.
    struct Fixture {
        log: InMemoryLog,
        leaves: Vec<(u64, u64, ResetFilterLeaf, Option<Vec<u8>>)>,
    }

    fn fixture(first: u64, resets: &[Vec<u32>]) -> Fixture {
        let mut log = InMemoryLog::new(SigningKey::from_seed(&[7; 32]));
        let mut prev = [0u8; 32];
        let mut leaves = Vec::new();
        for (k, set) in resets.iter().enumerate() {
            log.append(LogEntry {
                username_hash: user(10_000 + u32::try_from(k).unwrap()),
                identity_pubkey: vec![1; 32],
                version: 1,
            });
            let period = first + k as u64;
            let keys: Vec<[u8; 32]> = set.iter().map(|&u| user(u)).collect();
            let filter = if keys.is_empty() {
                None
            } else {
                Some(ResetFilter::build(&keys).unwrap())
            };
            let leaf = ResetFilterLeaf::for_period(&prev, period, filter.as_ref());
            prev = leaf.chain;
            let idx = log.append_reset_filter(&leaf);
            leaves.push((period, idx, leaf, filter.map(|f| f.encode())));
        }
        Fixture { log, leaves }
    }

    impl Fixture {
        fn batch(&self, from: u64, to: u64, witness: &[SigningKey]) -> ResetFilterBatch {
            let root = self.log.sign_current_root(1_800_000_000);
            let cosigs = witness
                .iter()
                .map(|k| sign_witness_cosig(k, LogId::Kt, &root.tree_root, root.log_size).to_vec())
                .collect();
            let first = self.leaves[0].0;
            let prev_chain = if from == first {
                [0; 32]
            } else {
                self.leaves[usize::try_from(from - first - 1).unwrap()]
                    .2
                    .chain
            };
            let last = &self.leaves[usize::try_from(to - first).unwrap()];
            let entries = self
                .leaves
                .iter()
                .filter(|(p, _, _, f)| *p >= from && *p <= to && f.is_some())
                .map(|(p, _, _, f)| BatchEntry {
                    period: *p,
                    filter: f.clone().unwrap(),
                })
                .collect();
            ResetFilterBatch {
                root,
                cosigs,
                prev_chain,
                from_period: from,
                to_period: to,
                head_period: self.leaves.last().unwrap().0,
                leaf_index: last.1,
                audit_path: self.log.prove_inclusion(last.1).unwrap().audit_path,
                entries,
            }
        }

        fn head(&self, period: u64) -> ChainHead {
            let first = self.leaves[0].0;
            ChainHead {
                period,
                chain: self.leaves[usize::try_from(period - first).unwrap()]
                    .2
                    .chain,
            }
        }
    }

    const FIRST: u64 = 30_000_000;
    // A clock where FIRST + 5 is the last closed period.
    const NOW: u64 = (FIRST + 6) * 60 + 1;

    fn scenario() -> Fixture {
        fixture(
            FIRST,
            &[vec![], vec![1, 2], vec![], vec![3], vec![], vec![4, 5, 6]],
        )
    }

    #[test]
    fn the_leaf_is_pinned_and_differs_from_the_other_kinds() {
        let leaf = ResetFilterLeaf::for_period(&[0; 32], 5, None);
        let bytes = leaf.canonical_bytes();
        assert_eq!(bytes.len(), RESET_FILTER_LEAF_LEN);
        assert!(bytes.starts_with(RESET_FILTER_LEAF_DOMAIN));
        assert_eq!(&bytes[40..48], &5u64.to_be_bytes());
        assert_eq!(&bytes[48..52], &0u32.to_be_bytes());
        assert_eq!(&bytes[52..84], &filter_hash(&[]));
        assert!(!bytes.starts_with(crate::reset_seals::ANNOUNCEMENT_LEAF_DOMAIN));
        assert_ne!(RESET_FILTER_LEAF_LEN, crate::ANNOUNCEMENT_LEAF_LEN);
    }

    #[test]
    fn a_fresh_client_starts_at_the_head_and_a_held_one_catches_up() {
        let fx = scenario();
        let op = fx.log.operator_key();
        let last = FIRST + 5;
        // Fresh client: the head period alone.
        let v =
            verify_reset_filter_batch(&fx.batch(last, last, &[]).encode(), None, &op, None, NOW)
                .unwrap();
        assert_eq!(v.head, fx.head(last));
        assert!(v.up_to_date());
        assert_eq!(v.hits(&[user(4), user(1), user(9)]), vec![0]);

        // A client holding FIRST + 1 fetches FIRST + 2 ..= last.
        let held = fx.head(FIRST + 1);
        let v = verify_reset_filter_batch(
            &fx.batch(FIRST + 2, last, &[]).encode(),
            Some(held),
            &op,
            None,
            NOW,
        )
        .unwrap();
        assert_eq!(v.head, fx.head(last));
        assert_eq!(v.filter_count(), 2);
        // 1 and 2 reset in the held period itself: already seen.
        assert_eq!(v.hits(&[user(1), user(3), user(6), user(8)]), vec![1, 2]);

        // A batch that starts at the held period re-serves it, checked.
        let v = verify_reset_filter_batch(
            &fx.batch(FIRST + 1, FIRST + 3, &[]).encode(),
            Some(held),
            &op,
            None,
            NOW,
        )
        .unwrap();
        assert_eq!(v.hits(&[user(1), user(3)]), vec![1]);
        assert!(v.more);
        assert!(!v.up_to_date());
    }

    #[test]
    fn the_witness_quorum_is_required_when_pinned() {
        let fx = scenario();
        let op = fx.log.operator_key();
        let w1 = SigningKey::from_seed(&[1; 32]);
        let w2 = SigningKey::from_seed(&[2; 32]);
        let k1 = w1.verifying_key().to_bytes();
        let k2 = w2.verifying_key().to_bytes();
        let keys: [&[u8]; 2] = [&k1, &k2];
        let policy = WitnessPolicy {
            keys: &keys,
            threshold: 2,
        };
        let last = FIRST + 5;
        let both = fx.batch(last, last, &[w1.clone(), w2]).encode();
        assert!(verify_reset_filter_batch(&both, None, &op, Some(policy), NOW).is_ok());
        let one = fx.batch(last, last, &[w1]).encode();
        assert_eq!(
            verify_reset_filter_batch(&one, None, &op, Some(policy), NOW).unwrap_err(),
            ResetFilterError::WitnessQuorum
        );
        let zero = WitnessPolicy {
            keys: &keys,
            threshold: 0,
        };
        assert_eq!(
            verify_reset_filter_batch(&both, None, &op, Some(zero), NOW)
                .unwrap_err()
                .code(),
            "badArgument"
        );
    }

    #[test]
    fn every_failure_is_refused() {
        let fx = scenario();
        let op = fx.log.operator_key();
        let last = FIRST + 5;
        let good = fx.batch(FIRST + 2, last, &[]);

        // Another operator.
        let other = SigningKey::from_seed(&[9; 32]).verifying_key();
        assert_eq!(
            verify_reset_filter_batch(&good.encode(), None, &other, None, NOW).unwrap_err(),
            ResetFilterError::BadRootSignature
        );
        // Rollback, gap, fork against the held head.
        assert_eq!(
            verify_reset_filter_batch(
                &fx.batch(FIRST + 2, FIRST + 3, &[]).encode(),
                Some(fx.head(FIRST + 4)),
                &op,
                None,
                NOW
            )
            .unwrap_err(),
            ResetFilterError::Rollback
        );
        assert_eq!(
            verify_reset_filter_batch(&good.encode(), Some(fx.head(FIRST)), &op, None, NOW)
                .unwrap_err(),
            ResetFilterError::Gap
        );
        let mut forked = fx.head(FIRST + 1);
        forked.chain[0] ^= 1;
        assert_eq!(
            verify_reset_filter_batch(&good.encode(), Some(forked), &op, None, NOW).unwrap_err(),
            ResetFilterError::ForkedChain
        );
        let mut forked = fx.head(FIRST + 3);
        forked.chain[0] ^= 1;
        assert_eq!(
            verify_reset_filter_batch(&good.encode(), Some(forked), &op, None, NOW).unwrap_err(),
            ResetFilterError::ForkedChain
        );

        // A filter dropped from the batch: the chain no longer reaches the
        // leaf the root commits to.
        let mut dropped = good.clone();
        dropped.entries.retain(|e| e.period != FIRST + 3);
        assert_eq!(
            verify_reset_filter_batch(&dropped.encode(), None, &op, None, NOW).unwrap_err(),
            ResetFilterError::NotIncluded
        );
        // A filter replaced by one without the reset.
        let mut swapped = good.clone();
        swapped.entries[0].filter = ResetFilter::build(&[user(77)]).unwrap().encode();
        assert_eq!(
            verify_reset_filter_batch(&swapped.encode(), None, &op, None, NOW).unwrap_err(),
            ResetFilterError::NotIncluded
        );
        // A filter for a period not committed in the root (a leaf the log
        // does not hold).
        let mut unlogged = good.clone();
        unlogged.leaf_index -= 1;
        assert_eq!(
            verify_reset_filter_batch(&unlogged.encode(), None, &op, None, NOW).unwrap_err(),
            ResetFilterError::NotIncluded
        );
        // A forged previous chain for a fresh client.
        let mut prev = good;
        prev.prev_chain[3] ^= 1;
        assert_eq!(
            verify_reset_filter_batch(&prev.encode(), None, &op, None, NOW).unwrap_err(),
            ResetFilterError::NotIncluded
        );
    }

    #[test]
    fn staleness_and_catch_up() {
        let fx = scenario();
        let op = fx.log.operator_key();
        let last = FIRST + 5;
        let batch = fx.batch(last, last, &[]).encode();
        let late = (last + 1 + RESET_FILTER_MAX_HEAD_LAG_PERIODS + 1) * 60;
        let v = verify_reset_filter_batch(&batch, None, &op, None, late).unwrap();
        assert!(!v.fresh);
        assert!(!v.up_to_date());
        let on_time = (last + 1 + RESET_FILTER_MAX_HEAD_LAG_PERIODS) * 60;
        assert!(
            verify_reset_filter_batch(&batch, None, &op, None, on_time)
                .unwrap()
                .fresh
        );

        assert_eq!(catch_up(None, NOW), CatchUp::StartAtHead);
        assert_eq!(
            catch_up(Some(FIRST), NOW),
            CatchUp::Filters { since: FIRST }
        );
        let away = (FIRST + 1 + RESET_FILTER_MAX_ABSENCE_PERIODS + 1) * 60;
        assert_eq!(catch_up(Some(FIRST), away), CatchUp::CheckContactsOnce);
    }

    #[test]
    fn decode_refuses_malformed_shapes() {
        let fx = scenario();
        let good = fx.batch(FIRST + 2, FIRST + 5, &[]).encode();
        assert!(ResetFilterBatch::decode(&good).is_ok());
        for cut in 0..good.len() {
            assert_eq!(
                ResetFilterBatch::decode(&good[..cut]),
                Err(ResetFilterError::Malformed),
                "cut {cut}"
            );
        }
        let mut long = good.clone();
        long.push(0);
        assert_eq!(
            ResetFilterBatch::decode(&long),
            Err(ResetFilterError::Malformed)
        );
        let mut v = good;
        v[0] = 2;
        assert_eq!(
            ResetFilterBatch::decode(&v),
            Err(ResetFilterError::Malformed)
        );
        // A range longer than a day, entries out of order.
        let mut b = fx.batch(FIRST + 2, FIRST + 5, &[]);
        b.from_period = b.to_period - RESET_FILTER_MAX_BATCH_PERIODS;
        assert_eq!(
            ResetFilterBatch::decode(&b.encode()),
            Err(ResetFilterError::Malformed)
        );
        let mut b = fx.batch(FIRST + 2, FIRST + 5, &[]);
        b.entries.reverse();
        assert_eq!(
            ResetFilterBatch::decode(&b.encode()),
            Err(ResetFilterError::Malformed)
        );
    }

    proptest! {
        #![proptest_config(ProptestConfig::with_cases(64))]

        /// No false negatives through the whole pipeline: every reset of
        /// every new period is a hit for a client holding any earlier head,
        /// and a client never re-reports a period it already verified.
        #[test]
        fn every_new_reset_is_a_hit(
            sets in proptest::collection::vec(
                proptest::collection::vec(0u32..500, 0..6), 2..12),
            held_at in 0usize..10,
        ) {
            let fx = fixture(FIRST, &sets);
            let op = fx.log.operator_key();
            let n = sets.len();
            let held_k = held_at % (n - 1);
            let held = fx.head(FIRST + held_k as u64);
            let last = FIRST + n as u64 - 1;
            let now = (last + 1) * 60 + 5;
            let v = verify_reset_filter_batch(
                &fx.batch(FIRST + held_k as u64 + 1, last, &[]).encode(),
                Some(held), &op, None, now,
            ).unwrap();
            prop_assert_eq!(v.head, fx.head(last));
            for set in &sets[held_k + 1..] {
                let keys: Vec<[u8; 32]> = set.iter().map(|&u| user(u)).collect();
                prop_assert_eq!(v.hits(&keys).len(), keys.len());
            }
        }

        /// Arbitrary bytes never panic the batch decoder or the verifier.
        #[test]
        fn decode_and_verify_are_total(bytes in proptest::collection::vec(any::<u8>(), 0..600)) {
            let op = SigningKey::from_seed(&[7; 32]).verifying_key();
            let _ = ResetFilterBatch::decode(&bytes);
            prop_assert!(verify_reset_filter_batch(&bytes, None, &op, None, NOW).is_err());
        }
    }
}
