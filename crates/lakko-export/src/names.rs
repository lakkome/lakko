// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! File names inside the export archive.
//!
//! A conversation title or an attachment's name is chosen by people, so it
//! is made safe before it becomes a file name: on Windows, macOS and Linux,
//! and inside the archive (where [`crate::ExportArchive`] refuses a path it
//! cannot hold).

/// How many characters of a conversation title a chat file name keeps
/// (`docs/ux/settings.md` section 9.3).
pub const CHAT_TITLE_MAX_CHARS: usize = 40;

/// The name used when nothing of the input survives.
const FALLBACK: &str = "chat";

/// Names Windows reserves for devices, whatever the extension.
const WINDOWS_RESERVED: [&str; 22] = [
    "con", "prn", "aux", "nul", "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8",
    "com9", "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9",
];

/// `title` made safe as one file-name segment, at most `max_chars` Unicode
/// scalars long:
///
/// - `/ \ : * ? " < > |` and control characters become `_`;
/// - the text is cut to `max_chars` scalars;
/// - dots and spaces at the start and at the end become `_` (Windows drops
///   trailing ones, a leading dot hides the file elsewhere, and `.` / `..`
///   are not names);
/// - a name Windows reserves for a device (`CON`, `nul.txt`, `COM1`, ...)
///   gets a leading `_`;
/// - an empty result is `chat`.
///
/// The fallback and the reserved-name prefix may make the result one
/// character longer than `max_chars`; a caller that needs a hard bound passes
/// one less.
#[must_use]
pub fn safe_file_name(title: &str, max_chars: usize) -> String {
    let mapped: Vec<char> = title
        .chars()
        .map(|c| {
            if c.is_control() || matches!(c, '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|') {
                '_'
            } else {
                c
            }
        })
        .take(max_chars)
        .collect();
    let mut chars = mapped;
    for c in &mut chars {
        if *c == '.' || *c == ' ' {
            *c = '_';
        } else {
            break;
        }
    }
    for c in chars.iter_mut().rev() {
        if *c == '.' || *c == ' ' {
            *c = '_';
        } else {
            break;
        }
    }
    let mut name: String = chars.into_iter().collect();
    if name.is_empty() {
        return FALLBACK.to_owned();
    }
    let stem = name.split('.').next().unwrap_or("").to_ascii_lowercase();
    if WINDOWS_RESERVED.contains(&stem.as_str()) {
        name.insert(0, '_');
    }
    name
}

/// The file stem of the `index_1based`-th conversation: `<n>-<safe title>`,
/// the title cut to [`CHAT_TITLE_MAX_CHARS`]. The number keeps two
/// conversations with the same title apart.
#[must_use]
pub fn chat_entry_stem(index_1based: usize, title: &str) -> String {
    format!(
        "{index_1based}-{}",
        safe_file_name(title, CHAT_TITLE_MAX_CHARS)
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use proptest::prelude::*;

    #[test]
    fn unsafe_characters_become_underscores() {
        assert_eq!(
            safe_file_name("a/b\\c:d*e?f\"g<h>i|j", 40),
            "a_b_c_d_e_f_g_h_i_j"
        );
        assert_eq!(safe_file_name("tab\there\nnew", 40), "tab_here_new");
        assert_eq!(safe_file_name("  .hidden. ", 40), "___hidden__");
        assert_eq!(safe_file_name("..", 40), "__");
        assert_eq!(safe_file_name("", 40), "chat");
        assert_eq!(safe_file_name("anything", 0), "chat");
        assert_eq!(safe_file_name("CON", 40), "_CON");
        assert_eq!(safe_file_name("nul.txt", 40), "_nul.txt");
        assert_eq!(safe_file_name("Console", 40), "Console");
        assert_eq!(safe_file_name("Семья 👨‍👩‍👧", 40), "Семья 👨‍👩‍👧");
    }

    #[test]
    fn titles_are_cut_by_scalars() {
        let long = "ж".repeat(100);
        assert_eq!(safe_file_name(&long, 40).chars().count(), 40);
        assert_eq!(chat_entry_stem(3, "Anna / Bob"), "3-Anna _ Bob");
        // A cut that ends on a space does not leave a trailing space.
        assert_eq!(safe_file_name("abc def", 4), "abc_");
    }

    proptest! {
        #[test]
        fn a_safe_name_is_always_one_archive_segment(title in ".*", max in 0usize..60) {
            let name = safe_file_name(&title, max);
            prop_assert!(!name.is_empty());
            prop_assert!(name.chars().count() <= max.max(4) + 1);
            prop_assert!(!name.chars().any(|c| c.is_control()
                || matches!(c, '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|')));
            prop_assert!(!name.starts_with(['.', ' ']) && !name.ends_with(['.', ' ']));
            prop_assert!(name != "." && name != "..");
            // It is accepted by the archive as a path segment.
            let mut zip = crate::ExportArchive::new();
            let path = format!("media/1/{name}");
            prop_assert!(zip.begin_entry(&path, 0).is_ok());
        }
    }
}
