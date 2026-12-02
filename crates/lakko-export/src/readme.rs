// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! The archive's `README.txt`.

use std::fmt::Write as _;

/// Which parts the person ticked (`docs/ux/settings.md` section 9.1). The
/// account details held by the server are always in the file.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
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

/// The plain English text of `README.txt`: the export date, the app version,
/// one line per file or folder present, and the note that only what this
/// device holds is exported. Line breaks and other control characters in
/// `export_date_iso` and `app_version` become spaces.
#[must_use]
pub fn readme_text(export_date_iso: &str, app_version: &str, parts: &ExportParts) -> String {
    let mut out = String::new();
    out.push_str("Lakko data export\n=================\n\n");
    let _ = writeln!(out, "Exported: {}", one_line(export_date_iso));
    let _ = writeln!(out, "App version: {}\n", one_line(app_version));
    out.push_str(
        "This file was made on the device that exported it, from what that device holds.\n\
         Lakko's servers cannot read your messages, so they are not part of the server's copy.\n\n",
    );
    out.push_str("What is in this archive\n-----------------------\n\n");
    out.push_str("README.txt             This file.\n");
    out.push_str(
        "account.json           The account details held by Lakko's server: when the account\n                       was made, passkeys, authenticator.\n",
    );
    if parts.profile {
        out.push_str(
            "profile.json           Your name, username and the file name of your photo.\n",
        );
        out.push_str("profile/               Your profile photo, if you have one.\n");
    }
    if parts.contacts {
        out.push_str(
            "contacts.json          The people in your contacts, with the names you gave them.\n",
        );
    }
    if parts.settings {
        out.push_str(
            "settings.json          Folders, pins, mutes, archive, blocked people and who can\n                       find you.\n",
        );
    }
    if parts.chats {
        out.push_str(
            "chats/index.json       One entry per conversation: its number, kind, title and\n                       file names.\n",
        );
        out.push_str("chats/<n>-<title>.json The messages of conversation <n>, oldest first.\n");
        out.push_str("chats/<n>-<title>.html The same conversation, readable in a web browser.\n");
    }
    if parts.media {
        out.push_str(
            "media/<n>/             The photos, videos and files of conversation <n>. Files the\n                       server no longer keeps are listed as gone and are not here.\n",
        );
    }
    out.push_str(
        "\nTimes are in UTC, written as ISO 8601 (for example 2026-12-02T13:45:30Z).\n\n\
         Only what this device holds is exported: messages from before this device joined\n\
         a conversation are not in the file unless the device received them. Deleted\n\
         messages are left out.\n",
    );
    out
}

fn one_line(text: &str) -> String {
    text.chars()
        .map(|c| if c.is_control() { ' ' } else { c })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_readme_lists_only_what_was_ticked() {
        let parts = ExportParts {
            profile: true,
            chats: true,
            ..ExportParts::default()
        };
        let text = readme_text("2026-12-02T13:45:30Z", "1.0 (7)\nx", &parts);
        assert!(text.contains("Exported: 2026-12-02T13:45:30Z\n"));
        assert!(text.contains("App version: 1.0 (7) x\n"));
        assert!(text.contains("account.json"));
        assert!(text.contains("profile.json"));
        assert!(text.contains("chats/index.json"));
        assert!(!text.contains("contacts.json"));
        assert!(!text.contains("media/<n>/"));
        assert!(!text.contains("settings.json"));
        assert!(text.contains("Only what this device holds is exported"));
        assert!(text.is_ascii());
    }
}
