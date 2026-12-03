<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- SPDX-FileCopyrightText: 2026 Lakko Contributors -->
<!-- GENERATED SPEC (codespeak) for crates/lakko-ui-rules/src/media_cache.rs — behavioral contract, reviewer-facing. Keep in lock-step with the module; the spec-drift gate fails CI if media_cache.rs changes and this file does not. -->

# `media_cache` — the media cache's limit, eviction, keep report and usage rows (spec)

**Module:** `crates/lakko-ui-rules/src/media_cache.rs`
**One line:** Which cached files to remove at a limit, which to report to the server as still opened, and how the Storage page groups and orders sizes.

## Why this module exists

UX `docs/ux/storage.md` (2026-12-03) gives every client a persistent media cache with a person-chosen limit. Which files go, which are reported in the ADR-0065 keep batch, and how the Storage page reads must be the same on every client, so the rules live here once.

## Public contract

- Constants: `GB` = 1,000,000,000 (decimal); `KEEP_REPORT_INTERVAL_MS` = 30 days (chosen; same cadence as the keep tick); `KEEP_REPORT_BATCH` = 256 (the storage service's keep bound); `CHATS_SHOWN` = 10.
- `CacheLimit::{Mb500, Gb1, Gb2, Gb5, Gb10, NoLimit}`, `ALL` in picker order, `bytes()` (`None` for no limit), `to_wire` / `from_wire` (one byte 1..=6; anything else `None`). `default_cache_limit(form)`: 2 GB on a phone or tablet, 5 GB on a computer.
- `cache_evictions(entries, limit_bytes) -> Vec<usize>`: nothing when the limit is `None` or the total is within it; otherwise the entries not in use, ordered (not saved before saved, then oldest `last_opened_ms`, equal keys in input order), removed in that order until the total is within the limit. Clear cache is `Some(0)`.
- `keep_report_due(candidates, now_ms, max_ids) -> Vec<usize>`: a candidate is due when `last_opened_ms > server_seen_ms` and `now_ms - server_seen_ms >= KEEP_REPORT_INTERVAL_MS` (saturating); due ones ordered by oldest `server_seen_ms`, at most `max_ids`.
- `UsageKind::{Photos, Videos, VoiceAndVideoMessages, Files, Gifs, ChatHistory, Other}` in the page's order. `usage_kind_of(kind, thumbnail_of)`: a file by its kind; a thumbnail by the kind it stands for, Photos when not known. `usage_rows(sizes)`: summed per kind (saturating), page order, zero rows left out. `chats_by_size(sizes)`: indices with something cached, largest first, ties in input order.

## Invariants upheld

- An entry in use is never removed; a Saved message's file is removed only once no other removable file is left; no more is removed than needed (the last removal was required) (proptest).
- After eviction the total is within the limit, or within what the in-use files hold if they alone exceed it.
- A file is reported only if it was opened from the cache after the server last saw it, and at most once per interval; a file nobody opens is never reported, so ADR-0065's year-long rule keeps its meaning.

## Failure modes

None. Total, saturating arithmetic, no panic.

## What this module does NOT do

It does not hold the cache index, delete files, send keeps or format sizes. It does not decide the removal hooks (delete for everyone, a conversation left, Forget device); the client removes those files directly.

## Attacker exposure

None: device-local state only.

## References

UX `docs/ux/storage.md` 5.2, 5.4, 6, section 8 "Media cache", section 11-12; ADR-0064 amendment 2026-12-03 items 4-5; ADR-0065 section 3 and its dated note of 2026-12-03. Tests: `media_cache::tests`.
