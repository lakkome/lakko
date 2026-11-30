-- SPDX-License-Identifier: AGPL-3.0-or-later
-- SPDX-FileCopyrightText: 2026 Lakko Contributors

-- ADR-0078 section 7 (as built 2026-11-30): the per-period reset filter.
--
-- One row per closed 60-second period, for EVERY period (an empty one
-- included), each the sidecar of one reset-filter leaf of the KT log.
-- `idx` shares the 0-based index sequence with `log_entries` and
-- `log_announcements` (the boot replay merges the three tables by `idx`);
-- APPEND-ONLY like them. The Merkle leaf is
-- `lakko_transparency::ResetFilterLeaf::canonical_bytes` over
-- `(period, reset_count, filter_hash, chain)`; the filter bytes are kept
-- beside it to serve (NULL for an empty period). Periods are consecutive and
-- each `chain` follows from the previous row's; the replay refuses a table
-- where they do not.
--
-- Nothing here names an account: a filter holds 32-bit fingerprints of the
-- `username_hash` of the resets of its period.
CREATE TABLE IF NOT EXISTS log_reset_filters (
    idx          BIGINT UNSIGNED NOT NULL PRIMARY KEY,
    period       BIGINT UNSIGNED NOT NULL,
    reset_count  INT UNSIGNED    NOT NULL,
    filter_hash  BINARY(32)      NOT NULL,
    chain        BINARY(32)      NOT NULL,
    -- At most `lakko_transparency::reset_filter::max_encoded_len()` bytes
    -- (about 311 KB at 65 536 entries).
    filter       MEDIUMBLOB      NULL,
    created_at   TIMESTAMP(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uq_reset_filter_period (period)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci;
