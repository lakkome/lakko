// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! Which files load by themselves (UX `docs/ux/storage.md` section 5.1).
//!
//! A per-device setting, by kind of file and by network, decides whether a
//! file downloads when its bubble comes on screen. Thumbnails always load.
//! The rule, the network resolution, the defaults and the stored form are
//! here once; each client only gathers what its platform reports.
//!
//! ## Sizes
//!
//! "1 MB", "5 MB", "15 MB" and the cache sizes of [`crate::media_cache`] are
//! decimal (1 MB = 1,000,000 bytes), because the byte formatters the clients
//! show sizes with (Apple's `ByteCountFormatter`, Android's
//! `Formatter.formatFileSize`, the web client's own) count in decimal units:
//! a file shown as "15 MB" then loads under "Up to 15 MB" and one shown as
//! "16 MB" does not.

/// One megabyte, decimal.
pub const MB: u64 = 1_000_000;

/// The size a kind's "Up to" starts at when it is switched on with no size
/// chosen before (UX 5.1.3). Also what an unset limit means while the kind
/// is on.
pub const FIRST_UP_TO: SizeLimit = SizeLimit::Mb5;

/// What kind of file a bubble shows, for automatic download and for the
/// media cache.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord)]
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
    /// A thumbnail: a photo's, a video's poster, a video message's poster, a
    /// GIF's still. Always loads.
    Thumbnail,
}

impl MediaFileKind {
    /// The five kinds a person switches, in the order of UX 5.1.1.
    pub const SWITCHED: [Self; 5] = [
        Self::Photo,
        Self::Video,
        Self::VoiceOrVideoMessage,
        Self::File,
        Self::Gif,
    ];
}

/// Which settings page applies.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Network {
    /// A network the system does not call expensive or metered.
    Wifi,
    /// Cellular, a hotspot, or any metered network.
    Mobile,
    /// Cellular while roaming (only where the platform reports it).
    Roaming,
}

/// The network as the rule sees it.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct NetworkState {
    /// Which settings page applies.
    pub network: Network,
    /// The system says the person wants to save data (Low Data Mode, Data
    /// Saver for Lakko, a browser's Save-Data): only thumbnails load.
    pub low_data: bool,
}

/// What a platform reported about the link.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LinkSignal {
    /// Not metered, not expensive (Wi-Fi, a cable).
    Unmetered,
    /// Metered or expensive (a hotspot, a metered Wi-Fi).
    Metered,
    /// Cellular.
    Cellular,
    /// Cellular while roaming.
    Roaming,
    /// The platform does not say.
    Unknown,
}

/// What kind of device the client runs on (UX 5.1.2, 6.2).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DeviceForm {
    /// A phone or a tablet, or a browser on one.
    Phone,
    /// The desktop app, or a browser on a computer.
    Computer,
}

/// The network state from the platform's signals. An unknown link is mobile
/// data on a phone and Wi-Fi on a computer; roaming only when reported.
#[must_use]
pub const fn resolve_network(link: LinkSignal, low_data: bool, form: DeviceForm) -> NetworkState {
    let network = match link {
        LinkSignal::Unmetered => Network::Wifi,
        LinkSignal::Metered | LinkSignal::Cellular => Network::Mobile,
        LinkSignal::Roaming => Network::Roaming,
        LinkSignal::Unknown => match form {
            DeviceForm::Phone => Network::Mobile,
            DeviceForm::Computer => Network::Wifi,
        },
    };
    NetworkState { network, low_data }
}

/// An "Up to" choice (UX 5.1.1).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum SizeLimit {
    /// 1 MB.
    Mb1,
    /// 5 MB.
    Mb5,
    /// 15 MB.
    Mb15,
    /// Any size.
    Any,
}

impl SizeLimit {
    /// The choices, in the order the picker lists them.
    pub const ALL: [Self; 4] = [Self::Mb1, Self::Mb5, Self::Mb15, Self::Any];

    /// The largest size that loads, in bytes; `None` for any size.
    #[must_use]
    pub const fn bytes(self) -> Option<u64> {
        match self {
            Self::Mb1 => Some(MB),
            Self::Mb5 => Some(5 * MB),
            Self::Mb15 => Some(15 * MB),
            Self::Any => None,
        }
    }

    const fn to_wire(self) -> u8 {
        match self {
            Self::Mb1 => 1,
            Self::Mb5 => 2,
            Self::Mb15 => 3,
            Self::Any => 4,
        }
    }

    /// `Ok(None)` for "never chosen".
    const fn from_wire(byte: u8) -> Result<Option<Self>, SettingsDecodeError> {
        match byte {
            0 => Ok(None),
            1 => Ok(Some(Self::Mb1)),
            2 => Ok(Some(Self::Mb5)),
            3 => Ok(Some(Self::Mb15)),
            4 => Ok(Some(Self::Any)),
            _ => Err(SettingsDecodeError::Value),
        }
    }
}

/// The "Up to" a kind starts at when switched on: what was chosen before,
/// else [`FIRST_UP_TO`].
#[must_use]
pub const fn switch_on_limit(previous: Option<SizeLimit>) -> SizeLimit {
    match previous {
        Some(limit) => limit,
        None => FIRST_UP_TO,
    }
}

/// One network's page: whether each kind loads, and the "Up to" of Videos
/// and Files (`None` when never chosen).
// One switch per kind is the shape of the settings page (UX 5.1.5).
#[allow(clippy::struct_excessive_bools)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct AutoDownloadProfile {
    /// Photos load.
    pub photos: bool,
    /// Videos load.
    pub videos: bool,
    /// The largest video that loads.
    pub videos_up_to: Option<SizeLimit>,
    /// Voice and video messages load.
    pub voice: bool,
    /// Files load.
    pub files: bool,
    /// The largest file that loads.
    pub files_up_to: Option<SizeLimit>,
    /// GIFs load.
    pub gifs: bool,
}

impl AutoDownloadProfile {
    /// Nothing loads.
    pub const NOTHING: Self = Self {
        photos: false,
        videos: false,
        videos_up_to: None,
        voice: false,
        files: false,
        files_up_to: None,
        gifs: false,
    };

    /// Whether `kind` is switched on (a thumbnail always is).
    #[must_use]
    pub const fn is_on(self, kind: MediaFileKind) -> bool {
        match kind {
            MediaFileKind::Photo => self.photos,
            MediaFileKind::Video => self.videos,
            MediaFileKind::VoiceOrVideoMessage => self.voice,
            MediaFileKind::File => self.files,
            MediaFileKind::Gif => self.gifs,
            MediaFileKind::Thumbnail => true,
        }
    }

    /// The switched kinds that are on, in the order of UX 5.1.1: the row
    /// summary of 5.1.5 (empty reads "Nothing").
    #[must_use]
    pub fn enabled_kinds(self) -> Vec<MediaFileKind> {
        MediaFileKind::SWITCHED
            .into_iter()
            .filter(|&k| self.is_on(k))
            .collect()
    }

    fn flags(self) -> u8 {
        u8::from(self.photos)
            | u8::from(self.videos) << 1
            | u8::from(self.voice) << 2
            | u8::from(self.files) << 3
            | u8::from(self.gifs) << 4
    }
}

/// The three pages.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct AutoDownloadSettings {
    /// On Wi-Fi.
    pub wifi: AutoDownloadProfile,
    /// On mobile data.
    pub mobile: AutoDownloadProfile,
    /// When roaming.
    pub roaming: AutoDownloadProfile,
}

impl AutoDownloadSettings {
    /// The page for `network`.
    #[must_use]
    pub const fn profile(&self, network: Network) -> &AutoDownloadProfile {
        match network {
            Network::Wifi => &self.wifi,
            Network::Mobile => &self.mobile,
            Network::Roaming => &self.roaming,
        }
    }
}

/// The defaults of UX 5.1.3 (chosen, not measured).
#[must_use]
pub const fn default_auto_download_settings() -> AutoDownloadSettings {
    AutoDownloadSettings {
        wifi: AutoDownloadProfile {
            photos: true,
            videos: true,
            videos_up_to: Some(SizeLimit::Mb15),
            voice: true,
            files: true,
            files_up_to: Some(SizeLimit::Mb5),
            gifs: true,
        },
        mobile: AutoDownloadProfile {
            photos: true,
            videos: true,
            videos_up_to: Some(SizeLimit::Mb1),
            voice: true,
            files: false,
            files_up_to: None,
            gifs: true,
        },
        roaming: AutoDownloadProfile::NOTHING,
    }
}

/// Whether a file of `kind` and `size_bytes` loads by itself when its bubble
/// comes on screen. A thumbnail always does; nothing else while the system
/// is saving data; otherwise the kind must be on for the network and, for a
/// video or a file, the size within its "Up to" (an unset one reads as
/// [`FIRST_UP_TO`]).
#[must_use]
pub const fn auto_download(
    kind: MediaFileKind,
    size_bytes: u64,
    network: NetworkState,
    settings: &AutoDownloadSettings,
) -> bool {
    if matches!(kind, MediaFileKind::Thumbnail) {
        return true;
    }
    if network.low_data {
        return false;
    }
    let profile = settings.profile(network.network);
    if !profile.is_on(kind) {
        return false;
    }
    let limit = match kind {
        MediaFileKind::Video => switch_on_limit(profile.videos_up_to),
        MediaFileKind::File => switch_on_limit(profile.files_up_to),
        _ => SizeLimit::Any,
    };
    match limit.bytes() {
        Some(max) => size_bytes <= max,
        None => true,
    }
}

/// Bytes of the stored form: a version and three pages of three bytes.
pub const AUTO_DOWNLOAD_SETTINGS_LEN: usize = 10;

const SETTINGS_VERSION: u8 = 1;
const FLAG_MASK: u8 = 0b1_1111;

/// Why a stored form was refused.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SettingsDecodeError {
    /// Not [`AUTO_DOWNLOAD_SETTINGS_LEN`] bytes.
    Length,
    /// A version this code does not read.
    Version,
    /// A flag bit or a size byte outside its range.
    Value,
}

impl SettingsDecodeError {
    /// A stable kebab-case code.
    #[must_use]
    pub const fn code(self) -> &'static str {
        match self {
            Self::Length => "length",
            Self::Version => "version",
            Self::Value => "value",
        }
    }
}

impl core::fmt::Display for SettingsDecodeError {
    fn fmt(&self, f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
        f.write_str(match self {
            Self::Length => "auto-download settings have the wrong length",
            Self::Version => "unknown auto-download settings version",
            Self::Value => "auto-download settings carry an unknown value",
        })
    }
}

impl std::error::Error for SettingsDecodeError {}

/// The canonical stored form: `version(1) = 1` then, for Wi-Fi, mobile data
/// and roaming, `flags(1) || videos_up_to(1) || files_up_to(1)`. Flags bit
/// 0 photos, 1 videos, 2 voice and video messages, 3 files, 4 GIFs; a size
/// byte is 0 never chosen, 1 1 MB, 2 5 MB, 3 15 MB, 4 any size.
#[must_use]
pub fn encode_auto_download_settings(settings: &AutoDownloadSettings) -> Vec<u8> {
    let mut out = Vec::with_capacity(AUTO_DOWNLOAD_SETTINGS_LEN);
    out.push(SETTINGS_VERSION);
    for p in [settings.wifi, settings.mobile, settings.roaming] {
        out.push(p.flags());
        out.push(p.videos_up_to.map_or(0, SizeLimit::to_wire));
        out.push(p.files_up_to.map_or(0, SizeLimit::to_wire));
    }
    out
}

/// Read a stored form: exact length, known version, no unknown bit or size.
///
/// # Errors
///
/// [`SettingsDecodeError`] for anything [`encode_auto_download_settings`]
/// would not write.
pub fn decode_auto_download_settings(
    bytes: &[u8],
) -> Result<AutoDownloadSettings, SettingsDecodeError> {
    if bytes.len() != AUTO_DOWNLOAD_SETTINGS_LEN {
        return Err(SettingsDecodeError::Length);
    }
    if bytes[0] != SETTINGS_VERSION {
        return Err(SettingsDecodeError::Version);
    }
    let mut profiles = [AutoDownloadProfile::NOTHING; 3];
    for (i, profile) in profiles.iter_mut().enumerate() {
        let at = 1 + i * 3;
        let flags = bytes[at];
        if flags & !FLAG_MASK != 0 {
            return Err(SettingsDecodeError::Value);
        }
        let videos_up_to = SizeLimit::from_wire(bytes[at + 1])?;
        let files_up_to = SizeLimit::from_wire(bytes[at + 2])?;
        *profile = AutoDownloadProfile {
            photos: flags & 1 != 0,
            videos: flags & 1 << 1 != 0,
            videos_up_to,
            voice: flags & 1 << 2 != 0,
            files: flags & 1 << 3 != 0,
            files_up_to,
            gifs: flags & 1 << 4 != 0,
        };
    }
    let [wifi, mobile, roaming] = profiles;
    Ok(AutoDownloadSettings {
        wifi,
        mobile,
        roaming,
    })
}

/// [`decode_auto_download_settings`], with a missing or unreadable form
/// reading as the defaults (UX section 8: fail closed to the defaults).
#[must_use]
pub fn auto_download_settings_or_default(bytes: Option<&[u8]>) -> AutoDownloadSettings {
    bytes
        .and_then(|b| decode_auto_download_settings(b).ok())
        .unwrap_or_else(default_auto_download_settings)
}

#[cfg(test)]
mod tests {
    use super::*;
    use proptest::prelude::*;

    const fn on(network: Network) -> NetworkState {
        NetworkState {
            network,
            low_data: false,
        }
    }

    #[test]
    fn defaults_match_the_spec_table() {
        let d = default_auto_download_settings();
        assert!(auto_download(
            MediaFileKind::Photo,
            9 * MB,
            on(Network::Wifi),
            &d
        ));
        assert!(auto_download(
            MediaFileKind::Video,
            15 * MB,
            on(Network::Wifi),
            &d
        ));
        assert!(!auto_download(
            MediaFileKind::Video,
            15 * MB + 1,
            on(Network::Wifi),
            &d
        ));
        assert!(auto_download(
            MediaFileKind::Video,
            MB,
            on(Network::Mobile),
            &d
        ));
        assert!(!auto_download(
            MediaFileKind::Video,
            MB + 1,
            on(Network::Mobile),
            &d
        ));
        assert!(auto_download(
            MediaFileKind::File,
            5 * MB,
            on(Network::Wifi),
            &d
        ));
        assert!(!auto_download(
            MediaFileKind::File,
            1,
            on(Network::Mobile),
            &d
        ));
        assert!(auto_download(
            MediaFileKind::VoiceOrVideoMessage,
            40 * MB,
            on(Network::Mobile),
            &d
        ));
        assert!(auto_download(
            MediaFileKind::Gif,
            1,
            on(Network::Mobile),
            &d
        ));
        for kind in MediaFileKind::SWITCHED {
            assert!(!auto_download(kind, 1, on(Network::Roaming), &d));
        }
        assert_eq!(d.roaming.enabled_kinds(), Vec::new());
        assert_eq!(
            d.mobile.enabled_kinds(),
            vec![
                MediaFileKind::Photo,
                MediaFileKind::Video,
                MediaFileKind::VoiceOrVideoMessage,
                MediaFileKind::Gif
            ]
        );
    }

    #[test]
    fn thumbnails_always_load_and_low_data_stops_the_rest() {
        let d = default_auto_download_settings();
        let saving = NetworkState {
            network: Network::Wifi,
            low_data: true,
        };
        assert!(auto_download(
            MediaFileKind::Thumbnail,
            u64::MAX,
            saving,
            &d
        ));
        assert!(auto_download(
            MediaFileKind::Thumbnail,
            u64::MAX,
            on(Network::Roaming),
            &d
        ));
        for kind in MediaFileKind::SWITCHED {
            assert!(!auto_download(kind, 1, saving, &d));
        }
    }

    #[test]
    fn an_unset_limit_reads_as_five_mb() {
        let mut d = default_auto_download_settings();
        d.mobile.files = true;
        assert_eq!(d.mobile.files_up_to, None);
        assert!(auto_download(
            MediaFileKind::File,
            5 * MB,
            on(Network::Mobile),
            &d
        ));
        assert!(!auto_download(
            MediaFileKind::File,
            5 * MB + 1,
            on(Network::Mobile),
            &d
        ));
        assert_eq!(switch_on_limit(None), SizeLimit::Mb5);
        assert_eq!(switch_on_limit(Some(SizeLimit::Any)), SizeLimit::Any);
        d.mobile.files_up_to = Some(SizeLimit::Any);
        assert!(auto_download(
            MediaFileKind::File,
            u64::MAX,
            on(Network::Mobile),
            &d
        ));
    }

    #[test]
    fn network_resolution_follows_the_signal_table() {
        let r = |l, f| resolve_network(l, false, f).network;
        assert_eq!(r(LinkSignal::Unmetered, DeviceForm::Phone), Network::Wifi);
        assert_eq!(
            r(LinkSignal::Metered, DeviceForm::Computer),
            Network::Mobile
        );
        assert_eq!(r(LinkSignal::Cellular, DeviceForm::Phone), Network::Mobile);
        assert_eq!(r(LinkSignal::Roaming, DeviceForm::Phone), Network::Roaming);
        assert_eq!(r(LinkSignal::Unknown, DeviceForm::Phone), Network::Mobile);
        assert_eq!(r(LinkSignal::Unknown, DeviceForm::Computer), Network::Wifi);
        assert!(resolve_network(LinkSignal::Unmetered, true, DeviceForm::Phone).low_data);
    }

    #[test]
    fn the_stored_form_is_canonical_and_fails_closed() {
        let d = default_auto_download_settings();
        let bytes = encode_auto_download_settings(&d);
        assert_eq!(bytes.len(), AUTO_DOWNLOAD_SETTINGS_LEN);
        assert_eq!(bytes, [1, 0b1_1111, 3, 2, 0b1_0111, 1, 0, 0, 0, 0]);
        assert_eq!(decode_auto_download_settings(&bytes), Ok(d));
        assert_eq!(
            decode_auto_download_settings(&bytes[..9]),
            Err(SettingsDecodeError::Length)
        );
        let mut bad = bytes.clone();
        bad[0] = 2;
        assert_eq!(
            decode_auto_download_settings(&bad),
            Err(SettingsDecodeError::Version)
        );
        let mut bad = bytes.clone();
        bad[1] = 0b10_0000;
        assert_eq!(
            decode_auto_download_settings(&bad),
            Err(SettingsDecodeError::Value)
        );
        let mut bad = bytes;
        bad[2] = 5;
        assert_eq!(
            decode_auto_download_settings(&bad),
            Err(SettingsDecodeError::Value)
        );
        assert_eq!(auto_download_settings_or_default(None), d);
        assert_eq!(auto_download_settings_or_default(Some(&[9, 9])), d);
    }

    fn limit() -> impl Strategy<Value = Option<SizeLimit>> {
        proptest::option::of(proptest::sample::select(SizeLimit::ALL.to_vec()))
    }

    prop_compose! {
        fn profile()(
            photos in any::<bool>(), videos in any::<bool>(), videos_up_to in limit(),
            voice in any::<bool>(), files in any::<bool>(), files_up_to in limit(),
            gifs in any::<bool>(),
        ) -> AutoDownloadProfile {
            AutoDownloadProfile { photos, videos, videos_up_to, voice, files, files_up_to, gifs }
        }
    }

    proptest! {
        #[test]
        fn every_setting_round_trips(wifi in profile(), mobile in profile(), roaming in profile()) {
            let s = AutoDownloadSettings { wifi, mobile, roaming };
            let bytes = encode_auto_download_settings(&s);
            prop_assert_eq!(decode_auto_download_settings(&bytes), Ok(s));
        }

        #[test]
        fn any_bytes_decode_to_something_encodable_or_are_refused(
            bytes in proptest::collection::vec(any::<u8>(), 0..16),
        ) {
            if let Ok(s) = decode_auto_download_settings(&bytes) {
                prop_assert_eq!(encode_auto_download_settings(&s), bytes);
            }
        }

        #[test]
        fn a_larger_file_never_loads_where_a_smaller_one_does_not(
            wifi in profile(), mobile in profile(), roaming in profile(),
            a in any::<u64>(), b in any::<u64>(), low in any::<bool>(),
            net in proptest::sample::select(vec![Network::Wifi, Network::Mobile, Network::Roaming]),
        ) {
            let s = AutoDownloadSettings { wifi, mobile, roaming };
            let state = NetworkState { network: net, low_data: low };
            let (small, large) = if a <= b { (a, b) } else { (b, a) };
            for kind in MediaFileKind::SWITCHED {
                if auto_download(kind, large, state, &s) {
                    prop_assert!(auto_download(kind, small, state, &s));
                }
                if low {
                    prop_assert!(!auto_download(kind, small, state, &s));
                }
            }
        }
    }
}
