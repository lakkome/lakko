// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! Which held profile a peer carries back to a person after a key reset
//! ([ADR-0101] section 8).
//!
//! After a reset the person's new device holds no display name. A peer that
//! accepted the reset posts into the successor conversation (and into a
//! channel return) the profile envelope it holds for the person, signed by
//! one of the person's retired keys, and the reset device adopts it only
//! when it verifies under the ONE previous key the device knows: a reset runs
//! on a device without keys, which reads only the immediately previous key
//! from the directory.
//!
//! Until 2026-11-29 every client carried the envelope with the newest stamp
//! across all retired keys and broke a tie by input order. An adopted
//! profile keeps its original stamp, so after two or more resets the same
//! stamp is held under several retired keys; the tie then picked a key by
//! base64 order (iOS, Android) or the oldest one (web), and the reset device
//! dropped every envelope that was not signed by its previous key. The name
//! never came back.
//!
//! The rule here: walk the retired keys from the most recently retired to the
//! oldest and carry the first one holding an envelope with a stamp above 0.
//! The most recently retired key is the key the reset device records as
//! previous, so whenever the peer holds a named envelope under it, that is
//! the one carried. A stamp of 0 is a profile that was never set (a reset
//! device's nameless placeholder) and is never carried.
//!
//! [ADR-0101]: ../../../docs/adr/0101-reaching-a-reset-account.md

/// One retired key of a person and the stamp of the profile envelope this
/// device holds under it.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RetiredProfile {
    /// The retired account key.
    pub key: [u8; 32],
    /// `updated_at_ms` of the envelope held under `key`; `None` when none is
    /// held.
    pub stamp: Option<u64>,
}

/// The index into `retired_oldest_first` of the envelope to carry, or `None`.
///
/// `retired_oldest_first` lists the person's retired keys in the order they
/// were retired, oldest first (the order of the pin's superseded-key list).
/// The walk starts at the last entry and takes the first one holding an
/// envelope with a stamp above 0.
#[must_use]
pub fn carried_profile_index(retired_oldest_first: &[RetiredProfile]) -> Option<usize> {
    retired_oldest_first
        .iter()
        .rposition(|r| r.stamp.is_some_and(|s| s > 0))
}

/// The retired key whose held envelope to carry, or `None`
/// ([`carried_profile_index`]'s entry, by key).
#[must_use]
pub fn carried_profile_key(retired_oldest_first: &[RetiredProfile]) -> Option<[u8; 32]> {
    carried_profile_index(retired_oldest_first).map(|i| retired_oldest_first[i].key)
}

#[cfg(test)]
mod tests {
    use super::*;
    use proptest::prelude::*;

    const fn held(key: u8, stamp: Option<u64>) -> RetiredProfile {
        RetiredProfile {
            key: [key; 32],
            stamp,
        }
    }

    #[test]
    fn equal_stamps_carry_the_most_recently_retired_key() {
        // Eve after reset 3: the same stamp under key0, key1 and key2.
        let retired = [held(0, Some(100)), held(1, Some(100)), held(2, Some(100))];
        assert_eq!(carried_profile_key(&retired), Some([2; 32]));
        assert_eq!(carried_profile_index(&retired), Some(2));
    }

    #[test]
    fn recency_of_retirement_beats_a_newer_stamp() {
        let retired = [held(0, Some(900)), held(1, Some(100))];
        assert_eq!(carried_profile_key(&retired), Some([1; 32]));
    }

    #[test]
    fn a_missing_or_unset_envelope_is_passed_over() {
        let retired = [
            held(0, Some(50)),
            held(1, Some(70)),
            held(2, Some(0)),
            held(3, None),
        ];
        assert_eq!(carried_profile_key(&retired), Some([1; 32]));
        assert_eq!(
            carried_profile_key(&[held(0, None), held(1, Some(0))]),
            None
        );
        assert_eq!(carried_profile_key(&[]), None);
    }

    fn entries() -> impl Strategy<Value = Vec<RetiredProfile>> {
        proptest::collection::vec(
            (any::<[u8; 32]>(), proptest::option::of(0u64..5))
                .prop_map(|(key, stamp)| RetiredProfile { key, stamp }),
            0..12,
        )
    }

    proptest! {
        #[test]
        fn the_carried_entry_is_the_last_one_with_a_set_stamp(retired in entries()) {
            let out = carried_profile_index(&retired);
            if let Some(i) = out {
                prop_assert!(retired[i].stamp.is_some_and(|s| s > 0));
                prop_assert!(retired[i + 1..].iter().all(|r| r.stamp.is_none_or(|s| s == 0)));
                prop_assert_eq!(carried_profile_key(&retired), Some(retired[i].key));
            } else {
                prop_assert!(retired.iter().all(|r| r.stamp.is_none_or(|s| s == 0)));
                prop_assert_eq!(carried_profile_key(&retired), None);
            }
        }

        #[test]
        fn older_entries_never_change_the_choice_once_a_newer_one_qualifies(
            older in entries(), newer in entries(),
        ) {
            let mut all = older.clone();
            all.extend(newer.iter().copied());
            if let Some(i) = carried_profile_index(&newer) {
                prop_assert_eq!(carried_profile_index(&all), Some(older.len() + i));
            }
        }
    }
}
