// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! Fuzz target — the reset-filter batch and filter decoders (ADR-0078
//! section 7, as built 2026-11-30).
//!
//! A batch is served by the transparency service (and any cache in front of
//! it), so every byte is chosen by whoever answers the request, and every
//! client decodes it before any signature is checked. The target drives the
//! filter decoder directly, the batch decoder, and the whole verification
//! under a fixed operator key (the fuzzer cannot forge the root signature,
//! so it exercises the bounds, slicing and refusals). Anything that decodes
//! must re-encode to the same bytes, and a decoded filter answers
//! membership without panicking.

#![no_main]

use libfuzzer_sys::fuzz_target;

use lakko_crypto::signing::SigningKey;
use lakko_transparency::{
    verify_reset_filter_batch, ChainHead, ResetFilter, ResetFilterBatch,
};

fuzz_target!(|data: &[u8]| {
    if let Ok(filter) = ResetFilter::decode(data) {
        assert_eq!(filter.encode(), data);
        let _ = filter.contains(&[0u8; 32]);
    }
    if let Ok(batch) = ResetFilterBatch::decode(data) {
        assert_eq!(batch.encode(), data);
    }
    let operator = SigningKey::from_seed(&[7u8; 32]).verifying_key();
    let held = ChainHead {
        period: 30_000_000,
        chain: [1u8; 32],
    };
    assert!(verify_reset_filter_batch(data, None, &operator, None, 1_800_000_000).is_err());
    assert!(verify_reset_filter_batch(data, Some(held), &operator, None, 1_800_000_000).is_err());
});
