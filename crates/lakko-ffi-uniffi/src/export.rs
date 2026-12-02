// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! UniFFI exposure of `lakko-export` ("Export my data",
//! `docs/ux/settings.md` section 9): the streaming ZIP writer, the file
//! names, the readable chat page and the README, so every client writes the
//! same archive.
//!
//! Refusals are [`FfiError::Export`] with the message `"<code>: <reason>"`,
//! the frozen kebab codes of `lakko_export::ExportError` (`path-duplicate`,
//! `entry-open`, `chat-json-invalid`, ...).

use std::sync::{Arc, Mutex, MutexGuard, PoisonError};

use lakko_export::{
    chat_entry_stem as rust_chat_entry_stem, readme_text as rust_readme_text,
    render_chat_html as rust_render_chat_html, safe_file_name as rust_safe_file_name,
    ExportArchive as RustExportArchive, ExportError, ExportParts as RustExportParts,
};

use crate::FfiError;

fn export_error(e: &ExportError) -> FfiError {
    FfiError::Export(format!("{}: {e}", e.code()))
}

/// A streaming ZIP writer. For each entry: write the bytes
/// [`ExportArchive::begin_entry`] returns, then the entry's data while
/// passing every chunk to [`ExportArchive::update`], then the bytes
/// [`ExportArchive::end_entry`] returns. Last, write what
/// [`ExportArchive::finish`] returns. The client writes exactly these bytes,
/// in this order, to the file. Thread-safe.
#[derive(uniffi::Object)]
pub struct ExportArchive {
    inner: Mutex<RustExportArchive>,
}

impl ExportArchive {
    /// No method panics while holding the lock, so a poisoned lock still
    /// guards a consistent writer.
    fn state(&self) -> MutexGuard<'_, RustExportArchive> {
        self.inner.lock().unwrap_or_else(PoisonError::into_inner)
    }
}

#[uniffi::export]
impl ExportArchive {
    /// A new, empty archive.
    #[uniffi::constructor]
    #[must_use]
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            inner: Mutex::new(RustExportArchive::new()),
        })
    }

    /// Begin the entry `path` (`/`-separated, relative) modified at
    /// `modified_unix_ms`. Returns its local header.
    ///
    /// # Errors
    ///
    /// [`FfiError::Export`]: a refused path, an entry already open, or a
    /// finished archive.
    pub fn begin_entry(&self, path: String, modified_unix_ms: i64) -> Result<Vec<u8>, FfiError> {
        self.state()
            .begin_entry(&path, modified_unix_ms)
            .map_err(|e| export_error(&e))
    }

    /// Account for `chunk`, the next bytes of the open entry, which the
    /// client writes itself.
    ///
    /// # Errors
    ///
    /// [`FfiError::Export`]: no entry open, or a finished archive.
    pub fn update(&self, chunk: Vec<u8>) -> Result<(), FfiError> {
        self.state().update(&chunk).map_err(|e| export_error(&e))
    }

    /// End the open entry. Returns its data descriptor.
    ///
    /// # Errors
    ///
    /// [`FfiError::Export`]: no entry open, or a finished archive.
    pub fn end_entry(&self) -> Result<Vec<u8>, FfiError> {
        self.state().end_entry().map_err(|e| export_error(&e))
    }

    /// Finish the archive. Returns the central directory and end records,
    /// the last bytes of the file.
    ///
    /// # Errors
    ///
    /// [`FfiError::Export`]: an entry still open, or already finished.
    pub fn finish(&self) -> Result<Vec<u8>, FfiError> {
        self.state().finish().map_err(|e| export_error(&e))
    }

    /// Bytes written so far, by the count of what this writer returned and
    /// was given.
    #[must_use]
    pub fn bytes_written(&self) -> u64 {
        self.state().bytes_written()
    }
}

/// Which parts the person ticked. The account details are always in the file.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
#[allow(clippy::struct_excessive_bools)] // One switch per checkbox of the screen.
pub struct ExportParts {
    /// Name, username and photo.
    pub profile: bool,
    /// The contacts.
    pub contacts: bool,
    /// The messages of chats, groups and channels.
    pub chats: bool,
    /// The attachments of those messages.
    pub media: bool,
    /// Folders, pins, mutes, archive, blocked people, who can find me.
    pub settings: bool,
}

impl From<ExportParts> for RustExportParts {
    fn from(p: ExportParts) -> Self {
        Self {
            profile: p.profile,
            contacts: p.contacts,
            chats: p.chats,
            media: p.media,
            settings: p.settings,
        }
    }
}

/// `title` made safe as one file-name segment of at most `max_chars`
/// characters (`/ \ : * ? " < > |` and control characters become `_`,
/// leading and trailing dots and spaces become `_`, never empty).
#[uniffi::export]
#[must_use]
pub fn export_safe_file_name(title: String, max_chars: u32) -> String {
    rust_safe_file_name(&title, usize::try_from(max_chars).unwrap_or(usize::MAX))
}

/// The file stem of the `index_1based`-th conversation: `<n>-<safe title>`.
#[uniffi::export]
#[must_use]
pub fn export_chat_entry_stem(index_1based: u32, title: String) -> String {
    rust_chat_entry_stem(usize::try_from(index_1based).unwrap_or(usize::MAX), &title)
}

/// The readable HTML page of one conversation, from the conversation JSON
/// the client also writes; `index_1based` is its media folder number.
///
/// # Errors
///
/// [`FfiError::Export`]: `chat-json-too-large`, `chat-json-invalid` or
/// `too-many-messages`.
#[uniffi::export]
pub fn export_render_chat_html(
    chat_json: String,
    index_1based: u32,
    media_present: bool,
) -> Result<String, FfiError> {
    rust_render_chat_html(&chat_json, index_1based, media_present).map_err(|e| export_error(&e))
}

/// The text of the archive's `README.txt`.
#[uniffi::export]
#[must_use]
pub fn export_readme(export_date_iso: String, app_version: String, parts: ExportParts) -> String {
    rust_readme_text(&export_date_iso, &app_version, &parts.into())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn an_archive_is_written_through_the_object() {
        let zip = ExportArchive::new();
        let mut file = zip.begin_entry("README.txt".into(), 0).unwrap();
        zip.update(b"hi".to_vec()).unwrap();
        file.extend_from_slice(b"hi");
        file.extend(zip.end_entry().unwrap());
        file.extend(zip.finish().unwrap());
        assert_eq!(zip.bytes_written(), file.len() as u64);
        let err = zip.finish().unwrap_err();
        assert!(matches!(err, FfiError::Export(ref m) if m.starts_with("finished: ")));
    }

    #[test]
    fn names_page_and_readme_cross_the_boundary() {
        assert_eq!(export_safe_file_name("a/b".into(), 40), "a_b");
        assert_eq!(export_chat_entry_stem(2, "x".into()), "2-x");
        let html = export_render_chat_html(
            r#"{"title":"t","messages":[{"id":1,"sent_at":"s","author":"a","text":"<b>"}]}"#.into(),
            1,
            false,
        )
        .unwrap();
        assert!(html.contains("&lt;b&gt;"));
        assert!(matches!(
            export_render_chat_html("x".into(), 1, false),
            Err(FfiError::Export(ref m)) if m.starts_with("chat-json-invalid: ")
        ));
        let readme = export_readme(
            "2026-12-02".into(),
            "1".into(),
            ExportParts {
                profile: false,
                contacts: true,
                chats: false,
                media: false,
                settings: false,
            },
        );
        assert!(readme.contains("contacts.json"));
    }
}
