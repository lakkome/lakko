-- SPDX-License-Identifier: AGPL-3.0-or-later
-- SPDX-FileCopyrightText: 2026 Lakko Contributors

-- ADR-0078 section 7 (as built 2026-11-30): the reset filter covers the KT
-- leaves flagged `is_reset`. The hot-path append carries the flag; when that
-- append fails (a transient error, or the transparency service's `503` while
-- the open filter period is full) the S2.5 reconciler re-appends the key and
-- used to pass `is_reset = false`, so such a reset reached no filter.
--
-- `log_is_reset` is the flag the current key's leaf must carry: set with every
-- key change (an attested change not proven by the previous key), unchanged by
-- an upload that keeps the key, false on a first publish. The reconciler sends
-- it. Not account data beyond what `key_reset_attest` already implies.
ALTER TABLE identity_bundles
    ADD COLUMN log_is_reset BOOLEAN NOT NULL DEFAULT FALSE;
