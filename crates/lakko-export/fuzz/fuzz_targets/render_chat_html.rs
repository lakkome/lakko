// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! Fuzz target - `render_chat_html` (docs/ux/settings.md section 9.3).
//!
//! The conversation JSON is built by the client from messages other people
//! wrote. Asserted, not merely exercised:
//!
//! 1. Parsing and rendering never panic, on arbitrary text and with or
//!    without media.
//! 2. A rendered page carries no `<script` and no `<iframe`: every piece of
//!    text is escaped.
//!
//! The input is also fed as the text of one message of a valid
//! conversation, so the renderer sees arbitrary strings even when the
//! fuzzer has not found the JSON shape.

#![no_main]

use libfuzzer_sys::fuzz_target;

fn check(html: &str) {
    let lower = html.to_ascii_lowercase();
    assert!(!lower.contains("<script"));
    assert!(!lower.contains("<iframe"));
}

fuzz_target!(|data: &[u8]| {
    let Ok(text) = std::str::from_utf8(data) else {
        return;
    };
    for media in [false, true] {
        if let Ok(html) = lakko_export::render_chat_html(text, 1, media) {
            check(&html);
        }
    }
    let quoted = json_string(text);
    let json = format!(
        "{{\"title\":{quoted},\"messages\":[{{\"id\":{quoted},\"sent_at\":{quoted},\
         \"author\":{quoted},\"text\":{quoted},\"forwarded_from\":{quoted},\
         \"reactions\":{{{quoted}:1}},\"attachments\":[{{\"file\":{quoted},\
         \"mime\":{quoted},\"size\":1}}]}}]}}"
    );
    let html = lakko_export::render_chat_html(&json, 7, true).expect("a valid conversation renders");
    check(&html);
});

/// `text` as a JSON string literal.
fn json_string(text: &str) -> String {
    let mut out = String::with_capacity(text.len() + 2);
    out.push('"');
    for c in text.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            c if u32::from(c) < 0x20 => out.push_str(&format!("\\u{:04x}", u32::from(c))),
            c => out.push(c),
        }
    }
    out.push('"');
    out
}
