// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! One conversation as JSON and as a readable page.
//!
//! The client writes `chats/<n>-<title>.json` in the schema below
//! ([`ChatExport`], `docs/ux/settings.md` section 9.3) and passes the same
//! text to [`render_chat_html`] for `chats/<n>-<title>.html`. The page is
//! self-contained: no script, no external resource, inline CSS that follows
//! the reader's light or dark setting. Every piece of text is escaped, so a
//! message cannot add markup; media are referenced only as files of the
//! same archive (`../media/<n>/<file>`).
//!
//! Schema of one conversation:
//!
//! ```json
//! {
//!   "title": "Anna",
//!   "kind": "one_to_one",
//!   "messages": [
//!     {
//!       "id": 42,
//!       "sent_at": "2026-12-02T13:45:30Z",
//!       "author": "Anna",
//!       "author_is_me": false,
//!       "text": "Hi",
//!       "reply_to": 41,
//!       "forwarded_from": "Bob",
//!       "edited": false,
//!       "reactions": { "👍": 2 },
//!       "attachments": [
//!         { "file": "photo.jpg", "mime": "image/jpeg", "size": 123456 },
//!         { "mime": "video/mp4", "size": 99, "gone": true }
//!       ]
//!     },
//!     { "id": 43, "sent_at": "2026-12-02T14:00:00Z", "author": "",
//!       "author_is_me": false, "kind": "call", "line": "Missed call" }
//!   ]
//! }
//! ```
//!
//! `kind` at the top is `one_to_one`, `group` or `channel` (printed only).
//! `id` and `reply_to` are a number or a string. Everything but `id`,
//! `sent_at` and `author` may be left out. A message with `kind` set is a
//! service row (a join, a call), shown as its `line`. Unknown fields are
//! ignored, so the JSON may carry more than the page shows.

use std::collections::BTreeMap;
use std::fmt::Write as _;

use serde::{Deserialize, Serialize};

use crate::error::ExportError;

/// The largest conversation JSON [`render_chat_html`] reads, in bytes.
/// Chosen, not measured: well above a long conversation's text, and small
/// enough that the page built from it fits in memory on a phone.
pub const MAX_CHAT_JSON_BYTES: usize = 128 * 1024 * 1024;

/// The most messages [`render_chat_html`] reads in one conversation. Chosen,
/// not measured.
pub const MAX_CHAT_MESSAGES: usize = 1_000_000;

/// One conversation of the export.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ChatExport {
    /// The conversation's title as shown on this device.
    pub title: String,
    /// `one_to_one`, `group` or `channel`.
    #[serde(default)]
    pub kind: String,
    /// The messages, oldest first.
    #[serde(default)]
    pub messages: Vec<ExportMessage>,
}

/// A message id: the clients' ids are numbers, a channel cursor may be sent
/// as a string.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(untagged)]
pub enum MessageId {
    /// A numeric id.
    Number(i64),
    /// A textual id.
    Text(String),
}

impl MessageId {
    fn as_text(&self) -> String {
        match self {
            Self::Number(n) => n.to_string(),
            Self::Text(s) => s.clone(),
        }
    }
}

/// One message (or service row) of a conversation.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ExportMessage {
    /// The message id within the conversation.
    pub id: MessageId,
    /// When it was sent, ISO 8601 UTC.
    pub sent_at: String,
    /// The author's display name.
    pub author: String,
    /// Whether this device's account wrote it.
    #[serde(default)]
    pub author_is_me: bool,
    /// The text, empty when there is none.
    #[serde(default)]
    pub text: String,
    /// The id of the message this one answers.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reply_to: Option<MessageId>,
    /// The original author's name of a forwarded message.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub forwarded_from: Option<String>,
    /// Whether the message was edited.
    #[serde(default)]
    pub edited: bool,
    /// Emoji to count.
    #[serde(default)]
    pub reactions: BTreeMap<String, u64>,
    /// The attachments.
    #[serde(default)]
    pub attachments: Vec<ExportAttachment>,
    /// For a service row: what it is (`join`, `call`, ...).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub kind: Option<String>,
    /// For a service row: its line, as the conversation shows it.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub line: Option<String>,
}

/// One attachment of a message.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ExportAttachment {
    /// The file name in `media/<n>/`, when the file was exported.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub file: Option<String>,
    /// The MIME type.
    #[serde(default)]
    pub mime: String,
    /// The size in bytes.
    #[serde(default)]
    pub size: u64,
    /// The server deleted the file; it is not in the archive.
    #[serde(default)]
    pub gone: bool,
}

/// Parse the conversation JSON and render it as one self-contained HTML
/// page. `index_1based` is the conversation's `<n>`, the folder of its media
/// (`media/<n>/`); `media_present` says whether media were exported, and
/// without it no attachment is linked.
///
/// # Errors
///
/// [`ExportError::ChatJsonTooLarge`], [`ExportError::ChatJsonInvalid`] or
/// [`ExportError::TooManyMessages`].
pub fn render_chat_html(
    chat_json: &str,
    index_1based: u32,
    media_present: bool,
) -> Result<String, ExportError> {
    if chat_json.len() > MAX_CHAT_JSON_BYTES {
        return Err(ExportError::ChatJsonTooLarge);
    }
    let chat: ChatExport =
        serde_json::from_str(chat_json).map_err(|e| ExportError::ChatJsonInvalid(e.to_string()))?;
    if chat.messages.len() > MAX_CHAT_MESSAGES {
        return Err(ExportError::TooManyMessages);
    }
    Ok(render(&chat, index_1based, media_present))
}

const STYLE: &str = "\
:root{color-scheme:light dark;--bg:#ffffff;--fg:#16181d;--muted:#5f6672;--bubble:#f0f2f5;--mine:#dcebff;--line:#d9dde3;--link:#1f5fbf}\
@media (prefers-color-scheme: dark){:root{--bg:#121417;--fg:#e8eaed;--muted:#9aa1ab;--bubble:#1f2328;--mine:#1d3557;--line:#2c3138;--link:#8ab4f8}}\
*{box-sizing:border-box}\
body{margin:0;background:var(--bg);color:var(--fg);font:15px/1.45 system-ui,-apple-system,'Segoe UI',Roboto,sans-serif}\
main{max-width:760px;margin:0 auto;padding:16px}\
h1{font-size:20px;margin:0 0 4px}\
.meta{color:var(--muted);font-size:13px;margin:0 0 16px}\
.m{background:var(--bubble);border-radius:12px;padding:8px 12px;margin:8px 0;max-width:90%;overflow-wrap:anywhere}\
.m.me{background:var(--mine);margin-left:auto}\
.h{font-size:13px;color:var(--muted);margin-bottom:2px}\
.h b{color:var(--fg)}\
.t{white-space:pre-wrap}\
.q,.f{font-size:13px;color:var(--muted);border-left:3px solid var(--line);padding-left:8px;margin:2px 0 4px}\
.r{font-size:13px;margin-top:4px}\
.a{margin-top:6px;font-size:13px}\
.a img,.a video{max-width:100%;height:auto;border-radius:8px;display:block}\
.s{text-align:center;color:var(--muted);font-size:13px;margin:12px 0}\
a{color:var(--link)}";

fn render(chat: &ChatExport, index_1based: u32, media_present: bool) -> String {
    let mut out = String::with_capacity(1024 + chat.messages.len() * 256);
    out.push_str("<!DOCTYPE html>\n<html>\n<head>\n<meta charset=\"utf-8\">\n");
    out.push_str("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n");
    out.push_str("<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; img-src 'self'; media-src 'self'; style-src 'unsafe-inline'\">\n");
    let _ = writeln!(out, "<title>{}</title>", escape(&chat.title));
    let _ = writeln!(out, "<style>{STYLE}</style>\n</head>\n<body>\n<main>");
    let _ = writeln!(out, "<h1 dir=\"auto\">{}</h1>", escape(&chat.title));
    let _ = writeln!(
        out,
        "<p class=\"meta\">{} &middot; {} {}</p>",
        escape(&chat.kind),
        chat.messages.len(),
        if chat.messages.len() == 1 {
            "message"
        } else {
            "messages"
        }
    );
    for message in &chat.messages {
        render_message(&mut out, message, index_1based, media_present);
    }
    out.push_str("</main>\n</body>\n</html>\n");
    out
}

fn render_message(out: &mut String, m: &ExportMessage, index_1based: u32, media_present: bool) {
    let anchor = escape(&m.id.as_text());
    if m.kind.is_some() {
        let line = m.line.as_deref().unwrap_or(&m.text);
        let _ = writeln!(
            out,
            "<div class=\"s\" id=\"m-{anchor}\" dir=\"auto\">{} &middot; <time>{}</time></div>",
            escape(line),
            escape(&m.sent_at)
        );
        return;
    }
    let _ = write!(
        out,
        "<div class=\"m{}\" id=\"m-{anchor}\">",
        if m.author_is_me { " me" } else { "" }
    );
    let _ = write!(
        out,
        "<div class=\"h\"><b dir=\"auto\">{}</b> &middot; <time>{}</time>{}</div>",
        escape(&m.author),
        escape(&m.sent_at),
        if m.edited { " &middot; edited" } else { "" }
    );
    if let Some(name) = &m.forwarded_from {
        let _ = write!(
            out,
            "<div class=\"f\" dir=\"auto\">Forwarded from {}</div>",
            escape(name)
        );
    }
    if let Some(reply) = &m.reply_to {
        let id = escape(&reply.as_text());
        let _ = write!(
            out,
            "<div class=\"q\"><a href=\"#m-{id}\">Reply to a message</a></div>"
        );
    }
    if !m.text.is_empty() {
        let _ = write!(
            out,
            "<div class=\"t\" dir=\"auto\">{}</div>",
            escape(&m.text)
        );
    }
    for attachment in &m.attachments {
        render_attachment(out, attachment, index_1based, media_present);
    }
    if !m.reactions.is_empty() {
        out.push_str("<div class=\"r\">");
        for (i, (emoji, count)) in m.reactions.iter().enumerate() {
            if i > 0 {
                out.push(' ');
            }
            let _ = write!(out, "{} {count}", escape(emoji));
        }
        out.push_str("</div>");
    }
    out.push_str("</div>\n");
}

fn render_attachment(
    out: &mut String,
    a: &ExportAttachment,
    index_1based: u32,
    media_present: bool,
) {
    let size = human_size(a.size);
    let mime = escape(&a.mime);
    out.push_str("<div class=\"a\">");
    let file = a.file.as_deref().filter(|f| is_one_segment(f));
    match (a.gone, media_present, file) {
        (true, _, _) => {
            let _ = write!(out, "{mime}, {size} (file no longer available)");
        },
        (false, true, Some(file)) => {
            let href = format!("../media/{index_1based}/{}", percent_encode(file));
            let href = escape(&href);
            let name = escape(file);
            let lower = a.mime.to_ascii_lowercase();
            if lower.starts_with("image/") {
                let _ = write!(
                    out,
                    "<a href=\"{href}\"><img src=\"{href}\" alt=\"{name}\" loading=\"lazy\"></a>"
                );
            } else if lower.starts_with("video/") {
                let _ = write!(
                    out,
                    "<video controls preload=\"none\" src=\"{href}\"></video>"
                );
            } else if lower.starts_with("audio/") {
                let _ = write!(
                    out,
                    "<audio controls preload=\"none\" src=\"{href}\"></audio>"
                );
            }
            let _ = write!(out, "<a href=\"{href}\">{name}</a> ({mime}, {size})");
        },
        (false, _, _) => {
            let _ = write!(out, "{mime}, {size} (file not exported)");
        },
    }
    out.push_str("</div>");
}

/// Whether `name` is a plain file name of one segment: what a media file
/// name must be for the page to link it.
fn is_one_segment(name: &str) -> bool {
    !name.is_empty()
        && name != "."
        && name != ".."
        && !name
            .chars()
            .any(|c| c == '/' || c == '\\' || c == ':' || c.is_control())
}

/// Escape text for HTML element content and quoted attribute values.
fn escape(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for c in text.chars() {
        match c {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&#39;"),
            _ => out.push(c),
        }
    }
    out
}

/// Percent-encode a file name for a relative URL: every byte outside the
/// unreserved set (RFC 3986 section 2.3).
fn percent_encode(name: &str) -> String {
    let mut out = String::with_capacity(name.len());
    for b in name.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'.' | b'_' | b'~') {
            out.push(char::from(b));
        } else {
            let _ = write!(out, "%{b:02X}");
        }
    }
    out
}

/// A size for people: bytes, KB, MB, GB (powers of 1024, one decimal).
fn human_size(bytes: u64) -> String {
    const UNITS: [&str; 4] = ["KB", "MB", "GB", "TB"];
    if bytes < 1024 {
        return format!("{bytes} B");
    }
    let mut unit = 0;
    let mut whole = bytes / 1024;
    let mut tenths = (bytes % 1024) * 10 / 1024;
    while whole >= 1024 && unit + 1 < UNITS.len() {
        tenths = (whole % 1024) * 10 / 1024;
        whole /= 1024;
        unit += 1;
    }
    format!("{whole}.{tenths} {}", UNITS[unit])
}

#[cfg(test)]
mod tests {
    use super::*;
    use proptest::prelude::*;

    fn chat_with_text(text: &str) -> String {
        serde_json::to_string(&ChatExport {
            title: text.to_owned(),
            kind: "group".to_owned(),
            messages: vec![ExportMessage {
                id: MessageId::Text(text.to_owned()),
                sent_at: text.to_owned(),
                author: text.to_owned(),
                author_is_me: false,
                text: text.to_owned(),
                reply_to: Some(MessageId::Text(text.to_owned())),
                forwarded_from: Some(text.to_owned()),
                edited: true,
                reactions: BTreeMap::from([(text.to_owned(), 1)]),
                attachments: vec![ExportAttachment {
                    file: Some(text.to_owned()),
                    mime: format!("image/{text}"),
                    size: 1,
                    gone: false,
                }],
                kind: None,
                line: None,
            }],
        })
        .unwrap()
    }

    #[test]
    fn a_page_renders_messages_service_rows_and_attachments() {
        let json = r#"{"title":"Anna & Bob","kind":"group","messages":[
            {"id":1,"sent_at":"2026-12-02T13:45:30Z","author":"Anna","text":"Hi <b>",
             "reactions":{"👍":2},
             "attachments":[{"file":"my photo.jpg","mime":"image/jpeg","size":2048},
                            {"mime":"video/mp4","size":5,"gone":true},
                            {"file":"doc.pdf","mime":"application/pdf","size":10}]},
            {"id":"2","sent_at":"2026-12-02T14:00:00Z","author":"","kind":"call","line":"Missed call"},
            {"id":3,"sent_at":"2026-12-02T14:01:00Z","author":"Me","author_is_me":true,"text":"ok","reply_to":1,"edited":true}
        ]}"#;
        let html = render_chat_html(json, 4, true).unwrap();
        assert!(html.contains("<title>Anna &amp; Bob</title>"));
        assert!(html.contains("Hi &lt;b&gt;"));
        assert!(html.contains("src=\"../media/4/my%20photo.jpg\""));
        assert!(html.contains("(file no longer available)"));
        assert!(html.contains("<a href=\"../media/4/doc.pdf\">doc.pdf</a>"));
        assert!(html.contains("Missed call"));
        assert!(html.contains("class=\"m me\""));
        assert!(html.contains("href=\"#m-1\""));
        assert!(html.contains("2.0 KB"));
        assert!(!html.contains("<script"));

        let without_media = render_chat_html(json, 4, false).unwrap();
        assert!(!without_media.contains("<img"));
        assert!(without_media.contains("(file not exported)"));
    }

    #[test]
    fn a_file_name_with_a_path_is_never_linked() {
        let json = r#"{"title":"x","messages":[{"id":1,"sent_at":"t","author":"a",
            "attachments":[{"file":"../../etc/passwd","mime":"image/png","size":1}]}]}"#;
        let html = render_chat_html(json, 1, true).unwrap();
        assert!(!html.contains("passwd\""));
        assert!(html.contains("(file not exported)"));
    }

    #[test]
    fn bad_input_is_refused() {
        assert_eq!(
            render_chat_html("not json", 1, false).unwrap_err().code(),
            "chat-json-invalid"
        );
        assert_eq!(
            render_chat_html(r#"{"messages":[]}"#, 1, false)
                .unwrap_err()
                .code(),
            "chat-json-invalid"
        );
    }

    #[test]
    fn sizes_read_as_people_expect() {
        assert_eq!(human_size(0), "0 B");
        assert_eq!(human_size(1023), "1023 B");
        assert_eq!(human_size(1536), "1.5 KB");
        assert_eq!(human_size(5 * 1024 * 1024), "5.0 MB");
        assert!(human_size(u64::MAX).ends_with(" TB"));
    }

    proptest! {
        #![proptest_config(ProptestConfig::with_cases(128))]

        #[test]
        fn hostile_text_adds_no_markup(text in ".*") {
            let html = render_chat_html(&chat_with_text(&text), 1, true).unwrap();
            let lower = html.to_ascii_lowercase();
            prop_assert!(!lower.contains("<script"));
            prop_assert!(!lower.contains("<iframe"));
            // Every tag in the page is one the renderer writes itself.
            for tag in lower.split('<').skip(1) {
                let name: String = tag
                    .trim_start_matches('/')
                    .chars()
                    .take_while(|c| c.is_ascii_alphanumeric() || *c == '!')
                    .collect();
                prop_assert!(
                    [
                        "!doctype", "html", "head", "meta", "title", "style", "body", "main",
                        "h1", "p", "div", "b", "time", "a", "img", "video", "audio",
                    ]
                    .contains(&name.as_str()),
                    "unexpected tag {}", name
                );
            }
        }

        #[test]
        fn hostile_script_text_is_escaped(prefix in "[a-z ]{0,8}") {
            let text = format!("{prefix}<script>alert(1)</script>\"'><img src=x onerror=y>");
            let html = render_chat_html(&chat_with_text(&text), 1, true).unwrap();
            prop_assert!(!html.contains("<script"));
            prop_assert!(!html.contains("<img src=x"));
        }

        #[test]
        fn any_string_is_handled_without_panic(input in ".{0,512}") {
            let _ = render_chat_html(&input, 1, true);
        }
    }
}
