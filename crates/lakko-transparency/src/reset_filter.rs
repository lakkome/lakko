// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! The per-period reset filter ([ADR-0078] section 7, "As built 2026-11-30").
//!
//! Every 60 seconds the transparency service closes a **period** and
//! publishes a compact filter over `account_username_hash(account_id)` of
//! every identity leaf flagged `is_reset` that was appended to the log since
//! the previous period's filter leaf. Every client downloads the same
//! filters, tests the people it knows locally, and fetches an identity
//! bundle only on a hit, so no request names an account the client is merely
//! interested in.
//!
//! This module is the filter itself and the period arithmetic. The leaf, the
//! chain across periods and the client-side verification against the
//! witnessed root are in [`crate::reset_filter_batch`].
//!
//! ## The filter
//!
//! A 3-wise **binary fuse filter** (Graf and Lemire, 2022) with **32-bit
//! fingerprints**. A member always tests positive (no false negatives). A
//! non-member tests positive with probability 2^-32 per test.
//!
//! **Why 32 bits, chosen 2026-11-30, not measured:** with 60-second periods
//! a client tests each person it knows once per period, 1440 times a day.
//! With 8-bit fingerprints (2^-8) a client knowing 150 people would make
//! about 840 false fetches a day, each one naming a person who did not
//! reset; with 16-bit about 3.3 a day, which over months names most of the
//! contact list to the directory. With 32-bit it is about 5 * 10^-5 a day.
//! The cost is size: about 38 bits an entry for large sets and more for
//! small ones (192 bytes for 19 entries, the assumed average at a billion
//! accounts and 1% resetting a year; an assumption, not a measurement).
//!
//! Construction is in integer arithmetic only (no floating `log`), so the
//! sizes depend on the entry count alone and a decoder recomputes them: the
//! wire carries the version, the seed, the count and the fingerprints, and
//! anything whose length is not exactly what the count gives is refused.
//!
//! ```text
//! filter = version(1) = 0x01 ‖ seed(8 BE) ‖ count(4 BE) ‖ fingerprint(4 BE) × array_len(count)
//! hash(key) = first 8 bytes, little endian, of
//!             BLAKE3("lakko/transparency/reset-filter/key/v1\0" ‖ seed(8 BE) ‖ key(32))
//! ```
//!
//! An empty period has no filter at all (the leaf carries a count of 0 and
//! the hash of zero bytes); [`ResetFilter::build`] refuses an empty set.
//!
//! [ADR-0078]: ../../../docs/adr/0078-servers-cannot-link-accounts.md

use lakko_crypto::hash;

/// Length of one period, in seconds. **Chosen 2026-11-30, not measured.**
pub const RESET_FILTER_PERIOD_SECS: u64 = 60;

/// The most entries one period's filter holds. The service refuses a reset
/// append while a period already holds this many (the discovery reconciler
/// retries it into the next period). **Chosen, not measured:** far above the
/// assumed 19 a minute.
pub const RESET_FILTER_MAX_ENTRIES: u32 = 65_536;

/// Attempts (seeds `0..MAX`) the builder tries before giving up. Each fails
/// with a small probability; the property tests build thousands of sets
/// without needing more than a handful. **Chosen.**
pub const RESET_FILTER_MAX_ATTEMPTS: u64 = 64;

/// Version byte of the filter wire form.
pub const RESET_FILTER_VERSION: u8 = 0x01;

/// Domain of the per-key hash. Frozen.
pub const RESET_FILTER_KEY_DOMAIN: &[u8] = b"lakko/transparency/reset-filter/key/v1\0";

/// Bytes before the fingerprints: version, seed, count.
pub const RESET_FILTER_HEADER_LEN: usize = 1 + 8 + 4;

/// The period a Unix time falls in.
#[must_use]
pub const fn period_at(unix_secs: u64) -> u64 {
    unix_secs / RESET_FILTER_PERIOD_SECS
}

/// The newest period that has ended at `unix_secs`, or `None` in the first
/// minute of 1970.
#[must_use]
pub const fn last_closed_period(unix_secs: u64) -> Option<u64> {
    period_at(unix_secs).checked_sub(1)
}

/// Errors building or decoding a filter. Codes are frozen; the FFI surfaces
/// carry them first in their messages.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum FilterError {
    /// [`ResetFilter::build`] was given no key.
    #[error("a filter needs at least one key")]
    Empty,
    /// More than [`RESET_FILTER_MAX_ENTRIES`] distinct keys.
    #[error("more than {RESET_FILTER_MAX_ENTRIES} keys")]
    TooMany,
    /// No seed below [`RESET_FILTER_MAX_ATTEMPTS`] built the filter.
    #[error("no seed built the filter")]
    BuildFailed,
    /// The wire form is malformed: wrong version, count out of range, or a
    /// length other than the count gives.
    #[error("malformed filter")]
    Malformed,
}

impl FilterError {
    /// The frozen code of this error.
    #[must_use]
    pub const fn code(&self) -> &'static str {
        match self {
            Self::Empty => "empty",
            Self::TooMany => "tooMany",
            Self::BuildFailed => "buildFailed",
            Self::Malformed => "malformedFilter",
        }
    }
}

/// Segment length exponent thresholds: the exponent is 2 below the first
/// entry, `3 + i` from `SEGMENT_THRESHOLDS[i]` on. They are
/// `ceil(3.33^(m - 2.25))` for `m = 3..=11`, the reference implementation's
/// `floor(log(n) / log(3.33) + 2.25)` written as a table so no platform's
/// `log` can change a size. Frozen: the decoder recomputes sizes from it.
const SEGMENT_THRESHOLDS: [u32; 9] = [3, 9, 28, 92, 304, 1010, 3362, 11_193, 37_273];

/// `0.25 * log2(10^6)` in Q16 (the numerator of the reference size factor
/// `0.875 + 0.25 * ln(10^6) / ln(n)`, rewritten with `log2`).
const SIZE_FACTOR_NUMERATOR_Q16: u64 = 326_559;

/// The sizes a filter of `count` entries uses.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct Params {
    segment_length: u32,
    segment_length_mask: u32,
    segment_count_length: u32,
    array_length: u32,
}

/// `log2(n)` in Q16 for `n >= 2`, by repeated squaring (integer only).
fn log2_q16(n: u64) -> u64 {
    let k = u64::from(n.ilog2());
    // y in Q32, in [1, 2).
    let mut y: u128 = (u128::from(n) << 32) >> k;
    let mut result = k << 16;
    for bit in (0..16).rev() {
        y = (y * y) >> 32;
        if y >= (2u128 << 32) {
            y >>= 1;
            result |= 1 << bit;
        }
    }
    result
}

fn params(count: u32) -> Params {
    let exponent = 2 + SEGMENT_THRESHOLDS
        .iter()
        .take_while(|&&t| count >= t)
        .count();
    let segment_length: u32 = 1 << exponent;
    let n = u64::from(count);
    let capacity = if n <= 1 {
        0
    } else {
        let by_log = (n * 875) / 1000 + (n * SIZE_FACTOR_NUMERATOR_Q16).div_ceil(log2_q16(n));
        let floor = (9 * n).div_ceil(8);
        by_log.max(floor)
    };
    let seg = u64::from(segment_length);
    let initial_segments = capacity.div_ceil(seg).saturating_sub(2);
    let segment_count = initial_segments.max(1);
    // Bounded by RESET_FILTER_MAX_ENTRIES: about 80k slots at the maximum.
    let segment_count_length = u32::try_from(segment_count * seg).unwrap_or(u32::MAX);
    let array_length = u32::try_from((segment_count + 2) * seg).unwrap_or(u32::MAX);
    Params {
        segment_length,
        segment_length_mask: segment_length - 1,
        segment_count_length,
        array_length,
    }
}

/// The encoded length of a filter of `count` entries.
#[must_use]
pub fn encoded_len(count: u32) -> usize {
    RESET_FILTER_HEADER_LEN + 4 * params(count).array_length as usize
}

/// The largest encoded filter the decoder accepts.
#[must_use]
pub fn max_encoded_len() -> usize {
    encoded_len(RESET_FILTER_MAX_ENTRIES)
}

fn low32(x: u64) -> u32 {
    u32::try_from(x & u64::from(u32::MAX)).unwrap_or(0)
}

fn key_hash(seed: u64, key: &[u8; 32]) -> u64 {
    let mut input = Vec::with_capacity(RESET_FILTER_KEY_DOMAIN.len() + 8 + 32);
    input.extend_from_slice(RESET_FILTER_KEY_DOMAIN);
    input.extend_from_slice(&seed.to_be_bytes());
    input.extend_from_slice(key);
    let digest = hash::blake3(&input);
    let mut first = [0u8; 8];
    first.copy_from_slice(&digest[..8]);
    u64::from_le_bytes(first)
}

fn fingerprint(h: u64) -> u32 {
    low32(h ^ (h >> 32))
}

/// The three slots of a hash. Each lies in its own segment, so they are
/// always distinct, and each is below `array_length`.
fn positions(h: u64, p: &Params) -> [usize; 3] {
    let h0 = u32::try_from((u128::from(h) * u128::from(p.segment_count_length)) >> 64).unwrap_or(0);
    let mut h1 = h0 + p.segment_length;
    let mut h2 = h1 + p.segment_length;
    h1 ^= low32(h >> 18) & p.segment_length_mask;
    h2 ^= low32(h) & p.segment_length_mask;
    [h0 as usize, h1 as usize, h2 as usize]
}

/// A built or decoded reset filter.
#[derive(Clone, PartialEq, Eq)]
pub struct ResetFilter {
    seed: u64,
    count: u32,
    fingerprints: Vec<u32>,
}

impl core::fmt::Debug for ResetFilter {
    fn fmt(&self, f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
        f.debug_struct("ResetFilter")
            .field("seed", &self.seed)
            .field("count", &self.count)
            .field("slots", &self.fingerprints.len())
            .finish()
    }
}

impl ResetFilter {
    /// Build the filter over `keys` (duplicates are folded). Deterministic:
    /// the same set gives the same bytes, whatever the order of `keys`.
    ///
    /// # Errors
    ///
    /// [`FilterError::Empty`], [`FilterError::TooMany`], or
    /// [`FilterError::BuildFailed`] when no seed below
    /// [`RESET_FILTER_MAX_ATTEMPTS`] works.
    pub fn build(keys: &[[u8; 32]]) -> Result<Self, FilterError> {
        let mut sorted: Vec<[u8; 32]> = keys.to_vec();
        sorted.sort_unstable();
        sorted.dedup();
        if sorted.is_empty() {
            return Err(FilterError::Empty);
        }
        let count = u32::try_from(sorted.len()).map_err(|_| FilterError::TooMany)?;
        if count > RESET_FILTER_MAX_ENTRIES {
            return Err(FilterError::TooMany);
        }
        let p = params(count);
        for seed in 0..RESET_FILTER_MAX_ATTEMPTS {
            if let Some(fingerprints) = try_build(&sorted, seed, &p) {
                return Ok(Self {
                    seed,
                    count,
                    fingerprints,
                });
            }
        }
        Err(FilterError::BuildFailed)
    }

    /// Number of distinct keys the filter was built over.
    #[must_use]
    pub const fn count(&self) -> u32 {
        self.count
    }

    /// Whether `key` may be in the set: always `true` for a member, `true`
    /// with probability 2^-32 for a non-member.
    #[must_use]
    pub fn contains(&self, key: &[u8; 32]) -> bool {
        let sizes = params(self.count);
        let hashed = key_hash(self.seed, key);
        let [s0, s1, s2] = positions(hashed, &sizes);
        match (
            self.fingerprints.get(s0),
            self.fingerprints.get(s1),
            self.fingerprints.get(s2),
        ) {
            (Some(f0), Some(f1), Some(f2)) => fingerprint(hashed) ^ f0 ^ f1 ^ f2 == 0,
            _ => false,
        }
    }

    /// The wire form.
    #[must_use]
    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(RESET_FILTER_HEADER_LEN + 4 * self.fingerprints.len());
        out.push(RESET_FILTER_VERSION);
        out.extend_from_slice(&self.seed.to_be_bytes());
        out.extend_from_slice(&self.count.to_be_bytes());
        for f in &self.fingerprints {
            out.extend_from_slice(&f.to_be_bytes());
        }
        out
    }

    /// Decode a wire form. Bounded: the length is checked against the count
    /// before anything is allocated, and the count against
    /// [`RESET_FILTER_MAX_ENTRIES`].
    ///
    /// # Errors
    ///
    /// [`FilterError::Malformed`].
    pub fn decode(bytes: &[u8]) -> Result<Self, FilterError> {
        if bytes.len() < RESET_FILTER_HEADER_LEN || bytes[0] != RESET_FILTER_VERSION {
            return Err(FilterError::Malformed);
        }
        let mut seed = [0u8; 8];
        seed.copy_from_slice(&bytes[1..9]);
        let mut count = [0u8; 4];
        count.copy_from_slice(&bytes[9..13]);
        let count = u32::from_be_bytes(count);
        if count == 0 || count > RESET_FILTER_MAX_ENTRIES {
            return Err(FilterError::Malformed);
        }
        if bytes.len() != encoded_len(count) {
            return Err(FilterError::Malformed);
        }
        let fingerprints = bytes[RESET_FILTER_HEADER_LEN..]
            .chunks_exact(4)
            .map(|c| u32::from_be_bytes([c[0], c[1], c[2], c[3]]))
            .collect();
        Ok(Self {
            seed: u64::from_be_bytes(seed),
            count,
            fingerprints,
        })
    }
}

/// One construction attempt with `seed`: peel, then assign in reverse.
fn try_build(keys: &[[u8; 32]], seed: u64, p: &Params) -> Option<Vec<u32>> {
    let len = p.array_length as usize;
    let hashes: Vec<u64> = keys.iter().map(|k| key_hash(seed, k)).collect();
    // Two keys with one 64-bit hash cannot be separated by this seed.
    let mut check = hashes.clone();
    check.sort_unstable();
    if check.windows(2).any(|w| w[0] == w[1]) {
        return None;
    }

    let mut count = vec![0u32; len];
    let mut which = vec![0u8; len];
    let mut xored = vec![0u64; len];
    for &h in &hashes {
        for (j, slot) in positions(h, p).into_iter().enumerate() {
            count[slot] += 1;
            which[slot] ^= u8::try_from(j).unwrap_or(0);
            xored[slot] ^= h;
        }
    }

    let mut queue: Vec<usize> = (0..len).filter(|&i| count[i] == 1).collect();
    let mut stack: Vec<(u64, usize)> = Vec::with_capacity(hashes.len());
    while let Some(i) = queue.pop() {
        if count[i] != 1 {
            continue;
        }
        let h = xored[i];
        let found = usize::from(which[i]);
        stack.push((h, found));
        count[i] = 0;
        let pos = positions(h, p);
        for (j, &slot) in pos.iter().enumerate() {
            if j == found {
                continue;
            }
            count[slot] -= 1;
            which[slot] ^= u8::try_from(j).unwrap_or(0);
            xored[slot] ^= h;
            if count[slot] == 1 {
                queue.push(slot);
            }
        }
    }
    if stack.len() != hashes.len() {
        return None;
    }

    let mut fingerprints = vec![0u32; len];
    for &(h, found) in stack.iter().rev() {
        let pos = positions(h, p);
        let mut f = fingerprint(h);
        for (j, &slot) in pos.iter().enumerate() {
            if j != found {
                f ^= fingerprints[slot];
            }
        }
        fingerprints[pos[found]] = f;
    }
    Some(fingerprints)
}

#[cfg(test)]
mod tests {
    use super::*;
    use proptest::prelude::*;

    fn key(i: u32) -> [u8; 32] {
        hash::blake3(&i.to_be_bytes())
    }

    #[test]
    fn log2_q16_matches_known_values() {
        assert_eq!(log2_q16(2), 1 << 16);
        assert_eq!(log2_q16(1024), 10 << 16);
        // log2(3) = 1.58496...; Q16 = 103872.
        assert!(log2_q16(3).abs_diff(103_872) <= 1);
    }

    #[test]
    fn sizes_are_pinned() {
        // Pinned so a change to the sizing breaks the build, not the clients.
        let expect = [
            (1u32, 12u32),
            (2, 12),
            (3, 24),
            (19, 48),
            (100, 192),
            (1000, 1408),
            (65_536, 77_824),
        ];
        for (n, slots) in expect {
            assert_eq!(params(n).array_length, slots, "n = {n}");
            assert_eq!(encoded_len(n), 13 + 4 * slots as usize);
        }
        assert_eq!(max_encoded_len(), 13 + 4 * 77_824);
    }

    #[test]
    fn positions_stay_in_bounds_and_distinct() {
        for n in [
            1u32, 2, 3, 9, 28, 92, 304, 1010, 3362, 11_193, 37_273, 65_536,
        ] {
            let p = params(n);
            for i in 0..2000u64 {
                let h = key_hash(i, &key(n));
                let pos = positions(h.wrapping_mul(i + 1), &p);
                for slot in pos {
                    assert!(slot < p.array_length as usize);
                }
                assert!(pos[0] != pos[1] && pos[1] != pos[2] && pos[0] != pos[2]);
            }
        }
    }

    #[test]
    fn build_refuses_empty_and_too_many() {
        assert_eq!(ResetFilter::build(&[]), Err(FilterError::Empty));
        let many: Vec<[u8; 32]> = (0..=RESET_FILTER_MAX_ENTRIES).map(key).collect();
        assert_eq!(ResetFilter::build(&many), Err(FilterError::TooMany));
    }

    #[test]
    fn the_largest_filter_builds_and_round_trips() {
        let keys: Vec<[u8; 32]> = (0..RESET_FILTER_MAX_ENTRIES).map(key).collect();
        let f = ResetFilter::build(&keys).unwrap();
        assert!(keys.iter().all(|k| f.contains(k)));
        let bytes = f.encode();
        assert_eq!(bytes.len(), max_encoded_len());
        assert_eq!(ResetFilter::decode(&bytes).unwrap(), f);
    }

    #[test]
    fn few_attempts_suffice() {
        // Every set size from 1 to 700, and the larger sizes the period
        // boundaries change at: the seed a filter needed stays far below
        // RESET_FILTER_MAX_ATTEMPTS.
        let mut worst = 0;
        let sizes = (1..=700u32).chain([1010, 3362, 11_193, 37_273]);
        for n in sizes {
            let keys: Vec<[u8; 32]> = (0..n).map(|i| key(i + n * 1000)).collect();
            worst = worst.max(ResetFilter::build(&keys).unwrap().seed);
        }
        assert!(worst < 8, "worst seed {worst}");
    }

    #[test]
    fn false_positives_are_rare() {
        // 2^-32 per test: over 200k non-members none is expected (expected
        // count 5 * 10^-5); a fingerprint bug would show up as thousands.
        let keys: Vec<[u8; 32]> = (0..1000).map(key).collect();
        let f = ResetFilter::build(&keys).unwrap();
        let hits = (1_000_000..1_200_000)
            .filter(|&i| f.contains(&key(i)))
            .count();
        assert!(hits <= 1, "{hits} false positives");
    }

    #[test]
    fn decode_refuses_every_malformed_shape() {
        let f = ResetFilter::build(&[key(1), key(2), key(3)]).unwrap();
        let good = f.encode();
        assert!(ResetFilter::decode(&good).is_ok());
        // Version, every truncation, one byte too many.
        let mut bad = good.clone();
        bad[0] = 2;
        assert_eq!(ResetFilter::decode(&bad), Err(FilterError::Malformed));
        for cut in 0..good.len() {
            assert_eq!(
                ResetFilter::decode(&good[..cut]),
                Err(FilterError::Malformed)
            );
        }
        let mut long = good.clone();
        long.push(0);
        assert_eq!(ResetFilter::decode(&long), Err(FilterError::Malformed));
        // A count of 0 or above the bound.
        for count in [0u32, RESET_FILTER_MAX_ENTRIES + 1, u32::MAX] {
            let mut c = good.clone();
            c[9..13].copy_from_slice(&count.to_be_bytes());
            assert_eq!(ResetFilter::decode(&c), Err(FilterError::Malformed));
        }
        // A count that does not match the length.
        let mut c = good;
        c[9..13].copy_from_slice(&100u32.to_be_bytes());
        assert_eq!(ResetFilter::decode(&c), Err(FilterError::Malformed));
    }

    #[test]
    fn periods() {
        assert_eq!(period_at(0), 0);
        assert_eq!(period_at(59), 0);
        assert_eq!(period_at(60), 1);
        assert_eq!(last_closed_period(59), None);
        assert_eq!(last_closed_period(60), Some(0));
        assert_eq!(last_closed_period(125), Some(1));
    }

    proptest! {
        #![proptest_config(ProptestConfig::with_cases(256))]

        /// No false negatives, deterministic whatever the input order,
        /// duplicates folded, and the wire form round-trips.
        #[test]
        fn members_always_hit_and_build_is_deterministic(
            raw in proptest::collection::vec(any::<[u8; 32]>(), 1..400),
        ) {
            let f = ResetFilter::build(&raw).unwrap();
            for k in &raw {
                prop_assert!(f.contains(k));
            }
            let mut reversed = raw.clone();
            reversed.reverse();
            reversed.extend_from_slice(&raw);
            let g = ResetFilter::build(&reversed).unwrap();
            prop_assert_eq!(&f, &g);
            let bytes = f.encode();
            prop_assert_eq!(ResetFilter::decode(&bytes).unwrap(), f);
        }

        /// Arbitrary bytes never panic the decoder, and whatever decodes
        /// re-encodes to the same bytes.
        #[test]
        fn decode_is_total(bytes in proptest::collection::vec(any::<u8>(), 0..256)) {
            if let Ok(f) = ResetFilter::decode(&bytes) {
                prop_assert_eq!(f.encode(), bytes);
            }
        }
    }
}
