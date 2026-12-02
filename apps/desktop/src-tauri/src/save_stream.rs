// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! "Export my data" (`docs/ux/settings.md` section 9.2): a file written in
//! pieces, so the archive is never held whole in memory.
//!
//! `POST /__host/save-stream/open?name=...` asks where to save with the
//! system save dialog and creates the file: `200` with a token, `204` the
//! person cancelled. `POST /__host/save-stream/<token>/append` writes its
//! body at the end of the file. `POST .../finish` closes it. `POST
//! .../abort` closes it and deletes it (Cancel, or a failure). The token is
//! 16 random bytes in hex and names one open file of this process; nothing
//! else is kept.

use std::collections::HashMap;
use std::fs::File;
use std::io::Write;
use std::path::PathBuf;
use std::sync::{Arc, Mutex, OnceLock};

use http::{Request, Response, StatusCode};
use tauri::{AppHandle, Runtime};
use tracing::warn;

use crate::proxy::plain;
use crate::save_file::{ask_path, name_from_query, Chosen};

/// Prefix of the routes.
pub const PATH: &str = "/__host/save-stream/";

/// Most files open at once; an export opens one.
const MAX_OPEN: usize = 4;

struct OpenFile {
    path: PathBuf,
    file: File,
}

type Table = Mutex<HashMap<String, Arc<Mutex<OpenFile>>>>;

fn table() -> &'static Table {
    static TABLE: OnceLock<Table> = OnceLock::new();
    TABLE.get_or_init(|| Mutex::new(HashMap::new()))
}

fn new_token() -> Option<String> {
    let mut raw = [0u8; 16];
    getrandom::getrandom(&mut raw).ok()?;
    Some(raw.iter().map(|b| format!("{b:02x}")).collect())
}

fn is_token(s: &str) -> bool {
    s.len() == 32 && s.bytes().all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
}

/// The route a path names, or `None`.
#[derive(Debug, PartialEq, Eq)]
enum Route<'a> {
    Open,
    Append(&'a str),
    Finish(&'a str),
    Abort(&'a str),
}

fn route(path: &str) -> Option<Route<'_>> {
    let rest = path.strip_prefix(PATH)?;
    if rest == "open" {
        return Some(Route::Open);
    }
    let (token, action) = rest.split_once('/')?;
    if !is_token(token) {
        return None;
    }
    match action {
        "append" => Some(Route::Append(token)),
        "finish" => Some(Route::Finish(token)),
        "abort" => Some(Route::Abort(token)),
        _ => None,
    }
}

fn take(token: &str) -> Option<Arc<Mutex<OpenFile>>> {
    table().lock().ok()?.remove(token)
}

fn get(token: &str) -> Option<Arc<Mutex<OpenFile>>> {
    table().lock().ok()?.get(token).cloned()
}

/// Answer a request under [`PATH`].
pub async fn handle<R: Runtime>(
    app: &AppHandle<R>,
    request: Request<Vec<u8>>,
) -> Response<Vec<u8>> {
    if request.method() != http::Method::POST {
        return plain(StatusCode::METHOD_NOT_ALLOWED, "method");
    }
    let path = request.uri().path().to_owned();
    match route(&path) {
        Some(Route::Open) => open(app, request).await,
        Some(Route::Append(token)) => {
            let Some(entry) = get(token) else {
                return plain(StatusCode::NOT_FOUND, "token");
            };
            let body = request.into_body();
            let written = tokio::task::spawn_blocking(move || {
                let mut f = entry.lock().map_err(|_| std::io::Error::other("lock"))?;
                f.file.write_all(&body)
            })
            .await;
            match written {
                Ok(Ok(())) => plain(StatusCode::OK, "ok"),
                Ok(Err(e)) => {
                    warn!(kind = ?e.kind(), "save stream append failed");
                    plain(StatusCode::INTERNAL_SERVER_ERROR, "write")
                },
                Err(_) => plain(StatusCode::INTERNAL_SERVER_ERROR, "write"),
            }
        },
        Some(Route::Finish(token)) => {
            let Some(entry) = take(token) else {
                return plain(StatusCode::NOT_FOUND, "token");
            };
            let flushed = tokio::task::spawn_blocking(move || {
                let mut f = entry.lock().map_err(|_| std::io::Error::other("lock"))?;
                f.file.flush()?;
                f.file.sync_all()
            })
            .await;
            match flushed {
                Ok(Ok(())) => plain(StatusCode::OK, "saved"),
                _ => plain(StatusCode::INTERNAL_SERVER_ERROR, "write"),
            }
        },
        Some(Route::Abort(token)) => {
            if let Some(entry) = take(token) {
                let _ = tokio::task::spawn_blocking(move || {
                    if let Ok(f) = entry.lock() {
                        let _ = std::fs::remove_file(&f.path);
                    }
                })
                .await;
            }
            plain(StatusCode::OK, "aborted")
        },
        None => plain(StatusCode::NOT_FOUND, "route"),
    }
}

async fn open<R: Runtime>(app: &AppHandle<R>, request: Request<Vec<u8>>) -> Response<Vec<u8>> {
    if table().lock().map(|t| t.len() >= MAX_OPEN).unwrap_or(true) {
        return plain(StatusCode::TOO_MANY_REQUESTS, "busy");
    }
    let name = name_from_query(request.uri().query());
    let path = match ask_path(app, name).await {
        Chosen::Path(p) => p,
        Chosen::Cancelled => {
            let mut r = Response::new(Vec::new());
            *r.status_mut() = StatusCode::NO_CONTENT;
            return r;
        },
        Chosen::Invalid => return plain(StatusCode::BAD_REQUEST, "path"),
    };
    let p = path.clone();
    let created = tokio::task::spawn_blocking(move || File::create(p)).await;
    let file = match created {
        Ok(Ok(f)) => f,
        Ok(Err(e)) => {
            warn!(kind = ?e.kind(), "save stream create failed");
            return plain(StatusCode::INTERNAL_SERVER_ERROR, "write");
        },
        Err(_) => return plain(StatusCode::INTERNAL_SERVER_ERROR, "write"),
    };
    let Some(token) = new_token() else {
        let _ = std::fs::remove_file(&path);
        return plain(StatusCode::INTERNAL_SERVER_ERROR, "rng");
    };
    let entry = Arc::new(Mutex::new(OpenFile { path, file }));
    match table().lock() {
        Ok(mut t) => {
            t.insert(token.clone(), entry);
        },
        Err(_) => return plain(StatusCode::INTERNAL_SERVER_ERROR, "lock"),
    }
    plain(StatusCode::OK, &token)
}

#[cfg(test)]
mod tests {
    use super::{is_token, route, Route};

    #[test]
    fn routes_name_a_well_formed_token_only() {
        let t = "0123456789abcdef0123456789abcdef";
        assert_eq!(route("/__host/save-stream/open"), Some(Route::Open));
        assert_eq!(route(&format!("/__host/save-stream/{t}/append")), Some(Route::Append(t)));
        assert_eq!(route(&format!("/__host/save-stream/{t}/finish")), Some(Route::Finish(t)));
        assert_eq!(route(&format!("/__host/save-stream/{t}/abort")), Some(Route::Abort(t)));
        assert_eq!(route("/__host/save-stream/../x/append"), None);
        assert_eq!(route(&format!("/__host/save-stream/{t}/delete")), None);
        assert!(!is_token("0123456789ABCDEF0123456789abcdef"));
        assert!(!is_token("short"));
    }
}
