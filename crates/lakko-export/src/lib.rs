// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

#![forbid(unsafe_code)]
#![warn(missing_docs)]

//! Selective data export ("Export my data", `docs/ux/settings.md` section 9).
//!
//! Every client must produce the same archive, so the parts that decide its
//! bytes live here once. The client gathers the data from its own stores and
//! streams bytes to a file the person chose; this crate only formats:
//!
//! - [`archive`] - [`ExportArchive`], a streaming ZIP writer: STORE only,
//!   UTF-8 names, a data descriptor after each entry so nothing needs to be
//!   known in advance, and ZIP64 records whenever a size, an offset or the
//!   entry count needs them.
//! - [`names`] - [`safe_file_name`] and [`chat_entry_stem`]: the file names
//!   the archive uses.
//! - [`chat_html`] - [`render_chat_html`], the readable page of one
//!   conversation, built from the conversation JSON the client also writes
//!   (schema: [`ChatExport`]).
//! - [`readme`] - [`readme_text`], the archive's `README.txt`.
//!
//! Nothing here does I/O, holds a key or reaches a server.

pub mod archive;
pub mod chat_html;
mod error;
pub mod names;
pub mod readme;

#[cfg(test)]
mod zip_test_reader;

pub use archive::ExportArchive;
pub use chat_html::{
    render_chat_html, ChatExport, ExportAttachment, ExportMessage, MessageId, MAX_CHAT_JSON_BYTES,
    MAX_CHAT_MESSAGES,
};
pub use error::ExportError;
pub use names::{chat_entry_stem, safe_file_name, CHAT_TITLE_MAX_CHARS};
pub use readme::{readme_text, ExportParts};
