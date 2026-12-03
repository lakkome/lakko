// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! What this device keeps — wasm-bindgen surface (UX `docs/ux/storage.md`).
//!
//! Mirror of `lakko-ffi-uniffi/src/storage_rules.rs` over
//! [`lakko_ui_rules::auto_download`] and [`lakko_ui_rules::media_cache`].
//! The history rules are in [`crate::vault`]. Sizes and times are JS
//! numbers; a negative or non-finite one reads as `0`. Lists of records are
//! parallel arrays, as in [`crate::ui_rules`].

use lakko_ui_rules::auto_download as ad;
use lakko_ui_rules::media_cache as mc;
use wasm_bindgen::prelude::*;

#[allow(clippy::cast_possible_truncation, clippy::cast_sign_loss)]
fn js_count(n: f64) -> u64 {
    if n.is_finite() && n >= 0.0 {
        n as u64
    } else {
        0
    }
}

#[allow(clippy::cast_precision_loss)]
const fn js_number(n: u64) -> f64 {
    n as f64
}

fn as_u32(value: usize) -> u32 {
    u32::try_from(value).unwrap_or(u32::MAX)
}

/// What kind of file a bubble shows.
#[wasm_bindgen]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum MediaFileKind {
    /// A photo, or a photo of an album.
    Photo = 0,
    /// A video.
    Video = 1,
    /// A voice message or a round video message.
    VoiceOrVideoMessage = 2,
    /// Anything shown as a file chip.
    File = 3,
    /// A GIF.
    Gif = 4,
    /// A thumbnail; always loads.
    Thumbnail = 5,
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
#[wasm_bindgen]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum DownloadNetwork {
    /// On Wi-Fi (not metered).
    Wifi = 0,
    /// On mobile data.
    Mobile = 1,
    /// When roaming.
    Roaming = 2,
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

/// What the platform reported about the link.
#[wasm_bindgen]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum LinkSignal {
    /// Not metered (Wi-Fi, a cable).
    Unmetered = 0,
    /// Metered or expensive.
    Metered = 1,
    /// Cellular.
    Cellular = 2,
    /// Cellular while roaming.
    Roaming = 3,
    /// The browser or host does not say.
    Unknown = 4,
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
#[wasm_bindgen]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum DeviceForm {
    /// A browser on a phone or a tablet.
    Phone = 0,
    /// The desktop app, or a browser on a computer.
    Computer = 1,
}

impl From<DeviceForm> for ad::DeviceForm {
    fn from(f: DeviceForm) -> Self {
        match f {
            DeviceForm::Phone => Self::Phone,
            DeviceForm::Computer => Self::Computer,
        }
    }
}

/// An "Up to" choice. The numbers are the stored form's; `0` stands for
/// "never chosen" where a number is returned.
#[wasm_bindgen]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum DownloadSizeLimit {
    /// 1 MB.
    Mb1 = 1,
    /// 5 MB.
    Mb5 = 2,
    /// 15 MB.
    Mb15 = 3,
    /// Any size.
    Any = 4,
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

/// `0` for never chosen, else the [`DownloadSizeLimit`] number.
fn limit_code(limit: Option<ad::SizeLimit>) -> u8 {
    limit.map_or(0, |l| DownloadSizeLimit::from(l) as u8)
}

fn limit_from_code(code: u8) -> Option<ad::SizeLimit> {
    match code {
        1 => Some(ad::SizeLimit::Mb1),
        2 => Some(ad::SizeLimit::Mb5),
        3 => Some(ad::SizeLimit::Mb15),
        4 => Some(ad::SizeLimit::Any),
        _ => None,
    }
}

/// The network as the rule sees it.
#[wasm_bindgen]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct DownloadNetworkState {
    inner: ad::NetworkState,
}

#[wasm_bindgen]
impl DownloadNetworkState {
    /// Which page applies, and whether the system is saving data.
    #[wasm_bindgen(constructor)]
    #[must_use]
    pub fn new(network: DownloadNetwork, low_data: bool) -> Self {
        Self {
            inner: ad::NetworkState {
                network: network.into(),
                low_data,
            },
        }
    }

    /// Which page applies.
    #[wasm_bindgen(getter)]
    #[must_use]
    pub fn network(&self) -> DownloadNetwork {
        match self.inner.network {
            ad::Network::Wifi => DownloadNetwork::Wifi,
            ad::Network::Mobile => DownloadNetwork::Mobile,
            ad::Network::Roaming => DownloadNetwork::Roaming,
        }
    }

    /// The system is saving data: only thumbnails load.
    #[wasm_bindgen(getter, js_name = lowData)]
    #[must_use]
    pub fn low_data(&self) -> bool {
        self.inner.low_data
    }
}

/// The network state from what the browser or host reported: unknown is
/// mobile data on a phone and Wi-Fi on a computer.
#[wasm_bindgen(js_name = resolveDownloadNetwork)]
#[must_use]
pub fn resolve_download_network(
    link: LinkSignal,
    low_data: bool,
    form: DeviceForm,
) -> DownloadNetworkState {
    DownloadNetworkState {
        inner: ad::resolve_network(link.into(), low_data, form.into()),
    }
}

/// The three automatic-download pages. Immutable: the `with*` methods return
/// a changed copy.
#[wasm_bindgen]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct AutoDownloadSettings {
    inner: ad::AutoDownloadSettings,
}

impl AutoDownloadSettings {
    fn profile_mut(&mut self, network: DownloadNetwork) -> &mut ad::AutoDownloadProfile {
        match network {
            DownloadNetwork::Wifi => &mut self.inner.wifi,
            DownloadNetwork::Mobile => &mut self.inner.mobile,
            DownloadNetwork::Roaming => &mut self.inner.roaming,
        }
    }
}

#[wasm_bindgen]
impl AutoDownloadSettings {
    /// Whether `kind` is on for `network` (a thumbnail always is).
    #[wasm_bindgen(js_name = isOn)]
    #[must_use]
    pub fn is_on(&self, network: DownloadNetwork, kind: MediaFileKind) -> bool {
        self.inner.profile(network.into()).is_on(kind.into())
    }

    /// The "Up to" of Videos or Files on `network`: a [`DownloadSizeLimit`]
    /// number, or `0` when never chosen (and for any other kind).
    #[wasm_bindgen(js_name = upTo)]
    #[must_use]
    pub fn up_to(&self, network: DownloadNetwork, kind: MediaFileKind) -> u8 {
        let p = self.inner.profile(network.into());
        match kind {
            MediaFileKind::Video => limit_code(p.videos_up_to),
            MediaFileKind::File => limit_code(p.files_up_to),
            _ => 0,
        }
    }

    /// A copy with `kind` switched on or off for `network` (a thumbnail is
    /// not switched: unchanged).
    #[wasm_bindgen(js_name = withKind)]
    #[must_use]
    pub fn with_kind(&self, network: DownloadNetwork, kind: MediaFileKind, on: bool) -> Self {
        let mut out = *self;
        let p = out.profile_mut(network);
        match kind {
            MediaFileKind::Photo => p.photos = on,
            MediaFileKind::Video => p.videos = on,
            MediaFileKind::VoiceOrVideoMessage => p.voice = on,
            MediaFileKind::File => p.files = on,
            MediaFileKind::Gif => p.gifs = on,
            MediaFileKind::Thumbnail => {},
        }
        out
    }

    /// A copy with the "Up to" of Videos or Files on `network` set (any
    /// other kind: unchanged).
    #[wasm_bindgen(js_name = withUpTo)]
    #[must_use]
    pub fn with_up_to(
        &self,
        network: DownloadNetwork,
        kind: MediaFileKind,
        limit: DownloadSizeLimit,
    ) -> Self {
        let mut out = *self;
        let p = out.profile_mut(network);
        match kind {
            MediaFileKind::Video => p.videos_up_to = Some(limit.into()),
            MediaFileKind::File => p.files_up_to = Some(limit.into()),
            _ => {},
        }
        out
    }

    /// The kinds on for `network`, in the settings order: the row summary
    /// (empty reads "Nothing").
    #[wasm_bindgen(js_name = enabledKinds)]
    #[must_use]
    pub fn enabled_kinds(&self, network: DownloadNetwork) -> Vec<MediaFileKind> {
        self.inner
            .profile(network.into())
            .enabled_kinds()
            .into_iter()
            .map(Into::into)
            .collect()
    }

    /// The stored form (10 bytes, canonical).
    #[must_use]
    pub fn encode(&self) -> Vec<u8> {
        ad::encode_auto_download_settings(&self.inner)
    }
}

/// The defaults of UX 5.1.3.
#[wasm_bindgen(js_name = defaultAutoDownloadSettings)]
#[must_use]
pub fn default_auto_download_settings() -> AutoDownloadSettings {
    AutoDownloadSettings {
        inner: ad::default_auto_download_settings(),
    }
}

/// Read a stored form; missing (`undefined`) or unreadable reads as the
/// defaults.
#[wasm_bindgen(js_name = decodeAutoDownloadSettings)]
#[must_use]
pub fn decode_auto_download_settings(bytes: Option<Vec<u8>>) -> AutoDownloadSettings {
    AutoDownloadSettings {
        inner: ad::auto_download_settings_or_default(bytes.as_deref()),
    }
}

/// Whether a file of `kind` and `sizeBytes` loads by itself when its bubble
/// comes on screen.
#[wasm_bindgen(js_name = autoDownload)]
#[must_use]
pub fn auto_download(
    kind: MediaFileKind,
    size_bytes: f64,
    network: &DownloadNetworkState,
    settings: &AutoDownloadSettings,
) -> bool {
    ad::auto_download(
        kind.into(),
        js_count(size_bytes),
        network.inner,
        &settings.inner,
    )
}

/// The "Up to" a kind starts at when switched on: `previous` (a
/// [`DownloadSizeLimit`] number, `0` when never chosen) or 5 MB.
#[wasm_bindgen(js_name = autoDownloadSwitchOnLimit)]
#[must_use]
pub fn auto_download_switch_on_limit(previous: u8) -> DownloadSizeLimit {
    ad::switch_on_limit(limit_from_code(previous)).into()
}

/// The largest size an "Up to" choice lets load, decimal bytes; `undefined`
/// for any size.
#[wasm_bindgen(js_name = downloadSizeLimitBytes)]
#[must_use]
pub fn download_size_limit_bytes(limit: DownloadSizeLimit) -> Option<f64> {
    ad::SizeLimit::from(limit).bytes().map(js_number)
}

/// The "Up to" choices, in picker order.
#[wasm_bindgen(js_name = downloadSizeLimitChoices)]
#[must_use]
pub fn download_size_limit_choices() -> Vec<DownloadSizeLimit> {
    ad::SizeLimit::ALL.into_iter().map(Into::into).collect()
}

/// A "Maximum cache size" choice. The numbers are the stored byte.
#[wasm_bindgen]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CacheLimit {
    /// 500 MB.
    Mb500 = 1,
    /// 1 GB.
    Gb1 = 2,
    /// 2 GB.
    Gb2 = 3,
    /// 5 GB.
    Gb5 = 4,
    /// 10 GB.
    Gb10 = 5,
    /// No limit.
    NoLimit = 6,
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

/// The limit in decimal bytes; `undefined` for no limit.
#[wasm_bindgen(js_name = cacheLimitBytes)]
#[must_use]
pub fn cache_limit_bytes(limit: CacheLimit) -> Option<f64> {
    mc::CacheLimit::from(limit).bytes().map(js_number)
}

/// The choices, in picker order.
#[wasm_bindgen(js_name = cacheLimitChoices)]
#[must_use]
pub fn cache_limit_choices() -> Vec<CacheLimit> {
    mc::CacheLimit::ALL.into_iter().map(Into::into).collect()
}

/// 2 GB in a phone or tablet browser, 5 GB in the desktop app or a computer
/// browser.
#[wasm_bindgen(js_name = defaultCacheLimit)]
#[must_use]
pub fn default_cache_limit(form: DeviceForm) -> CacheLimit {
    mc::default_cache_limit(form.into()).into()
}

/// Read a stored byte; anything else reads as `defaultCacheLimit(form)`.
#[wasm_bindgen(js_name = cacheLimitFromStored)]
#[must_use]
pub fn cache_limit_from_stored(byte: Option<u8>, form: DeviceForm) -> CacheLimit {
    byte.and_then(mc::CacheLimit::from_wire)
        .unwrap_or_else(|| mc::default_cache_limit(form.into()))
        .into()
}

/// Indices to remove, in order, so the cache holds at most `limitBytes`
/// (`undefined`: no limit, nothing). The entries are four parallel arrays:
/// `sizes`, `lastOpenedMs`, `saved` and `inUse` (`1` true, else false). An
/// entry an array is short of reads as size 0, opened at 0, not saved, and
/// in use (never removed). Clear cache is `limitBytes = 0`.
#[wasm_bindgen(js_name = cacheEvictions)]
#[must_use]
pub fn cache_evictions(
    sizes: Vec<f64>,
    last_opened_ms: Vec<f64>,
    saved: &[u8],
    in_use: &[u8],
    limit_bytes: Option<f64>,
) -> Vec<u32> {
    let entries: Vec<mc::CacheEntry> = sizes
        .iter()
        .enumerate()
        .map(|(i, &size)| mc::CacheEntry {
            size_bytes: js_count(size),
            last_opened_ms: last_opened_ms.get(i).map_or(0, |&t| js_count(t)),
            saved: saved.get(i) == Some(&1),
            in_use: in_use.get(i).map_or(true, |&b| b == 1),
        })
        .collect();
    mc::cache_evictions(&entries, limit_bytes.map(js_count))
        .into_iter()
        .map(as_u32)
        .collect()
}

/// Indices to name in the next keep batch, at most `maxIds` (pass
/// `keepReportBatch()`). Two parallel arrays: `lastOpenedMs` (from the
/// cache; `0` when never) and `serverSeenMs` (download, upload or last
/// keep). An entry the second array is short of is never due.
#[wasm_bindgen(js_name = keepReportDue)]
#[must_use]
pub fn keep_report_due(
    last_opened_ms: Vec<f64>,
    server_seen_ms: Vec<f64>,
    now_ms: f64,
    max_ids: u32,
) -> Vec<u32> {
    let candidates: Vec<mc::KeepCandidate> = last_opened_ms
        .iter()
        .enumerate()
        .map(|(i, &opened)| match server_seen_ms.get(i) {
            Some(&seen) => mc::KeepCandidate {
                last_opened_ms: js_count(opened),
                server_seen_ms: js_count(seen),
            },
            None => mc::KeepCandidate {
                last_opened_ms: 0,
                server_seen_ms: u64::MAX,
            },
        })
        .collect();
    mc::keep_report_due(&candidates, js_count(now_ms), max_ids as usize)
        .into_iter()
        .map(as_u32)
        .collect()
}

/// A cache-opened file is reported at most this often (30 days, ms).
#[wasm_bindgen(js_name = keepReportIntervalMs)]
#[must_use]
pub fn keep_report_interval_ms() -> f64 {
    js_number(mc::KEEP_REPORT_INTERVAL_MS)
}

/// Blob ids one keep request takes (256).
#[wasm_bindgen(js_name = keepReportBatch)]
#[must_use]
pub fn keep_report_batch() -> u32 {
    as_u32(mc::KEEP_REPORT_BATCH)
}

/// Conversations the Storage page lists before "Show all" (10).
#[wasm_bindgen(js_name = storageChatsShown)]
#[must_use]
pub fn storage_chats_shown() -> u32 {
    as_u32(mc::CHATS_SHOWN)
}

/// A row of the Storage page's usage card, in the page's order.
#[wasm_bindgen]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum UsageKind {
    /// Photos.
    Photos = 0,
    /// Videos.
    Videos = 1,
    /// Voice and video messages.
    VoiceAndVideoMessages = 2,
    /// Files.
    Files = 3,
    /// GIFs.
    Gifs = 4,
    /// The messages kept on this device.
    ChatHistory = 5,
    /// Profile photos and saved translations.
    Other = 6,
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

fn usage_from_code(code: u8) -> Option<mc::UsageKind> {
    mc::UsageKind::ALL.get(usize::from(code)).copied()
}

/// The usage row a cached file counts under; a thumbnail under the kind of
/// the file it stands for (`thumbnailOf`, `undefined` when not known:
/// Photos).
#[wasm_bindgen(js_name = usageKindOf)]
#[must_use]
pub fn usage_kind_of(kind: MediaFileKind, thumbnail_of: Option<MediaFileKind>) -> UsageKind {
    mc::usage_kind_of(kind.into(), thumbnail_of.map(Into::into)).into()
}

/// The usage rows to show, from two parallel arrays `kinds` ([`UsageKind`]
/// numbers; an unknown one is ignored) and `sizes`: summed per kind, in the
/// page's order, empty ones left out. Returns the kinds; read the sizes
/// with [`usage_row_sizes`] over the same input.
#[wasm_bindgen(js_name = usageRowKinds)]
#[must_use]
pub fn usage_row_kinds(kinds: &[u8], sizes: Vec<f64>) -> Vec<UsageKind> {
    usage_rows(kinds, &sizes)
        .into_iter()
        .map(|(k, _)| k.into())
        .collect()
}

/// The sizes of [`usage_row_kinds`], in the same order.
#[wasm_bindgen(js_name = usageRowSizes)]
#[must_use]
pub fn usage_row_sizes(kinds: &[u8], sizes: Vec<f64>) -> Vec<f64> {
    usage_rows(kinds, &sizes)
        .into_iter()
        .map(|(_, b)| js_number(b))
        .collect()
}

fn usage_rows(kinds: &[u8], sizes: &[f64]) -> Vec<(mc::UsageKind, u64)> {
    let rows: Vec<(mc::UsageKind, u64)> = kinds
        .iter()
        .zip(sizes)
        .filter_map(|(&k, &s)| usage_from_code(k).map(|k| (k, js_count(s))))
        .collect();
    mc::usage_rows(&rows)
}

/// The Chats card: indices of `sizes` with something cached, largest first.
#[wasm_bindgen(js_name = chatsBySize)]
#[must_use]
pub fn chats_by_size(sizes: Vec<f64>) -> Vec<u32> {
    let sizes: Vec<u64> = sizes.into_iter().map(js_count).collect();
    mc::chats_by_size(&sizes).into_iter().map(as_u32).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_rules_reach_the_core() {
        let d = default_auto_download_settings();
        let mobile = resolve_download_network(LinkSignal::Unknown, false, DeviceForm::Phone);
        assert_eq!(mobile.network(), DownloadNetwork::Mobile);
        assert!(auto_download(MediaFileKind::Video, 1e6, &mobile, &d));
        assert!(!auto_download(MediaFileKind::Video, 1e6 + 1.0, &mobile, &d));
        assert!(!auto_download(MediaFileKind::File, 1.0, &mobile, &d));
        let changed = d
            .with_kind(DownloadNetwork::Mobile, MediaFileKind::File, true)
            .with_up_to(
                DownloadNetwork::Mobile,
                MediaFileKind::File,
                DownloadSizeLimit::Any,
            );
        assert!(auto_download(MediaFileKind::File, 4e7, &mobile, &changed));
        assert_eq!(
            changed.up_to(DownloadNetwork::Mobile, MediaFileKind::File),
            4
        );
        assert_eq!(d.up_to(DownloadNetwork::Mobile, MediaFileKind::File), 0);
        assert_eq!(
            decode_auto_download_settings(Some(changed.encode())),
            changed
        );
        assert_eq!(decode_auto_download_settings(Some(vec![1, 2])), d);
        assert_eq!(decode_auto_download_settings(None), d);
        assert!(d.enabled_kinds(DownloadNetwork::Roaming).is_empty());
        assert_eq!(auto_download_switch_on_limit(0), DownloadSizeLimit::Mb5);
        assert_eq!(auto_download_switch_on_limit(3), DownloadSizeLimit::Mb15);
        assert_eq!(
            cache_limit_from_stored(Some(9), DeviceForm::Computer),
            CacheLimit::Gb5
        );
        assert_eq!(
            cache_limit_from_stored(Some(1), DeviceForm::Computer),
            CacheLimit::Mb500
        );
        assert_eq!(cache_limit_bytes(CacheLimit::Gb2), Some(2e9));
        assert_eq!(
            cache_evictions(
                vec![10.0, 10.0],
                vec![2.0, 1.0],
                &[0, 0],
                &[0, 0],
                Some(10.0)
            ),
            vec![1]
        );
        // An entry the in-use array is short of is never removed.
        assert!(cache_evictions(vec![10.0], vec![1.0], &[], &[], Some(0.0)).is_empty());
        let interval = keep_report_interval_ms();
        assert_eq!(
            keep_report_due(vec![interval + 1.0, 5.0], vec![0.0], interval + 2.0, 256),
            vec![0]
        );
        assert_eq!(
            usage_row_kinds(&[6, 0, 0, 9], vec![1.0, 2.0, 3.0, 4.0]),
            vec![UsageKind::Photos, UsageKind::Other]
        );
        assert_eq!(
            usage_row_sizes(&[6, 0, 0], vec![1.0, 2.0, 3.0]),
            vec![5.0, 1.0]
        );
        assert_eq!(
            usage_kind_of(MediaFileKind::Thumbnail, Some(MediaFileKind::Video)),
            UsageKind::Videos
        );
        assert_eq!(chats_by_size(vec![0.0, 3.0, 5.0]), vec![2, 1]);
    }
}
