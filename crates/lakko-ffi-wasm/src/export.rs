// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! wasm-bindgen exposure of `lakko-export` ("Export my data",
//! `docs/ux/settings.md` section 9), the mirror of
//! `lakko-ffi-uniffi::export`: the streaming ZIP writer, the file names, the
//! readable chat page and the README.
//!
//! A refusal throws an `Error` whose `exportError` property is the frozen
//! kebab code of `lakko_export::ExportError` (`"path-duplicate"`,
//! `"entry-open"`, `"chat-json-invalid"`, ...).

use lakko_export::{
    chat_entry_stem as rust_chat_entry_stem, readme_text as rust_readme_text,
    render_chat_html as rust_render_chat_html, safe_file_name as rust_safe_file_name,
    ExportArchive as RustExportArchive, ExportError, ExportParts as RustExportParts,
};
use wasm_bindgen::prelude::*;

use crate::contacts::coded_error;

fn export_error(e: &ExportError) -> JsValue {
    coded_error(&e.to_string(), "exportError", e.code())
}

/// A JavaScript millisecond time (`Date.now()`) as whole milliseconds; NaN
/// and infinities read as 0.
#[allow(clippy::cast_possible_truncation)] // Clamped to the i64 range first.
fn js_ms(ms: f64) -> i64 {
    if ms.is_finite() {
        ms.clamp(-9.0e18, 9.0e18) as i64
    } else {
        0
    }
}

/// A streaming ZIP writer. For each entry: write the bytes `beginEntry`
/// returns, then the entry's data while passing every chunk to `update`,
/// then the bytes `endEntry` returns. Last, write what `finish` returns.
/// The client writes exactly these bytes, in this order, to the file.
#[wasm_bindgen(js_name = ExportArchive)]
#[derive(Debug, Default)]
pub struct ExportArchive {
    inner: RustExportArchive,
}

#[wasm_bindgen(js_class = ExportArchive)]
impl ExportArchive {
    /// A new, empty archive.
    #[wasm_bindgen(constructor)]
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    /// Begin the entry `path` (`/`-separated, relative) modified at
    /// `modifiedUnixMs` (`Date.now()` form). Returns its local header.
    ///
    /// # Errors
    ///
    /// Throws with an `exportError` code: a refused path, an entry already
    /// open, or a finished archive.
    #[wasm_bindgen(js_name = beginEntry)]
    pub fn begin_entry(&mut self, path: &str, modified_unix_ms: f64) -> Result<Vec<u8>, JsValue> {
        self.inner
            .begin_entry(path, js_ms(modified_unix_ms))
            .map_err(|e| export_error(&e))
    }

    /// Account for `chunk`, the next bytes of the open entry, which the
    /// caller writes itself.
    ///
    /// # Errors
    ///
    /// Throws with an `exportError` code: no entry open, or finished.
    pub fn update(&mut self, chunk: &[u8]) -> Result<(), JsValue> {
        self.inner.update(chunk).map_err(|e| export_error(&e))
    }

    /// End the open entry. Returns its data descriptor.
    ///
    /// # Errors
    ///
    /// Throws with an `exportError` code: no entry open, or finished.
    #[wasm_bindgen(js_name = endEntry)]
    pub fn end_entry(&mut self) -> Result<Vec<u8>, JsValue> {
        self.inner.end_entry().map_err(|e| export_error(&e))
    }

    /// Finish the archive. Returns the central directory and end records,
    /// the last bytes of the file.
    ///
    /// # Errors
    ///
    /// Throws with an `exportError` code: an entry still open, or already
    /// finished.
    pub fn finish(&mut self) -> Result<Vec<u8>, JsValue> {
        self.inner.finish().map_err(|e| export_error(&e))
    }

    /// Bytes written so far (exact below 2^53).
    #[wasm_bindgen(getter, js_name = bytesWritten)]
    #[must_use]
    #[allow(clippy::cast_precision_loss)] // An archive is far below 2^53 bytes.
    pub fn bytes_written(&self) -> f64 {
        self.inner.bytes_written() as f64
    }
}

/// Which parts the person ticked. The account details are always in the file.
#[wasm_bindgen(js_name = ExportParts)]
#[derive(Debug, Clone, Copy)]
#[allow(clippy::struct_excessive_bools)] // One switch per checkbox of the screen.
pub struct ExportParts {
    profile: bool,
    contacts: bool,
    chats: bool,
    media: bool,
    settings: bool,
}

#[wasm_bindgen(js_class = ExportParts)]
impl ExportParts {
    /// The ticked parts, in the screen's order.
    #[wasm_bindgen(constructor)]
    #[must_use]
    #[allow(clippy::fn_params_excessive_bools)] // One per checkbox.
    pub fn new(profile: bool, contacts: bool, chats: bool, media: bool, settings: bool) -> Self {
        Self {
            profile,
            contacts,
            chats,
            media,
            settings,
        }
    }
}

impl From<&ExportParts> for RustExportParts {
    fn from(p: &ExportParts) -> Self {
        Self {
            profile: p.profile,
            contacts: p.contacts,
            chats: p.chats,
            media: p.media,
            settings: p.settings,
        }
    }
}

/// `title` made safe as one file-name segment of at most `maxChars`
/// characters.
#[wasm_bindgen(js_name = exportSafeFileName)]
#[must_use]
pub fn export_safe_file_name(title: &str, max_chars: u32) -> String {
    rust_safe_file_name(title, usize::try_from(max_chars).unwrap_or(usize::MAX))
}

/// The file stem of the `index1based`-th conversation: `<n>-<safe title>`.
#[wasm_bindgen(js_name = exportChatEntryStem)]
#[must_use]
pub fn export_chat_entry_stem(index_1based: u32, title: &str) -> String {
    rust_chat_entry_stem(usize::try_from(index_1based).unwrap_or(usize::MAX), title)
}

/// The readable HTML page of one conversation, from the conversation JSON
/// the caller also writes; `index1based` is its media folder number.
///
/// # Errors
///
/// Throws with an `exportError` code: `chat-json-too-large`,
/// `chat-json-invalid` or `too-many-messages`.
#[wasm_bindgen(js_name = exportRenderChatHtml)]
pub fn export_render_chat_html(
    chat_json: &str,
    index_1based: u32,
    media_present: bool,
) -> Result<String, JsValue> {
    rust_render_chat_html(chat_json, index_1based, media_present).map_err(|e| export_error(&e))
}

/// The text of the archive's `README.txt`.
#[wasm_bindgen(js_name = exportReadme)]
#[must_use]
pub fn export_readme(export_date_iso: &str, app_version: &str, parts: &ExportParts) -> String {
    rust_readme_text(export_date_iso, app_version, &parts.into())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn an_archive_is_written_through_the_class() {
        let mut zip = ExportArchive::new();
        let mut file = zip.begin_entry("README.txt", 1.5e12).unwrap();
        zip.update(b"hi").unwrap();
        file.extend_from_slice(b"hi");
        file.extend(zip.end_entry().unwrap());
        file.extend(zip.finish().unwrap());
        #[allow(clippy::cast_precision_loss)]
        let len = file.len() as f64;
        assert!((zip.bytes_written() - len).abs() < f64::EPSILON);
        assert_eq!(export_safe_file_name("a:b", 40), "a_b");
        assert_eq!(export_chat_entry_stem(1, "x"), "1-x");
        assert!(export_readme(
            "d",
            "v",
            &ExportParts::new(true, false, false, false, false)
        )
        .contains("profile.json"));
        assert_eq!(js_ms(f64::NAN), 0);
        assert_eq!(js_ms(1.0e30), 9_000_000_000_000_000_000);
    }
}
