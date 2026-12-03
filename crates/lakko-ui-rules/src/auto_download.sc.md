<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- SPDX-FileCopyrightText: 2026 Lakko Contributors -->
<!-- GENERATED SPEC (codespeak) for crates/lakko-ui-rules/src/auto_download.rs — behavioral contract, reviewer-facing. Keep in lock-step with the module; the spec-drift gate fails CI if auto_download.rs changes and this file does not. -->

# `auto_download` — which files load by themselves (spec)

**Module:** `crates/lakko-ui-rules/src/auto_download.rs`
**One line:** The per-device automatic-download setting (by kind and network), its defaults, the network resolution from platform signals, the decision for one file, and the setting's stored form.

## Why this module exists

UX `docs/ux/storage.md` 5.1 (decided 2026-12-03) replaces the fixed "photos load, videos on tap" rule with a setting by kind and by network. Four clients would otherwise each decide what loads; the rule, the defaults and the fallbacks are written once.

## Public contract

- `MB` = 1,000,000 (decimal, matching the platforms' byte formatters).
- `MediaFileKind::{Photo, Video, VoiceOrVideoMessage, File, Gif, Thumbnail}`; `SWITCHED` lists the five switched kinds in the settings order.
- `Network::{Wifi, Mobile, Roaming}`, `NetworkState { network, low_data }`, `LinkSignal::{Unmetered, Metered, Cellular, Roaming, Unknown}`, `DeviceForm::{Phone, Computer}`.
- `resolve_network(link, low_data, form)`: Unmetered -> Wi-Fi; Metered or Cellular -> mobile; Roaming -> roaming; Unknown -> mobile on a phone, Wi-Fi on a computer. `low_data` is passed through.
- `SizeLimit::{Mb1, Mb5, Mb15, Any}` with `bytes()` (`None` for any). `switch_on_limit(previous)` = previous or `FIRST_UP_TO` (5 MB).
- `AutoDownloadProfile` (five switches, `videos_up_to` / `files_up_to` with `None` = never chosen), `is_on`, `enabled_kinds` (the row summary, settings order). `AutoDownloadSettings { wifi, mobile, roaming }`, `profile(network)`.
- `default_auto_download_settings()`: Wi-Fi all on, videos up to 15 MB, files up to 5 MB; mobile photos, videos up to 1 MB, voice, GIFs on, files off; roaming all off.
- `auto_download(kind, size_bytes, network, settings)`: true for a thumbnail always; false for anything else while `low_data`; else the kind must be on for the network and, for a video or a file, `size_bytes` within its limit, an unset limit reading as 5 MB.
- Stored form (`AUTO_DOWNLOAD_SETTINGS_LEN` = 10): `version 1 ‖ 3 × (flags ‖ videos_up_to ‖ files_up_to)` for Wi-Fi, mobile, roaming; flags bits 0..4 photos, videos, voice, files, GIFs; a size byte 0 never chosen, 1..4 the four choices. `encode_auto_download_settings`, `decode_auto_download_settings` (exact length, version 1, no unknown bit or size byte), `auto_download_settings_or_default` (missing or refused reads as the defaults).

## Invariants upheld

- A thumbnail always loads; nothing else loads while the system saves data.
- Monotone in size: where a size loads, every smaller size of the same kind loads (proptest).
- The stored form is canonical: whatever decodes re-encodes to the same bytes, and every setting round-trips (proptests).

## Failure modes

`SettingsDecodeError::{Length, Version, Value}` with `code()`; callers that want the fail-closed behaviour use `auto_download_settings_or_default`. No panic.

## What this module does NOT do

It does not read platform network APIs, store the setting, or start a download; it is asked when a bubble comes on screen. It has no notion of roaming on platforms that do not report it (the client never passes `Roaming` there).

## Attacker exposure

None: device-local setting; the stored form is the device's own. No fuzz target (not an untrusted parser); proptests cover arbitrary bytes.

## References

UX `docs/ux/storage.md` 5.1, section 8 "Automatic download", section 11; ADR-0064 amendment 2026-12-03 item 4. Tests: `auto_download::tests`.
