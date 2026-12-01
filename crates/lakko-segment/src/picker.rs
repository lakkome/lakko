// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! The order of the tiles in the `Background` picker (UX
//! `call-backgrounds.md` section 2.1), written once so every client shows the
//! same grid.
//!
//! The usual order is `None`, `Blur`, `Strong blur`, the picture presets in
//! [`PRESET_IDS`] order, the person's own photos newest first, then `Add
//! photo`. When the selected background is a picture (a preset or an own
//! photo that is in the list), that picture moves to the fourth place, right
//! after the three fixed tiles, so it is always in the one row the collapsed
//! picker shows; the other pictures keep their usual order. The collapsed
//! picker is the first [`PICKER_ROW_LEN`] tiles.

use crate::gate::{is_photo_id, Choice, PRESET_IDS};

/// How many tiles one row holds, and so how many the collapsed picker shows.
pub const PICKER_ROW_LEN: usize = 6;

/// One tile of the picker.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PickerTile {
    /// `None`.
    None,
    /// `Blur`.
    Blur,
    /// `Strong blur`.
    StrongBlur,
    /// A picture preset, one of [`PRESET_IDS`].
    Preset(&'static str),
    /// One of the person's own photos, by its id in this device's store.
    Photo(String),
    /// `Add photo`, always the last tile.
    AddPhoto,
}

/// The picker's tiles in order, for the stored choice `selected` and the
/// person's own photos `own_photo_ids` (their store's ids, newest first).
///
/// An id that is not a valid photo id, or repeats an earlier one, is left
/// out. A selected photo that is not in `own_photo_ids` moves nothing (it
/// cannot be shown; the client draws such a choice as blur).
#[must_use]
pub fn picker_tiles(selected: &str, own_photo_ids: &[String]) -> Vec<PickerTile> {
    let mut photos: Vec<&str> = Vec::with_capacity(own_photo_ids.len());
    for id in own_photo_ids {
        if is_photo_id(id) && !photos.contains(&id.as_str()) {
            photos.push(id);
        }
    }
    let mut pictures: Vec<PickerTile> = PRESET_IDS
        .iter()
        .map(|id| PickerTile::Preset(id))
        .chain(photos.iter().map(|id| PickerTile::Photo((*id).to_owned())))
        .collect();
    let first = match Choice::from_stored(selected) {
        Choice::Preset(id) => Some(PickerTile::Preset(id)),
        Choice::Photo(id) => Some(PickerTile::Photo(id)),
        Choice::None | Choice::Blur | Choice::StrongBlur => None,
    };
    if let Some(tile) = first {
        if let Some(at) = pictures.iter().position(|t| *t == tile) {
            let moved = pictures.remove(at);
            pictures.insert(0, moved);
        }
    }
    let mut tiles = Vec::with_capacity(pictures.len() + 4);
    tiles.extend([PickerTile::None, PickerTile::Blur, PickerTile::StrongBlur]);
    tiles.extend(pictures);
    tiles.push(PickerTile::AddPhoto);
    tiles
}

#[cfg(test)]
mod tests {
    use super::*;
    use proptest::prelude::*;

    fn ids(list: &[&str]) -> Vec<String> {
        list.iter().map(|s| (*s).to_owned()).collect()
    }

    fn usual(photos: &[&str]) -> Vec<PickerTile> {
        let mut v = vec![PickerTile::None, PickerTile::Blur, PickerTile::StrongBlur];
        v.extend(PRESET_IDS.iter().map(|id| PickerTile::Preset(id)));
        v.extend(photos.iter().map(|p| PickerTile::Photo((*p).to_owned())));
        v.push(PickerTile::AddPhoto);
        v
    }

    #[test]
    fn none_or_a_blur_keeps_the_usual_order() {
        let photos = ids(&["p2", "p1"]);
        for selected in ["none", "", "blur", "strong-blur", "garbage", "builtin:dawn"] {
            assert_eq!(
                picker_tiles(selected, &photos),
                usual(&["p2", "p1"]),
                "{selected}"
            );
        }
    }

    #[test]
    fn a_selected_preset_comes_fourth() {
        let tiles = picker_tiles("builtin:park", &ids(&["p1"]));
        assert_eq!(tiles[3], PickerTile::Preset("park"));
        assert_eq!(tiles[4], PickerTile::Preset("office"));
        assert_eq!(tiles.len(), usual(&["p1"]).len());
        assert_eq!(tiles.last(), Some(&PickerTile::AddPhoto));
        // The first preset selected: the usual order.
        assert_eq!(picker_tiles("builtin:office", &[]), usual(&[]));
    }

    #[test]
    fn a_selected_photo_comes_fourth_and_a_missing_one_moves_nothing() {
        let photos = ids(&["new", "mid", "old"]);
        let tiles = picker_tiles("photo:old", &photos);
        assert_eq!(tiles[3], PickerTile::Photo("old".to_owned()));
        assert_eq!(tiles[4], PickerTile::Preset("office"));
        assert_eq!(
            &tiles[tiles.len() - 3..],
            &[
                PickerTile::Photo("new".to_owned()),
                PickerTile::Photo("mid".to_owned()),
                PickerTile::AddPhoto
            ]
        );
        assert_eq!(
            picker_tiles("photo:gone", &photos),
            usual(&["new", "mid", "old"])
        );
    }

    #[test]
    fn bad_and_repeated_photo_ids_are_left_out() {
        let tiles = picker_tiles("none", &ids(&["a", "../x", "", "a", "b"]));
        assert_eq!(tiles, usual(&["a", "b"]));
    }

    proptest! {
        /// Whatever is selected: three fixed tiles first, `Add photo` last,
        /// every preset once, a selected picture in the collapsed row.
        #[test]
        fn the_grid_is_a_permutation_with_the_selection_in_the_first_row(
            pick in 0usize..20,
            photos in proptest::collection::vec("[a-z0-9]{1,4}", 0..12),
        ) {
            let selected = if pick < PRESET_IDS.len() {
                format!("builtin:{}", PRESET_IDS[pick])
            } else if let Some(p) = photos.get(pick - PRESET_IDS.len()) {
                format!("photo:{p}")
            } else {
                "blur".to_owned()
            };
            let tiles = picker_tiles(&selected, &photos);
            prop_assert_eq!(
                &tiles[..3],
                &[PickerTile::None, PickerTile::Blur, PickerTile::StrongBlur]
            );
            prop_assert_eq!(tiles.last(), Some(&PickerTile::AddPhoto));
            for id in PRESET_IDS {
                prop_assert_eq!(
                    tiles.iter().filter(|t| **t == PickerTile::Preset(id)).count(),
                    1
                );
            }
            let want = match Choice::from_stored(&selected) {
                Choice::Preset(id) => Some(PickerTile::Preset(id)),
                Choice::Photo(id) => Some(PickerTile::Photo(id)),
                _ => None,
            };
            if let Some(want) = want {
                prop_assert_eq!(&tiles[3], &want);
                prop_assert!(3 < PICKER_ROW_LEN);
            }
        }
    }
}
