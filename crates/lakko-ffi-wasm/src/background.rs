// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! wasm-bindgen surface for the camera background's not-per-frame rules
//! ([ADR-0089](../../../docs/adr/0089-camera-background.md)), for the web
//! client's main thread (the settings strip, thumbnails, the stored choice).
//!
//! The per-frame part runs in the background worker on its own import-free
//! module, `lakko-segment-wasm`. Mirror of
//! `crates/lakko-ffi-uniffi/src/background.rs`. A choice crosses as its
//! stored text (`none`, `blur`, `strong-blur`, `builtin:<id>` for a picture
//! preset, `photo:<id>`). The preset pictures are files the web build bundles
//! from `assets/call-backgrounds/`; nothing here draws them.

use lakko_segment::gate::is_photo_id;
use lakko_segment::{
    blur_parameters, cover_source_rect, model_input_rect, picker_tiles, BlurStrength, Choice,
    PickerTile, PICKER_ROW_LEN, PRESET_IDS,
};
use wasm_bindgen::prelude::*;

/// The stored text a stored value reads as: empty or `none` is `"none"`;
/// anything unreadable is `"blur"`, so it still hides the room.
#[wasm_bindgen(js_name = backgroundChoiceNormalize)]
#[must_use]
pub fn background_choice_normalize(stored: &str) -> String {
    Choice::from_stored(stored).to_stored()
}

/// Whether the stored value selects a background (anything but none).
#[wasm_bindgen(js_name = backgroundChoiceIsBackground)]
#[must_use]
pub fn background_choice_is_background(stored: &str) -> bool {
    Choice::from_stored(stored).is_background()
}

/// Whether `id` is a valid own-photo id (1 to 64 of `[A-Za-z0-9_-]`).
#[wasm_bindgen(js_name = backgroundIsPhotoId)]
#[must_use]
pub fn background_is_photo_id(id: &str) -> bool {
    is_photo_id(id)
}

/// The ids of the twelve picture presets, in strip order (after `None`,
/// `Blur` and `Strong blur`, before the own photos). Picture file
/// `<id>.jpg`, strip tile `<id>-thumb.jpg`, spoken name the catalog string
/// `call.background.name.<id>`; stored as `builtin:<id>`.
#[wasm_bindgen(js_name = backgroundPresetIds)]
#[must_use]
pub fn background_preset_ids() -> Vec<String> {
    PRESET_IDS.iter().map(|s| (*s).to_owned()).collect()
}

/// The picker's tiles in order (UX `call-backgrounds.md` section 2.1) for the
/// stored choice `selected` and the own photos `ownPhotoIds` (newest first),
/// each as text: `none`, `blur`, `strong-blur`, `builtin:<id>` (a preset),
/// `photo:<id>`, and `add-photo` for the last tile. Usual order: the three
/// fixed tiles, the presets, the own photos, `add-photo`; a selected preset
/// or photo comes fourth. The collapsed picker shows the first
/// `backgroundPickerRowLen()` tiles. Invalid or repeated photo ids are left
/// out.
#[wasm_bindgen(js_name = backgroundPickerTiles)]
#[must_use]
pub fn background_picker_tiles(selected: &str, own_photo_ids: Vec<String>) -> Vec<String> {
    picker_tiles(selected, &own_photo_ids)
        .into_iter()
        .map(|t| match t {
            PickerTile::None => Choice::None.to_stored(),
            PickerTile::Blur => Choice::Blur.to_stored(),
            PickerTile::StrongBlur => Choice::StrongBlur.to_stored(),
            PickerTile::Preset(id) => Choice::Preset(id).to_stored(),
            PickerTile::Photo(id) => Choice::Photo(id).to_stored(),
            PickerTile::AddPhoto => "add-photo".to_owned(),
        })
        .collect()
}

/// Tiles per row of the picker, and so how many the collapsed picker shows.
#[wasm_bindgen(js_name = backgroundPickerRowLen)]
#[must_use]
pub fn background_picker_row_len() -> u32 {
    u32::try_from(PICKER_ROW_LEN).unwrap_or(u32::MAX)
}

/// `[divisor, sigma, radius]` of the blur for `Blur` (`strong` false) or
/// `Strong blur` (`strong` true) on a frame `frame_height` tall.
#[wasm_bindgen(js_name = backgroundBlur)]
#[must_use]
pub fn background_blur(strong: bool, frame_height: u32) -> Vec<f32> {
    let p = blur_parameters(
        if strong {
            BlurStrength::Strong
        } else {
            BlurStrength::Light
        },
        frame_height,
    );
    #[allow(clippy::cast_precision_loss)]
    let v = vec![p.divisor as f32, p.sigma, p.radius as f32];
    v
}

/// `[x, y, width, height]` of the centred part of a picture that fills a
/// frame edge to edge.
#[wasm_bindgen(js_name = backgroundCoverRect)]
#[must_use]
pub fn background_cover_rect(
    src_width: u32,
    src_height: u32,
    dst_width: u32,
    dst_height: u32,
) -> Vec<f32> {
    let r = cover_source_rect(src_width, src_height, dst_width, dst_height);
    vec![r.x, r.y, r.width, r.height]
}

/// `[x, y, width, height]` in the 256 x 144 model input where a whole upright
/// camera frame is drawn: shape kept, centred, bars where the shapes differ.
#[wasm_bindgen(js_name = backgroundModelInputRect)]
#[must_use]
pub fn background_model_input_rect(frame_width: u32, frame_height: u32) -> Vec<f32> {
    let r = model_input_rect(frame_width, frame_height);
    vec![r.x, r.y, r.width, r.height]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalize_and_presets() {
        assert_eq!(background_choice_normalize(""), "none");
        assert_eq!(background_choice_normalize("photo:../etc"), "blur");
        assert!(!background_choice_is_background("none"));
        assert!(background_choice_is_background("builtin:dawn"));
        assert_eq!(background_choice_normalize("builtin:dawn"), "blur");
        assert_eq!(
            background_choice_normalize("builtin:beach"),
            "builtin:beach"
        );
        assert_eq!(background_preset_ids().len(), 12);
        let tiles = background_picker_tiles("photo:p1", vec!["p2".into(), "p1".into()]);
        assert_eq!(tiles[..4], ["none", "blur", "strong-blur", "photo:p1"]);
        assert_eq!(tiles[4], "builtin:office");
        assert_eq!(
            tiles[tiles.len() - 2..],
            ["photo:p2".to_owned(), "add-photo".to_owned()]
        );
        assert_eq!(background_picker_row_len(), 6);
        assert!((background_blur(false, 720)[2] - 7.0).abs() < f32::EPSILON);
    }
}
