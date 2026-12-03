// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! An in-process stand-in for an S3-compatible object store, for tests that
//! must run without SeaweedFS. Path-style only; signatures are not checked.
//! It answers the requests [`super::S3Store`] sends: bucket `HEAD` and `PUT`
//! (create), object `PUT` / `GET` / `HEAD` / `DELETE`, and `ListObjectsV2`
//! with a prefix and continuation. A listing page holds at most
//! [`PAGE_CAP`] keys whatever the request asks, so paging is exercised.
//! [`Fake::fail_puts`] makes every object `PUT` answer 500.

use std::collections::{BTreeMap, BTreeSet};
use std::fmt::Write as _;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use axum::body::Bytes;
use axum::extract::State;
use axum::http::{header, Method, StatusCode, Uri};
use axum::response::{IntoResponse, Response};

use super::{S3Config, S3Store, PRESIGN};
use rusty_s3::S3Action as _;

/// The most keys one listing page carries.
pub(crate) const PAGE_CAP: usize = 2;

/// The fake's state, shared with the test that started it.
#[derive(Default)]
pub(crate) struct Fake {
    buckets: Mutex<BTreeSet<String>>,
    objects: Mutex<BTreeMap<(String, String), Vec<u8>>>,
    /// Every object `PUT` answers 500 while set.
    pub(crate) fail_puts: AtomicBool,
}

impl Fake {
    /// The keys stored in `bucket`.
    pub(crate) fn keys(&self, bucket: &str) -> Vec<String> {
        self.objects
            .lock()
            .unwrap()
            .keys()
            .filter(|(b, _)| b == bucket)
            .map(|(_, k)| k.clone())
            .collect()
    }
}

fn percent_decode(s: &str) -> String {
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' && i + 2 < b.len() {
            if let Ok(v) = u8::from_str_radix(&s[i + 1..i + 3], 16) {
                out.push(v);
                i += 3;
                continue;
            }
        }
        out.push(b[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn query_value(uri: &Uri, name: &str) -> Option<String> {
    uri.query()?.split('&').find_map(|pair| {
        let (k, v) = pair.split_once('=').unwrap_or((pair, ""));
        (k == name).then(|| percent_decode(&v.replace('+', " ")))
    })
}

fn xml_escape(s: &str) -> String {
    s.replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
}

async fn handle(State(fake): State<Arc<Fake>>, method: Method, uri: Uri, body: Bytes) -> Response {
    let path = percent_decode(uri.path().trim_start_matches('/'));
    let (bucket, key) = match path.split_once('/') {
        Some((b, k)) => (b.to_owned(), k.to_owned()),
        None => (path.clone(), String::new()),
    };
    let bucket_exists = fake.buckets.lock().unwrap().contains(&bucket);
    if key.is_empty() {
        return match method {
            Method::PUT => {
                fake.buckets.lock().unwrap().insert(bucket);
                StatusCode::OK.into_response()
            },
            Method::HEAD if bucket_exists => StatusCode::OK.into_response(),
            Method::GET if bucket_exists && query_value(&uri, "list-type").is_some() => {
                list(&fake, &bucket, &uri)
            },
            _ => StatusCode::NOT_FOUND.into_response(),
        };
    }
    if !bucket_exists {
        return StatusCode::NOT_FOUND.into_response();
    }
    let k = (bucket, key);
    match method {
        Method::PUT => {
            if fake.fail_puts.load(Ordering::SeqCst) {
                return StatusCode::INTERNAL_SERVER_ERROR.into_response();
            }
            fake.objects.lock().unwrap().insert(k, body.to_vec());
            StatusCode::OK.into_response()
        },
        Method::GET => match fake.objects.lock().unwrap().get(&k) {
            Some(v) => v.clone().into_response(),
            None => StatusCode::NOT_FOUND.into_response(),
        },
        Method::HEAD => match fake.objects.lock().unwrap().get(&k) {
            Some(v) => ([(header::CONTENT_LENGTH, v.len().to_string())], ()).into_response(),
            None => StatusCode::NOT_FOUND.into_response(),
        },
        Method::DELETE => {
            fake.objects.lock().unwrap().remove(&k);
            StatusCode::NO_CONTENT.into_response()
        },
        _ => StatusCode::METHOD_NOT_ALLOWED.into_response(),
    }
}

fn list(fake: &Fake, bucket: &str, uri: &Uri) -> Response {
    let prefix = query_value(uri, "prefix").unwrap_or_default();
    let after = query_value(uri, "continuation-token").unwrap_or_default();
    let asked = query_value(uri, "max-keys")
        .and_then(|v| v.parse::<usize>().ok())
        .unwrap_or(1000);
    let cap = asked.clamp(1, PAGE_CAP);
    let objects = fake.objects.lock().unwrap();
    let matching: Vec<(&String, usize)> = objects
        .iter()
        .filter(|((b, k), _)| b == bucket && k.starts_with(&prefix) && k.as_str() > after.as_str())
        .map(|((_, k), v)| (k, v.len()))
        .collect();
    let page = &matching[..matching.len().min(cap)];
    let truncated = matching.len() > page.len();
    let mut xml = String::from(
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\
         <ListBucketResult xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">",
    );
    for (k, size) in page {
        let _ = write!(
            xml,
            "<Contents><Key>{}</Key><Size>{size}</Size></Contents>",
            xml_escape(k)
        );
    }
    let _ = write!(
        xml,
        "<MaxKeys>{cap}</MaxKeys><IsTruncated>{truncated}</IsTruncated>"
    );
    if truncated {
        if let Some((last, _)) = page.last() {
            let _ = write!(
                xml,
                "<NextContinuationToken>{}</NextContinuationToken>",
                xml_escape(last)
            );
        }
    }
    xml.push_str("</ListBucketResult>");
    ([(header::CONTENT_TYPE, "application/xml")], xml).into_response()
}

/// Start a fake on a loopback port; its endpoint URL and its state.
pub(crate) async fn start() -> (String, Arc<Fake>) {
    let fake = Arc::new(Fake::default());
    let app = axum::Router::new()
        .fallback(handle)
        .layer(axum::extract::DefaultBodyLimit::disable())
        .with_state(fake.clone());
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind a loopback port for the fake object store");
    let addr = listener.local_addr().expect("local addr");
    tokio::spawn(async move {
        let _ = axum::serve(listener, app).await;
    });
    (format!("http://{addr}"), fake)
}

/// An [`S3Store`] over a fresh bucket `bucket` on a new fake, checked.
pub(crate) async fn store(bucket: &str, temp_root: PathBuf) -> (S3Store, Arc<Fake>) {
    let (endpoint, fake) = start().await;
    let get = |name: &str| -> Option<String> {
        Some(
            match name {
                "LAKKO_STORAGE_S3_ENDPOINT" => endpoint.as_str(),
                "LAKKO_STORAGE_S3_BUCKET" => bucket,
                "LAKKO_STORAGE_S3_REGION" => "us-east-1",
                "LAKKO_STORAGE_S3_ACCESS_KEY" => "fake-access",
                "LAKKO_STORAGE_S3_SECRET_KEY" => "fake-secret",
                "LAKKO_STORAGE_S3_PATH_STYLE" => "true",
                _ => return None,
            }
            .to_owned(),
        )
    };
    let config = S3Config::from_lookup(get)
        .expect("fake S3 config")
        .expect("set");
    let s3 = S3Store::new(&config, temp_root).expect("store");
    let url = s3.bucket.create_bucket(&s3.credentials).sign(PRESIGN);
    let resp = s3.http.put(url).send().await.expect("create bucket");
    assert!(
        resp.status().is_success(),
        "create bucket: {}",
        resp.status()
    );
    s3.check().await.expect("bucket check against the fake");
    (s3, fake)
}
