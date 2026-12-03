// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! What this device keeps — UniFFI surface (UX `docs/ux/storage.md`).
//!
//! Mirror of `lakko-ffi-wasm/src/storage_rules.rs` over
//! [`lakko_ui_rules::auto_download`] and [`lakko_ui_rules::media_cache`]:
//! which files load by themselves, the media cache's limit, eviction and keep
//! report, and the Storage page's usage rows. The history rules (which rows
//! a device lets go, which saved step to read, how a conversation is laid
//! out) are in [`crate::vault`]. Nothing here touches a store or the
//! network.

use lakko_ui_rules::auto_download as ad;
use lakko_ui_rules::media_cache as mc;

fn as_u32(value: usize) -> u32 {
    u32::try_from(value).unwrap_or(u32::MAX)
}

/// What kind of file a bubble shows.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum MediaFileKind {
    /// A photo, or a photo of an album.
    Photo,
    /// A video.
    Video,
    /// A voice message or a round video message.
    VoiceOrVideoMessage,
    /// Anything shown as a file chip.
    File,
    /// A GIF.
    Gif,
    /// A thumbnail; always loads.
    Thumbnail,
}

impl From<MediaFileKind> for ad::MediaFileKind {
    fn from(k: MediaFileKind) -> Self {
        match k {
            MediaFileKind::Photo => Self::Photo,
            MediaFileKind::Video => Self::Video,
            MediaFileKind::VoiceOrVideoMessage => Self::VoiceOrVideoMessage,
            MediaFileKind::File => Self::File,
            MediaFileKind::Gif => Self::Gif,
            MediaFileKind::Thumbnail => Self::Thumbnail,
        }
    }
}

impl From<ad::MediaFileKind> for MediaFileKind {
    fn from(k: ad::MediaFileKind) -> Self {
        match k {
            ad::MediaFileKind::Photo => Self::Photo,
            ad::MediaFileKind::Video => Self::Video,
            ad::MediaFileKind::VoiceOrVideoMessage => Self::VoiceOrVideoMessage,
            ad::MediaFileKind::File => Self::File,
            ad::MediaFileKind::Gif => Self::Gif,
            ad::MediaFileKind::Thumbnail => Self::Thumbnail,
        }
    }
}

/// Which automatic-download page applies.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum DownloadNetwork {
    /// On Wi-Fi (not metered).
    Wifi,
    /// On mobile data (cellular, a hotspot, any metered network).
    Mobile,
    /// When roaming (only where the platform reports it).
    Roaming,
}

impl From<DownloadNetwork> for ad::Network {
    fn from(n: DownloadNetwork) -> Self {
        match n {
            DownloadNetwork::Wifi => Self::Wifi,
            DownloadNetwork::Mobile => Self::Mobile,
            DownloadNetwork::Roaming => Self::Roaming,
        }
    }
}

impl From<ad::Network> for DownloadNetwork {
    fn from(n: ad::Network) -> Self {
        match n {
            ad::Network::Wifi => Self::Wifi,
            ad::Network::Mobile => Self::Mobile,
            ad::Network::Roaming => Self::Roaming,
        }
    }
}

/// The network as the rule sees it.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct DownloadNetworkState {
    /// Which page applies.
    pub network: DownloadNetwork,
    /// The system is saving data: only thumbnails load.
    pub low_data: bool,
}

impl From<DownloadNetworkState> for ad::NetworkState {
    fn from(s: DownloadNetworkState) -> Self {
        Self {
            network: s.network.into(),
            low_data: s.low_data,
        }
    }
}

/// What the platform reported about the link.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum LinkSignal {
    /// Not metered (Wi-Fi, a cable).
    Unmetered,
    /// Metered or expensive.
    Metered,
    /// Cellular.
    Cellular,
    /// Cellular while roaming.
    Roaming,
    /// The platform does not say.
    Unknown,
}

impl From<LinkSignal> for ad::LinkSignal {
    fn from(l: LinkSignal) -> Self {
        match l {
            LinkSignal::Unmetered => Self::Unmetered,
            LinkSignal::Metered => Self::Metered,
            LinkSignal::Cellular => Self::Cellular,
            LinkSignal::Roaming => Self::Roaming,
            LinkSignal::Unknown => Self::Unknown,
        }
    }
}

/// What kind of device the client runs on.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum DeviceForm {
    /// A phone or a tablet (or a browser on one).
    Phone,
    /// The desktop app, or a browser on a computer.
    Computer,
}

impl From<DeviceForm> for ad::DeviceForm {
    fn from(f: DeviceForm) -> Self {
        match f {
            DeviceForm::Phone => Self::Phone,
            DeviceForm::Computer => Self::Computer,
        }
    }
}

/// An "Up to" choice.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum DownloadSizeLimit {
    /// 1 MB.
    Mb1,
    /// 5 MB.
    Mb5,
    /// 15 MB.
    Mb15,
    /// Any size.
    Any,
}

impl From<DownloadSizeLimit> for ad::SizeLimit {
    fn from(l: DownloadSizeLimit) -> Self {
        match l {
            DownloadSizeLimit::Mb1 => Self::Mb1,
            DownloadSizeLimit::Mb5 => Self::Mb5,
            DownloadSizeLimit::Mb15 => Self::Mb15,
            DownloadSizeLimit::Any => Self::Any,
        }
    }
}

impl From<ad::SizeLimit> for DownloadSizeLimit {
    fn from(l: ad::SizeLimit) -> Self {
        match l {
            ad::SizeLimit::Mb1 => Self::Mb1,
            ad::SizeLimit::Mb5 => Self::Mb5,
            ad::SizeLimit::Mb15 => Self::Mb15,
            ad::SizeLimit::Any => Self::Any,
        }
    }
}

/// One network's page.
#[allow(clippy::struct_excessive_bools)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct AutoDownloadProfile {
    /// Photos load.
    pub photos: bool,
    /// Videos load.
    pub videos: bool,
    /// Largest video that loads; `None` when never chosen.
    pub videos_up_to: Option<DownloadSizeLimit>,
    /// Voice and video messages load.
    pub voice: bool,
    /// Files load.
    pub files: bool,
    /// Largest file that loads; `None` when never chosen.
    pub files_up_to: Option<DownloadSizeLimit>,
    /// GIFs load.
    pub gifs: bool,
}

impl From<AutoDownloadProfile> for ad::AutoDownloadProfile {
    fn from(p: AutoDownloadProfile) -> Self {
        Self {
            photos: p.photos,
            videos: p.videos,
            videos_up_to: p.videos_up_to.map(Into::into),
            voice: p.voice,
            files: p.files,
            files_up_to: p.files_up_to.map(Into::into),
            gifs: p.gifs,
        }
    }
}

impl From<ad::AutoDownloadProfile> for AutoDownloadProfile {
    fn from(p: ad::AutoDownloadProfile) -> Self {
        Self {
            photos: p.photos,
            videos: p.videos,
            videos_up_to: p.videos_up_to.map(Into::into),
            voice: p.voice,
            files: p.files,
            files_up_to: p.files_up_to.map(Into::into),
            gifs: p.gifs,
        }
    }
}

/// The three pages.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct AutoDownloadSettings {
    /// On Wi-Fi.
    pub wifi: AutoDownloadProfile,
    /// On mobile data.
    pub mobile: AutoDownloadProfile,
    /// When roaming.
    pub roaming: AutoDownloadProfile,
}

impl From<AutoDownloadSettings> for ad::AutoDownloadSettings {
    fn from(s: AutoDownloadSettings) -> Self {
        Self {
            wifi: s.wifi.into(),
            mobile: s.mobile.into(),
            roaming: s.roaming.into(),
        }
    }
}

impl From<ad::AutoDownloadSettings> for AutoDownloadSettings {
    fn from(s: ad::AutoDownloadSettings) -> Self {
        Self {
            wifi: s.wifi.into(),
            mobile: s.mobile.into(),
            roaming: s.roaming.into(),
        }
    }
}

/// Whether a file of `kind` and `size_bytes` loads by itself when its bubble
/// comes on screen. See [`lakko_ui_rules::auto_download`].
#[uniffi::export]
#[must_use]
pub fn auto_download(
    kind: MediaFileKind,
    size_bytes: u64,
    network: DownloadNetworkState,
    settings: AutoDownloadSettings,
) -> bool {
    ad::auto_download(kind.into(), size_bytes, network.into(), &settings.into())
}

/// The network state from the platform's signals: unknown is mobile data on
/// a phone and Wi-Fi on a computer.
#[uniffi::export]
#[must_use]
pub fn resolve_download_network(
    link: LinkSignal,
    low_data: bool,
    form: DeviceForm,
) -> DownloadNetworkState {
    let s = ad::resolve_network(link.into(), low_data, form.into());
    DownloadNetworkState {
        network: s.network.into(),
        low_data: s.low_data,
    }
}

/// The defaults of UX 5.1.3.
#[uniffi::export]
#[must_use]
pub fn default_auto_download_settings() -> AutoDownloadSettings {
    ad::default_auto_download_settings().into()
}

/// The kinds on for a page, in the settings order: the row summary
/// (empty reads "Nothing").
#[uniffi::export]
#[must_use]
pub fn auto_download_enabled_kinds(profile: AutoDownloadProfile) -> Vec<MediaFileKind> {
    ad::AutoDownloadProfile::from(profile)
        .enabled_kinds()
        .into_iter()
        .map(Into::into)
        .collect()
}

/// The "Up to" a kind starts at when switched on: the previous choice, else
/// 5 MB.
#[uniffi::export]
#[must_use]
pub fn auto_download_switch_on_limit(previous: Option<DownloadSizeLimit>) -> DownloadSizeLimit {
    ad::switch_on_limit(previous.map(Into::into)).into()
}

/// The largest size an "Up to" choice lets load, decimal bytes; `None` for
/// any size.
#[uniffi::export]
#[must_use]
pub fn download_size_limit_bytes(limit: DownloadSizeLimit) -> Option<u64> {
    ad::SizeLimit::from(limit).bytes()
}

/// The "Up to" choices, in picker order.
#[uniffi::export]
#[must_use]
pub fn download_size_limit_choices() -> Vec<DownloadSizeLimit> {
    ad::SizeLimit::ALL.into_iter().map(Into::into).collect()
}

/// The stored form of the settings (10 bytes, canonical).
#[uniffi::export]
#[must_use]
pub fn encode_auto_download_settings(settings: AutoDownloadSettings) -> Vec<u8> {
    ad::encode_auto_download_settings(&settings.into())
}

/// Read a stored form; missing or unreadable reads as the defaults.
#[uniffi::export]
#[must_use]
pub fn decode_auto_download_settings(bytes: Option<Vec<u8>>) -> AutoDownloadSettings {
    ad::auto_download_settings_or_default(bytes.as_deref()).into()
}

/// A "Maximum cache size" choice.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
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

impl From<CacheLimit> for mc::CacheLimit {
    fn from(l: CacheLimit) -> Self {
        match l {
            CacheLimit::Mb500 => Self::Mb500,
            CacheLimit::Gb1 => Self::Gb1,
            CacheLimit::Gb2 => Self::Gb2,
            CacheLimit::Gb5 => Self::Gb5,
            CacheLimit::Gb10 => Self::Gb10,
            CacheLimit::NoLimit => Self::NoLimit,
        }
    }
}

impl From<mc::CacheLimit> for CacheLimit {
    fn from(l: mc::CacheLimit) -> Self {
        match l {
            mc::CacheLimit::Mb500 => Self::Mb500,
            mc::CacheLimit::Gb1 => Self::Gb1,
            mc::CacheLimit::Gb2 => Self::Gb2,
            mc::CacheLimit::Gb5 => Self::Gb5,
            mc::CacheLimit::Gb10 => Self::Gb10,
            mc::CacheLimit::NoLimit => Self::NoLimit,
        }
    }
}

/// The limit in decimal bytes; `None` for no limit.
#[uniffi::export]
#[must_use]
pub fn cache_limit_bytes(limit: CacheLimit) -> Option<u64> {
    mc::CacheLimit::from(limit).bytes()
}

/// The choices, in picker order.
#[uniffi::export]
#[must_use]
pub fn cache_limit_choices() -> Vec<CacheLimit> {
    mc::CacheLimit::ALL.into_iter().map(Into::into).collect()
}

/// 2 GB on a phone or tablet, 5 GB on a computer.
#[uniffi::export]
#[must_use]
pub fn default_cache_limit(form: DeviceForm) -> CacheLimit {
    mc::default_cache_limit(form.into()).into()
}

/// The stored byte of a limit (`1..=6`).
#[uniffi::export]
#[must_use]
pub fn cache_limit_to_wire(limit: CacheLimit) -> u8 {
    mc::CacheLimit::from(limit).to_wire()
}

/// Read a stored byte; `None` for anything else (use the default).
#[uniffi::export]
#[must_use]
pub fn cache_limit_from_wire(byte: u8) -> Option<CacheLimit> {
    mc::CacheLimit::from_wire(byte).map(Into::into)
}

/// One file in the cache, as eviction sees it.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct CacheEntry {
    /// Bytes it takes.
    pub size_bytes: u64,
    /// Last opened, unix milliseconds.
    pub last_opened_ms: u64,
    /// It belongs to a Saved message.
    pub saved: bool,
    /// It is on screen or playing.
    pub in_use: bool,
}

/// Indices of `entries` to remove, in order, so the cache holds at most
/// `limit_bytes` (`None`: nothing). Clear cache is `Some(0)`.
#[uniffi::export]
#[must_use]
pub fn cache_evictions(entries: Vec<CacheEntry>, limit_bytes: Option<u64>) -> Vec<u32> {
    let entries: Vec<mc::CacheEntry> = entries
        .into_iter()
        .map(|e| mc::CacheEntry {
            size_bytes: e.size_bytes,
            last_opened_ms: e.last_opened_ms,
            saved: e.saved,
            in_use: e.in_use,
        })
        .collect();
    mc::cache_evictions(&entries, limit_bytes)
        .into_iter()
        .map(as_u32)
        .collect()
}

/// One cached file, as the keep report sees it.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct KeepCandidate {
    /// Last opened from the cache, unix milliseconds; `0` when never.
    pub last_opened_ms: u64,
    /// When the server last saw an access to it (download, upload, keep).
    pub server_seen_ms: u64,
}

/// Indices of `candidates` to name in the next keep batch, at most
/// `max_ids` (pass [`keep_report_batch`]).
#[uniffi::export]
#[must_use]
pub fn keep_report_due(candidates: Vec<KeepCandidate>, now_ms: u64, max_ids: u32) -> Vec<u32> {
    let candidates: Vec<mc::KeepCandidate> = candidates
        .into_iter()
        .map(|c| mc::KeepCandidate {
            last_opened_ms: c.last_opened_ms,
            server_seen_ms: c.server_seen_ms,
        })
        .collect();
    mc::keep_report_due(&candidates, now_ms, max_ids as usize)
        .into_iter()
        .map(as_u32)
        .collect()
}

/// A cache-opened file is reported at most this often (30 days).
#[uniffi::export]
#[must_use]
pub fn keep_report_interval_ms() -> u64 {
    mc::KEEP_REPORT_INTERVAL_MS
}

/// Blob ids one keep request takes (256).
#[uniffi::export]
#[must_use]
pub fn keep_report_batch() -> u32 {
    as_u32(mc::KEEP_REPORT_BATCH)
}

/// Conversations the Storage page lists before "Show all" (10).
#[uniffi::export]
#[must_use]
pub fn storage_chats_shown() -> u32 {
    as_u32(mc::CHATS_SHOWN)
}

/// A row of the Storage page's usage card.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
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
    /// Profile photos and saved translations.
    Other,
}

impl From<UsageKind> for mc::UsageKind {
    fn from(k: UsageKind) -> Self {
        match k {
            UsageKind::Photos => Self::Photos,
            UsageKind::Videos => Self::Videos,
            UsageKind::VoiceAndVideoMessages => Self::VoiceAndVideoMessages,
            UsageKind::Files => Self::Files,
            UsageKind::Gifs => Self::Gifs,
            UsageKind::ChatHistory => Self::ChatHistory,
            UsageKind::Other => Self::Other,
        }
    }
}

impl From<mc::UsageKind> for UsageKind {
    fn from(k: mc::UsageKind) -> Self {
        match k {
            mc::UsageKind::Photos => Self::Photos,
            mc::UsageKind::Videos => Self::Videos,
            mc::UsageKind::VoiceAndVideoMessages => Self::VoiceAndVideoMessages,
            mc::UsageKind::Files => Self::Files,
            mc::UsageKind::Gifs => Self::Gifs,
            mc::UsageKind::ChatHistory => Self::ChatHistory,
            mc::UsageKind::Other => Self::Other,
        }
    }
}

/// A kind and its bytes.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct UsageRow {
    /// The row.
    pub kind: UsageKind,
    /// Its bytes.
    pub bytes: u64,
}

/// The usage row a cached file counts under; a thumbnail under the kind of
/// the file it stands for (Photos when not known).
#[uniffi::export]
#[must_use]
pub fn usage_kind_of(kind: MediaFileKind, thumbnail_of: Option<MediaFileKind>) -> UsageKind {
    mc::usage_kind_of(kind.into(), thumbnail_of.map(Into::into)).into()
}

/// The rows to show: summed per kind, in the page's order, empty ones left
/// out.
#[uniffi::export]
#[must_use]
pub fn usage_rows(sizes: Vec<UsageRow>) -> Vec<UsageRow> {
    let sizes: Vec<(mc::UsageKind, u64)> = sizes
        .into_iter()
        .map(|r| (r.kind.into(), r.bytes))
        .collect();
    mc::usage_rows(&sizes)
        .into_iter()
        .map(|(kind, bytes)| UsageRow {
            kind: kind.into(),
            bytes,
        })
        .collect()
}

/// The Chats card: indices of `sizes` with something cached, largest first.
#[uniffi::export]
#[must_use]
pub fn chats_by_size(sizes: Vec<u64>) -> Vec<u32> {
    mc::chats_by_size(&sizes).into_iter().map(as_u32).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_rules_reach_the_core() {
        let d = default_auto_download_settings();
        let mobile = resolve_download_network(LinkSignal::Unknown, false, DeviceForm::Phone);
        assert_eq!(mobile.network, DownloadNetwork::Mobile);
        assert!(auto_download(MediaFileKind::Video, 1_000_000, mobile, d));
        assert!(!auto_download(MediaFileKind::Video, 1_000_001, mobile, d));
        assert!(!auto_download(MediaFileKind::File, 1, mobile, d));
        let bytes = encode_auto_download_settings(d);
        assert_eq!(decode_auto_download_settings(Some(bytes)), d);
        assert_eq!(decode_auto_download_settings(Some(vec![7])), d);
        assert_eq!(decode_auto_download_settings(None), d);
        assert_eq!(auto_download_enabled_kinds(d.roaming), Vec::new());
        assert_eq!(auto_download_switch_on_limit(None), DownloadSizeLimit::Mb5);
        assert_eq!(default_cache_limit(DeviceForm::Computer), CacheLimit::Gb5);
        assert_eq!(
            cache_limit_from_wire(cache_limit_to_wire(CacheLimit::Gb2)),
            Some(CacheLimit::Gb2)
        );
        let e = vec![
            CacheEntry {
                size_bytes: 10,
                last_opened_ms: 2,
                saved: false,
                in_use: false,
            },
            CacheEntry {
                size_bytes: 10,
                last_opened_ms: 1,
                saved: false,
                in_use: false,
            },
        ];
        assert_eq!(cache_evictions(e, Some(10)), vec![1]);
        let c = vec![KeepCandidate {
            last_opened_ms: keep_report_interval_ms() + 1,
            server_seen_ms: 0,
        }];
        assert_eq!(
            keep_report_due(c, keep_report_interval_ms() + 2, keep_report_batch()),
            vec![0]
        );
        assert_eq!(
            usage_rows(vec![
                UsageRow {
                    kind: UsageKind::Other,
                    bytes: 1
                },
                UsageRow {
                    kind: UsageKind::Photos,
                    bytes: 2
                }
            ]),
            vec![
                UsageRow {
                    kind: UsageKind::Photos,
                    bytes: 2
                },
                UsageRow {
                    kind: UsageKind::Other,
                    bytes: 1
                }
            ]
        );
        assert_eq!(
            usage_kind_of(MediaFileKind::Thumbnail, Some(MediaFileKind::Gif)),
            UsageKind::Gifs
        );
        assert_eq!(chats_by_size(vec![0, 3, 5]), vec![2, 1]);
    }
}
