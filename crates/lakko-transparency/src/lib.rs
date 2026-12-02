// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! Key-transparency log skeleton for Lakko.
//!
//! Implements a CONIKS-flavored append-only Merkle log with:
//!
//! - [`merkle`] — RFC 6962-style binary Merkle tree with BLAKE3 and
//!   leaf/node domain separation
//! - [`log::LogEntry`] — `(username_hash, identity_pubkey, version)` binding
//! - [`log::SignedRoot`] — Ed25519-signed root the operator publishes
//! - [`log::InclusionProof`] — audit-path proof for a single entry
//! - [`reset_seals`] — the seal-announcement leaf (ADR-0101 section 10)
//!   and the check that the served announcement precedes the reset leaf
//! - [`reset_filter`] / [`reset_filter_batch`] — the per-period filter of
//!   resets every client downloads alike, its leaf and chain in the log, and
//!   the client-side verification against the witnessed root (ADR-0078
//!   section 7)
//! - [`log::InMemoryLog`] — in-memory append-only log for tests / Phase-0.5
//!   skeleton; production storage lands in Phase 2 when wired into
//!   `services/discovery`
//!
//! See `docs/adr/0001-mls-only.md` ("Identity") for how identities bind to
//! KT-log entries, and `docs/ROADMAP.md` Phase 2 for the rotation flow
//! (supersession proof + 30-day bridge for old invite links).

#![forbid(unsafe_code)]

pub mod account;
pub mod conversation_link;
pub mod error;
pub mod leaf_auth;
pub mod log;
pub mod merkle;
pub mod reset_filter;
pub mod reset_filter_batch;
pub mod reset_seals;
pub mod supersession;
pub mod witness;

pub use account::{account_username_hash, ACCOUNT_KEY_DOMAIN};
pub use conversation_link::{
    own_conversation_key, verify_conversation_link, ConversationLink, CONVERSATION_LINK_LEN,
};
pub use error::{Error, Result};
pub use leaf_auth::{sign_leaf_genesis, verify_leaf_genesis};
pub use log::{
    check_no_rollback, verify_consistency as verify_root_consistency, verify_inclusion,
    InMemoryLog, InclusionProof, LogEntry, SignedRoot,
};
pub use merkle::{consistency_proof, verify_consistency, MerkleLevels, TreeHash};
pub use reset_filter::{
    last_closed_period, period_at, FilterError, ResetFilter, RESET_FILTER_MAX_ENTRIES,
    RESET_FILTER_PERIOD_SECS,
};
pub use reset_filter_batch::{
    catch_up, filter_hash, head_is_fresh, next_chain, verify_reset_filter_batch, BatchEntry,
    CatchUp, ChainHead, ResetFilterBatch, ResetFilterError, ResetFilterLeaf, VerifiedResetFilters,
    WitnessPolicy, RESET_FILTER_LEAF_LEN, RESET_FILTER_MAX_ABSENCE_PERIODS,
    RESET_FILTER_MAX_BATCH_FILTER_BYTES, RESET_FILTER_MAX_BATCH_PERIODS,
    RESET_FILTER_MAX_HEAD_LAG_PERIODS,
};
pub use reset_seals::{
    verify_announcement_before_reset, AnnouncementLeaf, ANNOUNCEMENT_LEAF_DOMAIN,
    ANNOUNCEMENT_LEAF_LEN,
};
pub use supersession::{
    verify_supersession, verify_supersession_chain, PinnedIdentity, RotatedIdentity,
    RotationEvidence, SupersessionProof, MAX_VALIDITY_SECS, SUPERSESSION_PROOF_LEN,
};
pub use witness::{
    sign_witness_cosig, verify_witness_cosig, verify_witness_quorum, LogId, WITNESS_COSIG_LEN,
};
