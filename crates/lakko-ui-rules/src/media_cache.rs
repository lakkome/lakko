// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! The media cache (UX `docs/ux/storage.md` sections 5.2, 5.4 and 6).
//!
//! Every client keeps downloaded and sent files in one cache with a size
//! limit the person chooses. Four rules, written once:
//!
//! - **The limit** ([`CacheLimit`]): the choices and the default per kind of
//!   device.
//! - **Eviction** ([`cache_evictions`]): when the cache holds more than the
//!   limit, which files go. The file opened longest ago first; a file of a
//!   Saved message only after every other file; a file on screen never.
//! - **The keep report** ([`keep_report_due`], [ADR-0065] dated note of
//!   2026-12-03): which files to name in the next `POST /blob/keep` batch,
//!   because a file shown from the cache never reaches the server.
//! - **The usage rows** ([`usage_kind_of`], [`usage_rows`],
//!   [`chats_by_size`]): how sizes are grouped, ordered and left out on the
//!   Storage page.
//!
//! Sizes are decimal bytes, as in [`crate::auto_download`].
//!
//! [ADR-0065]: ../../../docs/adr/0065-attachment-lifetime-and-access.md

use crate::auto_download::{DeviceForm, MediaFileKind, MB};

/// One gigabyte, decimal.
pub const GB: u64 = 1_000 * MB;

/// A file opened from the cache is reported to the server at most this
/// often (UX 5.4). Chosen, not measured; the same 30 days as the existing
/// keep tick (ADR-0065 section 3).
pub const KEEP_REPORT_INTERVAL_MS: u64 = 30 * 24 * 60 * 60 * 1000;

/// Blob ids one `POST /blob/keep` takes (the storage service's bound).
pub const KEEP_REPORT_BATCH: usize = 256;

/// Conversations the Storage page lists before "Show all" (UX 6.2).
pub const CHATS_SHOWN: usize = 10;

/// A "Maximum cache size" choice (UX 6.2).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum CacheLimit {
    /// 500 MB.
    Mb500,
    /// 1 GB.
    Gb1,
    /// 2 GB.
    Gb2,
    /// 5 GB.
    Gb5,
    /// 10 GB.
    Gb10,
    /// No limit.
    NoLimit,
}

impl CacheLimit {
    /// The choices, in the order the picker lists them.
    pub const ALL: [Self; 6] = [
        Self::Mb500,
        Self::Gb1,
        Self::Gb2,
        Self::Gb5,
        Self::Gb10,
        Self::NoLimit,
    ];

    /// The limit in bytes; `None` for no limit.
    #[must_use]
    pub const fn bytes(self) -> Option<u64> {
        match self {
            Self::Mb500 => Some(500 * MB),
            Self::Gb1 => Some(GB),
            Self::Gb2 => Some(2 * GB),
            Self::Gb5 => Some(5 * GB),
            Self::Gb10 => Some(10 * GB),
            Self::NoLimit => None,
        }
    }

    /// The stored form: one byte, `1..=6` in [`Self::ALL`] order.
    #[must_use]
    pub const fn to_wire(self) -> u8 {
        match self {
            Self::Mb500 => 1,
            Self::Gb1 => 2,
            Self::Gb2 => 3,
            Self::Gb5 => 4,
            Self::Gb10 => 5,
            Self::NoLimit => 6,
        }
    }

    /// Read a stored byte; anything else is `None` (the client then uses
    /// [`default_cache_limit`]).
    #[must_use]
    pub const fn from_wire(byte: u8) -> Option<Self> {
        match byte {
            1 => Some(Self::Mb500),
            2 => Some(Self::Gb1),
            3 => Some(Self::Gb2),
            4 => Some(Self::Gb5),
            5 => Some(Self::Gb10),
            6 => Some(Self::NoLimit),
            _ => None,
        }
    }
}

/// The default limit: 2 GB on phones and tablets, 5 GB in the desktop app
/// and a browser on a computer (the maintainer's, UX section 12).
#[must_use]
pub const fn default_cache_limit(form: DeviceForm) -> CacheLimit {
    match form {
        DeviceForm::Phone => CacheLimit::Gb2,
        DeviceForm::Computer => CacheLimit::Gb5,
    }
}

/// One file in the cache, as eviction sees it.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CacheEntry {
    /// Bytes it takes.
    pub size_bytes: u64,
    /// When it was last opened (shown, played, opened in the viewer or with
    /// Save), unix milliseconds.
    pub last_opened_ms: u64,
    /// It belongs to one of the person's Saved messages.
    pub saved: bool,
    /// It is on screen or playing now.
    pub in_use: bool,
}

/// The indices of `entries` to remove so the cache holds no more than
/// `limit_bytes` (`None`: no limit, nothing goes), in the order to remove
/// them. Files not in use go first, oldest opened first, files of Saved
/// messages after every other; equal times keep their input order. When the
/// files in use alone exceed the limit, every other file goes and the cache
/// stays above it.
///
/// "Clear cache" is `cache_evictions(entries, Some(0))`.
#[must_use]
pub fn cache_evictions(entries: &[CacheEntry], limit_bytes: Option<u64>) -> Vec<usize> {
    let Some(limit) = limit_bytes else {
        return Vec::new();
    };
    let mut held: u64 = entries
        .iter()
        .fold(0u64, |sum, e| sum.saturating_add(e.size_bytes));
    if held <= limit {
        return Vec::new();
    }
    let mut order: Vec<usize> = (0..entries.len()).filter(|&i| !entries[i].in_use).collect();
    order.sort_by_key(|&i| (entries[i].saved, entries[i].last_opened_ms));
    let mut out = Vec::new();
    for i in order {
        if held <= limit {
            break;
        }
        held = held.saturating_sub(entries[i].size_bytes);
        out.push(i);
    }
    out
}

/// One cached file, as the keep report sees it.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct KeepCandidate {
    /// When it was last opened from the cache, unix milliseconds; `0` when
    /// never.
    pub last_opened_ms: u64,
    /// When the server last saw an access to it: the download, the upload,
    /// or the last keep that named it, unix milliseconds.
    pub server_seen_ms: u64,
}

/// The indices of `candidates` to name in the next keep batch, oldest
/// server access first (equal times keep their input order), at most
/// `max_ids` (clients pass [`KEEP_REPORT_BATCH`]).
///
/// A file is due when it was opened from the cache after the server last saw
/// it and at least [`KEEP_REPORT_INTERVAL_MS`] has passed since then. So a
/// file is reported at most once per interval, and a file nobody opens is
/// never reported: the server's year-long rule (ADR-0065 section 2) still
/// means "nobody opened it". After the batch is sent the client sets each
/// named file's `server_seen_ms` to now.
#[must_use]
pub fn keep_report_due(candidates: &[KeepCandidate], now_ms: u64, max_ids: usize) -> Vec<usize> {
    let mut due: Vec<usize> = (0..candidates.len())
        .filter(|&i| {
            let c = candidates[i];
            c.last_opened_ms > c.server_seen_ms
                && now_ms.saturating_sub(c.server_seen_ms) >= KEEP_REPORT_INTERVAL_MS
        })
        .collect();
    due.sort_by_key(|&i| candidates[i].server_seen_ms);
    due.truncate(max_ids);
    due
}

/// A row of the Storage page's usage card, in the page's order (UX 6.2).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub enum UsageKind {
    /// Photos.
    Photos,
    /// Videos.
    Videos,
    /// Voice and video messages.
    VoiceAndVideoMessages,
    /// Files.
    Files,
    /// GIFs.
    Gifs,
    /// The messages kept on this device.
    ChatHistory,
    /// Profile, group and channel photos and saved translations.
    Other,
}

impl UsageKind {
    /// Every row, in the page's order.
    pub const ALL: [Self; 7] = [
        Self::Photos,
        Self::Videos,
        Self::VoiceAndVideoMessages,
        Self::Files,
        Self::Gifs,
        Self::ChatHistory,
        Self::Other,
    ];
}

/// The usage row a cached file counts under. A thumbnail counts under the
/// kind of the file it stands for (`thumbnail_of`); one whose file kind is
/// not known, or is itself a thumbnail, counts under Photos.
#[must_use]
pub const fn usage_kind_of(kind: MediaFileKind, thumbnail_of: Option<MediaFileKind>) -> UsageKind {
    match kind {
        MediaFileKind::Photo => UsageKind::Photos,
        MediaFileKind::Video => UsageKind::Videos,
        MediaFileKind::VoiceOrVideoMessage => UsageKind::VoiceAndVideoMessages,
        MediaFileKind::File => UsageKind::Files,
        MediaFileKind::Gif => UsageKind::Gifs,
        MediaFileKind::Thumbnail => match thumbnail_of {
            Some(MediaFileKind::Video) => UsageKind::Videos,
            Some(MediaFileKind::VoiceOrVideoMessage) => UsageKind::VoiceAndVideoMessages,
            Some(MediaFileKind::File) => UsageKind::Files,
            Some(MediaFileKind::Gif) => UsageKind::Gifs,
            Some(MediaFileKind::Photo | MediaFileKind::Thumbnail) | None => UsageKind::Photos,
        },
    }
}

/// The usage rows to show: `sizes` summed per kind (a kind may appear more
/// than once), in the page's order, a kind with nothing in it left out
/// (UX 6.2, 6.5).
#[must_use]
pub fn usage_rows(sizes: &[(UsageKind, u64)]) -> Vec<(UsageKind, u64)> {
    UsageKind::ALL
        .into_iter()
        .filter_map(|kind| {
            let total = sizes
                .iter()
                .filter(|(k, _)| *k == kind)
                .fold(0u64, |sum, (_, b)| sum.saturating_add(*b));
            (total > 0).then_some((kind, total))
        })
        .collect()
}

/// The Chats card: indices of `sizes` (one per conversation, its cached
/// bytes) with something cached, largest first (equal sizes keep their
/// input order). The page shows the first [`CHATS_SHOWN`], then "Show all".
#[must_use]
pub fn chats_by_size(sizes: &[u64]) -> Vec<usize> {
    let mut out: Vec<usize> = (0..sizes.len()).filter(|&i| sizes[i] > 0).collect();
    out.sort_by(|&a, &b| sizes[b].cmp(&sizes[a]));
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use proptest::prelude::*;

    const fn entry(size_bytes: u64, last_opened_ms: u64) -> CacheEntry {
        CacheEntry {
            size_bytes,
            last_opened_ms,
            saved: false,
            in_use: false,
        }
    }

    #[test]
    fn limits_and_defaults_are_the_spec_numbers() {
        assert_eq!(CacheLimit::Mb500.bytes(), Some(500_000_000));
        assert_eq!(CacheLimit::Gb10.bytes(), Some(10_000_000_000));
        assert_eq!(CacheLimit::NoLimit.bytes(), None);
        assert_eq!(default_cache_limit(DeviceForm::Phone), CacheLimit::Gb2);
        assert_eq!(default_cache_limit(DeviceForm::Computer), CacheLimit::Gb5);
        for l in CacheLimit::ALL {
            assert_eq!(CacheLimit::from_wire(l.to_wire()), Some(l));
        }
        assert_eq!(CacheLimit::from_wire(0), None);
        assert_eq!(CacheLimit::from_wire(7), None);
    }

    #[test]
    fn the_oldest_opened_go_first_and_saved_last() {
        let mut e = vec![entry(10, 5), entry(10, 1), entry(10, 3), entry(10, 0)];
        e[3].saved = true;
        // 40 held, limit 15: remove until at most 15.
        assert_eq!(cache_evictions(&e, Some(15)), vec![1, 2, 0]);
        assert_eq!(cache_evictions(&e, Some(0)), vec![1, 2, 0, 3]);
        assert!(cache_evictions(&e, Some(40)).is_empty());
        assert!(cache_evictions(&e, None).is_empty());
    }

    #[test]
    fn a_file_on_screen_is_never_removed() {
        let mut e = vec![entry(100, 0), entry(10, 1)];
        e[0].in_use = true;
        assert_eq!(cache_evictions(&e, Some(5)), vec![1]);
    }

    #[test]
    fn a_file_is_reported_once_per_interval_and_only_if_opened() {
        let day = 24 * 60 * 60 * 1000;
        let now = 100 * day;
        let c = [
            // Opened from the cache after its download 40 days ago: due.
            KeepCandidate {
                last_opened_ms: now - day,
                server_seen_ms: now - 40 * day,
            },
            // Opened, but reported 10 days ago: not yet.
            KeepCandidate {
                last_opened_ms: now - day,
                server_seen_ms: now - 10 * day,
            },
            // Not opened since the server saw it: never.
            KeepCandidate {
                last_opened_ms: now - 50 * day,
                server_seen_ms: now - 45 * day,
            },
            // Older server access, also due: first.
            KeepCandidate {
                last_opened_ms: now,
                server_seen_ms: now - 60 * day,
            },
        ];
        assert_eq!(keep_report_due(&c, now, KEEP_REPORT_BATCH), vec![3, 0]);
        assert_eq!(keep_report_due(&c, now, 1), vec![3]);
        // A clock that went back reports nothing.
        assert!(keep_report_due(&c, 0, KEEP_REPORT_BATCH).is_empty());
    }

    #[test]
    fn usage_rows_group_order_and_leave_out_empty_kinds() {
        assert_eq!(
            usage_kind_of(MediaFileKind::Thumbnail, Some(MediaFileKind::Video)),
            UsageKind::Videos
        );
        assert_eq!(
            usage_kind_of(MediaFileKind::Thumbnail, None),
            UsageKind::Photos
        );
        let rows = usage_rows(&[
            (UsageKind::Other, 5),
            (UsageKind::Photos, 1),
            (UsageKind::ChatHistory, 2),
            (UsageKind::Photos, 3),
            (UsageKind::Gifs, 0),
        ]);
        assert_eq!(
            rows,
            vec![
                (UsageKind::Photos, 4),
                (UsageKind::ChatHistory, 2),
                (UsageKind::Other, 5)
            ]
        );
        assert_eq!(chats_by_size(&[0, 5, 9, 5, 0]), vec![2, 1, 3]);
    }

    proptest! {
        #[test]
        fn eviction_reaches_the_limit_without_touching_what_must_stay(
            raw in proptest::collection::vec((0u64..1_000, 0u64..100, any::<bool>(), any::<bool>()), 0..200),
            limit in proptest::option::of(0u64..50_000),
        ) {
            let e: Vec<CacheEntry> = raw.iter()
                .map(|&(size_bytes, last_opened_ms, saved, in_use)| CacheEntry { size_bytes, last_opened_ms, saved, in_use })
                .collect();
            let out = cache_evictions(&e, limit);
            let mut seen = std::collections::BTreeSet::new();
            for &i in &out {
                prop_assert!(i < e.len() && seen.insert(i));
                prop_assert!(!e[i].in_use);
            }
            let total: u64 = e.iter().map(|x| x.size_bytes).sum();
            let removed: u64 = out.iter().map(|&i| e[i].size_bytes).sum();
            let in_use: u64 = e.iter().filter(|x| x.in_use).map(|x| x.size_bytes).sum();
            match limit {
                None => prop_assert!(out.is_empty()),
                Some(l) => {
                    if total <= l { prop_assert!(out.is_empty()); }
                    // At or under the limit, or everything removable is gone.
                    prop_assert!(total - removed <= l.max(in_use));
                    // A Saved file goes only once no other removable file is left.
                    if let Some(first_saved) = out.iter().position(|&i| e[i].saved) {
                        let unsaved_left = (0..e.len())
                            .filter(|i| !e[*i].in_use && !e[*i].saved && !seen.contains(i))
                            .count();
                        prop_assert_eq!(unsaved_left, 0);
                        prop_assert!(out[first_saved..].iter().all(|&i| e[i].saved));
                    }
                    // Nothing more than needed: without the last removal the
                    // cache would still be over the limit.
                    if let Some(&last) = out.last() {
                        prop_assert!(total - removed + e[last].size_bytes > l);
                    }
                }
            }
        }

        #[test]
        fn a_reported_file_is_not_due_again_within_the_interval(
            raw in proptest::collection::vec((any::<u64>(), any::<u64>()), 0..100),
            now in any::<u64>(),
        ) {
            let c: Vec<KeepCandidate> = raw.iter()
                .map(|&(last_opened_ms, server_seen_ms)| KeepCandidate { last_opened_ms, server_seen_ms })
                .collect();
            for i in keep_report_due(&c, now, KEEP_REPORT_BATCH) {
                prop_assert!(c[i].last_opened_ms > c[i].server_seen_ms);
                prop_assert!(now - c[i].server_seen_ms >= KEEP_REPORT_INTERVAL_MS);
                // Marked as seen now, it is not due for another interval.
                let after = KeepCandidate { last_opened_ms: now, server_seen_ms: now };
                prop_assert!(keep_report_due(&[after], now.saturating_add(KEEP_REPORT_INTERVAL_MS - 1), 1).is_empty());
            }
        }
    }
}
