// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! The one error type of the crate, with stable kebab-case codes.

use thiserror::Error;

/// Why an export step was refused. [`ExportError::code`] is stable and is
/// what the clients branch on; the message is for logs.
#[derive(Debug, Clone, PartialEq, Eq, Error)]
pub enum ExportError {
    /// An entry path was empty.
    #[error("entry path is empty")]
    PathEmpty,
    /// An entry path started with `/` or named a drive.
    #[error("entry path is absolute")]
    PathAbsolute,
    /// An entry path had an empty, `.` or `..` segment, or ended with `/`.
    #[error("entry path has an empty, `.` or `..` segment")]
    PathDotSegment,
    /// An entry path held a backslash, a colon, NUL or another control
    /// character.
    #[error("entry path holds a character that is not allowed")]
    PathBadCharacter,
    /// An entry path is longer than a ZIP name can be (65535 bytes).
    #[error("entry path is too long")]
    PathTooLong,
    /// An entry path equals an earlier one, compared without case.
    #[error("entry path was already used")]
    PathDuplicate,
    /// An entry was begun while another was still open.
    #[error("an entry is already open")]
    EntryOpen,
    /// Data or an end was given with no entry open.
    #[error("no entry is open")]
    NoEntryOpen,
    /// The archive was already finished.
    #[error("the archive is finished")]
    Finished,
    /// A size or offset would exceed what ZIP64 can record.
    #[error("archive size overflow")]
    SizeOverflow,
    /// The conversation JSON is larger than [`crate::MAX_CHAT_JSON_BYTES`].
    #[error("conversation JSON is too large")]
    ChatJsonTooLarge,
    /// The conversation JSON does not match the schema.
    #[error("conversation JSON is invalid: {0}")]
    ChatJsonInvalid(String),
    /// The conversation holds more than [`crate::MAX_CHAT_MESSAGES`]
    /// messages.
    #[error("conversation has too many messages")]
    TooManyMessages,
}

impl ExportError {
    /// The stable kebab-case code of this refusal.
    #[must_use]
    pub const fn code(&self) -> &'static str {
        match self {
            Self::PathEmpty => "path-empty",
            Self::PathAbsolute => "path-absolute",
            Self::PathDotSegment => "path-dot-segment",
            Self::PathBadCharacter => "path-bad-character",
            Self::PathTooLong => "path-too-long",
            Self::PathDuplicate => "path-duplicate",
            Self::EntryOpen => "entry-open",
            Self::NoEntryOpen => "no-entry-open",
            Self::Finished => "finished",
            Self::SizeOverflow => "size-overflow",
            Self::ChatJsonTooLarge => "chat-json-too-large",
            Self::ChatJsonInvalid(_) => "chat-json-invalid",
            Self::TooManyMessages => "too-many-messages",
        }
    }
}
