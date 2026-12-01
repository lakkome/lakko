// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! The width of the list column in the wide layout of the native clients.
//!
//! The rule (`docs/ux/navigation.md` section 9.2, decided 2026-12-01): from
//! the start edge, a rail of [`SPLIT_RAIL_WIDTH`], the list column, the
//! content column. The list column is at its maximum when there is room;
//! when the window is narrower than rail + maximum + [`SPLIT_CONTENT_MIN_WIDTH`],
//! the list gives up width first, down to [`SPLIT_LIST_MIN_WIDTH`], so the
//! content column keeps its minimum as long as it can:
//!
//! ```text
//! list = clamp(240, window - 72 - 380, max)
//! ```
//!
//! with `max` = [`SPLIT_LIST_MAX_WIDTH`] for Chats and Contacts and
//! [`SPLIT_SETTINGS_MAX_WIDTH`] for the Settings section list. The content
//! column is what remains: `window - 72 - list`.
//!
//! What this module decides on top of that, so the two native clients cannot:
//!
//! * Widths are whole points (iOS) or density-independent pixels (Android).
//!   The caller rounds its window width down to a whole unit before asking.
//! * **A window too narrow for both columns** (narrower than 72 + 240 + 380)
//!   gives the minimum, 240: the list never goes below its minimum, and the
//!   content column narrows instead, to `window - 72 - 240`. A window
//!   narrower than 312 would leave the content column nothing; the platform
//!   size classes that make a window wide (section 9.1) never report one
//!   that narrow, and the answer is still 240.
//! * **A maximum below the minimum** is raised to the minimum: the answer is
//!   never below 240, whatever the caller passes.
//! * The arithmetic saturates; no input panics.
//!
//! All five numbers are the spec's, chosen, not measured.

/// Width of the navigation rail at the start edge. Chosen.
pub const SPLIT_RAIL_WIDTH: u32 = 72;

/// The width the content column keeps while the list can still give way.
/// Chosen.
pub const SPLIT_CONTENT_MIN_WIDTH: u32 = 380;

/// The narrowest the list column ever is. Chosen.
pub const SPLIT_LIST_MIN_WIDTH: u32 = 240;

/// The list column's width when there is room, for Chats and Contacts.
/// Chosen.
pub const SPLIT_LIST_MAX_WIDTH: u32 = 340;

/// The list column's width when there is room, for the Settings section
/// list. Chosen.
pub const SPLIT_SETTINGS_MAX_WIDTH: u32 = 280;

/// The list column's width in a wide window of `window_width`, at most
/// `max` (see the module docs): `clamp(240, window - 72 - 380, max)`,
/// never below 240.
#[must_use]
pub const fn split_list_width(window_width: u32, max: u32) -> u32 {
    let room = window_width
        .saturating_sub(SPLIT_RAIL_WIDTH)
        .saturating_sub(SPLIT_CONTENT_MIN_WIDTH);
    let capped = if room < max { room } else { max };
    if capped < SPLIT_LIST_MIN_WIDTH {
        SPLIT_LIST_MIN_WIDTH
    } else {
        capped
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use proptest::prelude::*;

    #[test]
    fn a_roomy_window_gives_the_maximum() {
        assert_eq!(split_list_width(1024, SPLIT_LIST_MAX_WIDTH), 340);
        assert_eq!(split_list_width(1024, SPLIT_SETTINGS_MAX_WIDTH), 280);
        // Exactly rail + maximum + content minimum.
        assert_eq!(split_list_width(72 + 340 + 380, SPLIT_LIST_MAX_WIDTH), 340);
        assert_eq!(split_list_width(u32::MAX, SPLIT_LIST_MAX_WIDTH), 340);
    }

    #[test]
    fn the_list_gives_way_before_the_content() {
        // 744 - 72 - 380 = 292.
        assert_eq!(split_list_width(744, SPLIT_LIST_MAX_WIDTH), 292);
        assert_eq!(split_list_width(744, SPLIT_SETTINGS_MAX_WIDTH), 280);
        assert_eq!(split_list_width(72 + 339 + 380, SPLIT_LIST_MAX_WIDTH), 339);
    }

    #[test]
    fn a_narrow_window_gives_the_minimum() {
        // 600: the narrowest window Android calls MEDIUM (section 9.1).
        assert_eq!(split_list_width(600, SPLIT_LIST_MAX_WIDTH), 240);
        assert_eq!(split_list_width(72 + 240 + 380, SPLIT_LIST_MAX_WIDTH), 240);
        assert_eq!(split_list_width(72 + 239 + 380, SPLIT_LIST_MAX_WIDTH), 240);
        assert_eq!(split_list_width(0, SPLIT_LIST_MAX_WIDTH), 240);
    }

    #[test]
    fn a_maximum_below_the_minimum_is_raised_to_it() {
        assert_eq!(split_list_width(2000, 0), 240);
        assert_eq!(split_list_width(2000, 239), 240);
        assert_eq!(split_list_width(0, 0), 240);
    }

    proptest! {
        #[test]
        fn the_width_is_within_its_bounds(window in any::<u32>(), max in 240u32..) {
            let w = split_list_width(window, max);
            prop_assert!((SPLIT_LIST_MIN_WIDTH..=max).contains(&w));
        }

        #[test]
        fn the_width_never_shrinks_as_the_window_grows(
            a in any::<u32>(),
            b in any::<u32>(),
            max in any::<u32>(),
        ) {
            let (lo, hi) = if a <= b { (a, b) } else { (b, a) };
            prop_assert!(split_list_width(lo, max) <= split_list_width(hi, max));
        }

        #[test]
        fn the_content_keeps_its_minimum_while_the_list_can_give_way(
            window in 0u32..10_000,
            max in 240u32..1000,
        ) {
            let list = split_list_width(window, max);
            if list > SPLIT_LIST_MIN_WIDTH {
                prop_assert!(window - SPLIT_RAIL_WIDTH - list >= SPLIT_CONTENT_MIN_WIDTH);
            }
        }

        #[test]
        fn the_width_is_never_below_the_minimum(window in any::<u32>(), max in any::<u32>()) {
            prop_assert!(split_list_width(window, max) >= SPLIT_LIST_MIN_WIDTH);
        }
    }
}
