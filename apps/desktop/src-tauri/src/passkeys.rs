// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! Passkeys through the operating system, for the page (ADR-0085, amendment
//! of 2026-12-01).
//!
//! The page is served from the app's own scheme, so the webview's WebAuthn
//! cannot use the deployment's relying party. The page asks the host
//! instead, and the host asks the operating system through
//! `lakko-desktop-passkeys` (macOS AuthenticationServices, Windows
//! `webauthn.dll`; Linux has none). The sheet is attached to the main
//! window.
//!
//! Routes, under [`PATH`], main window only:
//! - `POST create` `{publicKey, prfFirst?, prfSecond?}` -> `{credential, prf}`
//! - `POST get` `{publicKey, prfFirst?, prfSecond?}` -> `{credential, prf}`
//!
//! `publicKey` is the options object `services/auth` returns
//! (`/webauthn/register/start`, `/webauthn/auth/start`, `/auth/action/start`),
//! byte fields in base64url; `credential` is the JSON the web client sends
//! back to the server (`encodeRegisterCredential` / `encodeAuthCredential` in
//! `apps/web/src/auth/webauthn-client.ts`), with empty `extensions`; `prf` is
//! `{enabled, first, second}`, kept by the page and never sent to a server.
//! Errors: `{"error": "cancelled" | "excluded" | "unsupported" | "refused-rp"
//! | "failed"}` with a 4xx status.
//!
//! The relying-party id of every request must be the host of the configured
//! API origin, so the page cannot ask for another site's passkeys.
//!
//! The page learns that passkeys work here from [`GLOBAL`], set before any of
//! its scripts run, and only when they can: on Windows when `webauthn.dll`
//! is there; on macOS when the build was signed for passkeys (the justfile
//! writes `LakkoPasskeys` = true into the bundle's Info.plist only when it
//! embedded a provisioning profile and signed with the associated-domains
//! entitlement); never on Linux, and never for an API origin that is not
//! `https` on the default port. Without the global the page shows no passkey
//! controls.
//!
//! Logs carry the operation and its outcome word only: no relying party, no
//! user, no credential id, no bytes.

use std::sync::atomic::{AtomicBool, Ordering};

use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine as _;
use http::{Method, Request, Response, StatusCode};
use lakko_desktop_passkeys::{
    Attachment, Availability, CreateRequest, CreateResult, GetRequest, GetResult, PasskeyError,
    PlatformMethod, UserVerification, WindowRef,
};
use serde_json::{json, Map, Value};
use tracing::info;

/// Path prefix of these routes.
pub const PATH: &str = "/__host/passkeys";

/// The global the page reads to learn that passkeys work here and how
/// (`apps/web/src/auth/webauthn-client.ts`).
pub const GLOBAL: &str = "__LAKKO_SYSTEM_PASSKEYS__";

/// The Info.plist key `just dev-desktop` sets when the bundle was signed for
/// passkeys.
#[cfg_attr(not(target_os = "macos"), allow(dead_code))]
const PLIST_KEY: &str = "LakkoPasskeys";

/// The largest request body: the server's options are a few kilobytes.
/// Chosen.
const MAX_BODY: usize = 256 * 1024;

/// What the host offers the page.
pub struct HostPasskeys {
    /// The relying-party id every request must name; `None` when passkeys
    /// are off.
    rp_id: Option<String>,
    caps: Availability,
    busy: AtomicBool,
}

impl HostPasskeys {
    /// Decide once, at start, whether this build can do passkeys for
    /// `api_origin`.
    pub fn new(api_origin: &reqwest::Url) -> Self {
        let caps = lakko_desktop_passkeys::availability();
        let rp_id = rp_id_for(api_origin).filter(|_| caps.supported && build_allows_passkeys());
        info!(
            enabled = rp_id.is_some(),
            platform = platform_name(caps.platform).unwrap_or("none"),
            prf = caps.prf,
            "system passkeys"
        );
        Self {
            rp_id,
            caps,
            busy: AtomicBool::new(false),
        }
    }

    /// The initialization script that tells the page, or nothing when
    /// passkeys are off.
    pub fn script(&self) -> Option<String> {
        self.rp_id.as_ref()?;
        let platform = match platform_name(self.caps.platform) {
            Some(name) => format!("\"{name}\""),
            None => "null".to_owned(),
        };
        Some(format!(
            "Object.defineProperty(globalThis, '{GLOBAL}', {{ value: Object.freeze({{ platform: {platform}, prf: {} }}), writable: false, configurable: false }});",
            self.caps.prf
        ))
    }
}

const fn platform_name(p: Option<PlatformMethod>) -> Option<&'static str> {
    match p {
        Some(PlatformMethod::TouchId) => Some("touch-id"),
        Some(PlatformMethod::WindowsHello) => Some("windows-hello"),
        None => None,
    }
}

/// The relying-party id for an API origin: its host, when the origin is
/// `https` on the default port (what `services/auth` is configured with,
/// `LAKKO_WEBAUTHN_RP_ORIGIN = https://<rp id>`).
fn rp_id_for(origin: &reqwest::Url) -> Option<String> {
    if origin.scheme() != "https" || origin.port().is_some() {
        return None;
    }
    origin.host_str().map(str::to_owned)
}

/// Whether this build may offer passkeys at all.
fn build_allows_passkeys() -> bool {
    if cfg!(target_os = "macos") {
        // The system refuses every ceremony of an app without the
        // associated-domains entitlement, so only a bundle the justfile
        // signed for passkeys says so.
        std::env::current_exe()
            .ok()
            .and_then(|exe| Some(exe.parent()?.parent()?.join("Info.plist")))
            .and_then(|p| std::fs::read_to_string(p).ok())
            .is_some_and(|plist| plist_flag_true(&plist, PLIST_KEY))
    } else {
        cfg!(windows)
    }
}

/// Whether an XML property list sets `<key>{key}</key>` to `<true/>`.
#[cfg_attr(not(target_os = "macos"), allow(dead_code))]
fn plist_flag_true(plist: &str, key: &str) -> bool {
    let marker = format!("<key>{key}</key>");
    plist.find(&marker).is_some_and(|at| {
        plist[at + marker.len()..]
            .trim_start()
            .starts_with("<true/>")
    })
}

/// Answer one request from the main window. Blocks for the whole ceremony:
/// call it on a blocking thread.
pub fn handle(
    passkeys: &HostPasskeys,
    window: WindowRef,
    request: &Request<Vec<u8>>,
) -> Response<Vec<u8>> {
    let op = request.uri().path().strip_prefix(PATH).unwrap_or("");
    let op = match (request.method(), op) {
        (&Method::POST, "/create") => Op::Create,
        (&Method::POST, "/get") => Op::Get,
        _ => return error(StatusCode::NOT_FOUND, "failed"),
    };
    let Some(rp_id) = passkeys.rp_id.as_deref() else {
        return error(StatusCode::NOT_FOUND, "unsupported");
    };
    if request.body().len() > MAX_BODY {
        return error(StatusCode::PAYLOAD_TOO_LARGE, "failed");
    }
    let Ok(body) = serde_json::from_slice::<Value>(request.body()) else {
        return error(StatusCode::BAD_REQUEST, "failed");
    };
    if passkeys.busy.swap(true, Ordering::AcqRel) {
        info!(op = op.name(), outcome = "busy", "passkey");
        return error(StatusCode::CONFLICT, "failed");
    }
    let answer = run(op, rp_id, window, &body);
    passkeys.busy.store(false, Ordering::Release);
    match answer {
        Ok(value) => {
            info!(op = op.name(), outcome = "ok", "passkey");
            json(StatusCode::OK, &value)
        },
        Err(e) => {
            info!(op = op.name(), outcome = e.code(), "passkey");
            error(e.status(), e.code())
        },
    }
}

#[derive(Clone, Copy)]
enum Op {
    Create,
    Get,
}

impl Op {
    const fn name(self) -> &'static str {
        match self {
            Self::Create => "create",
            Self::Get => "get",
        }
    }
}

/// A refusal, as the page sees it.
#[derive(Debug, PartialEq, Eq)]
enum RouteError {
    /// The request named another relying party.
    RefusedRp,
    /// The body was not the options it should be.
    BadRequest,
    /// The OS answered with an error.
    Os(PasskeyError),
}

impl RouteError {
    fn code(&self) -> &'static str {
        match self {
            Self::RefusedRp => "refused-rp",
            Self::BadRequest | Self::Os(PasskeyError::Failed(_)) => "failed",
            Self::Os(PasskeyError::Cancelled) => "cancelled",
            Self::Os(PasskeyError::Excluded) => "excluded",
            Self::Os(PasskeyError::NotSupported) => "unsupported",
        }
    }

    const fn status(&self) -> StatusCode {
        match self {
            Self::RefusedRp => StatusCode::FORBIDDEN,
            Self::BadRequest => StatusCode::BAD_REQUEST,
            Self::Os(PasskeyError::NotSupported) => StatusCode::NOT_IMPLEMENTED,
            Self::Os(PasskeyError::Failed(_)) => StatusCode::BAD_GATEWAY,
            Self::Os(_) => StatusCode::CONFLICT,
        }
    }
}

fn run(op: Op, rp_id: &str, window: WindowRef, body: &Value) -> Result<Value, RouteError> {
    match op {
        Op::Create => {
            let req = parse_create(body, rp_id)?;
            let result = lakko_desktop_passkeys::create(window, &req).map_err(RouteError::Os)?;
            Ok(create_answer(&result))
        },
        Op::Get => {
            let req = parse_get(body, rp_id)?;
            let result = lakko_desktop_passkeys::get(window, &req).map_err(RouteError::Os)?;
            Ok(get_answer(&result))
        },
    }
}

/// The options object: the body's `publicKey`, or that object's own
/// `publicKey` when the page passed the server's `options` whole.
fn options(body: &Value) -> Result<&Map<String, Value>, RouteError> {
    let outer = body
        .get("publicKey")
        .and_then(Value::as_object)
        .ok_or(RouteError::BadRequest)?;
    Ok(outer
        .get("publicKey")
        .and_then(Value::as_object)
        .unwrap_or(outer))
}

fn b64(s: &str) -> Result<Vec<u8>, RouteError> {
    URL_SAFE_NO_PAD
        .decode(s.trim_end_matches('='))
        .map_err(|_| RouteError::BadRequest)
}

fn field_bytes(map: &Map<String, Value>, key: &str) -> Result<Vec<u8>, RouteError> {
    map.get(key)
        .and_then(Value::as_str)
        .ok_or(RouteError::BadRequest)
        .and_then(b64)
}

fn optional_bytes(body: &Value, key: &str) -> Result<Option<Vec<u8>>, RouteError> {
    match body.get(key) {
        None | Some(Value::Null) => Ok(None),
        Some(Value::String(s)) => b64(s).map(Some),
        Some(_) => Err(RouteError::BadRequest),
    }
}

fn credential_ids(map: &Map<String, Value>, key: &str) -> Result<Vec<Vec<u8>>, RouteError> {
    match map.get(key) {
        None | Some(Value::Null) => Ok(Vec::new()),
        Some(Value::Array(items)) => items
            .iter()
            .map(|c| {
                c.get("id")
                    .and_then(Value::as_str)
                    .ok_or(RouteError::BadRequest)
                    .and_then(b64)
            })
            .collect(),
        Some(_) => Err(RouteError::BadRequest),
    }
}

fn user_verification(v: Option<&Value>) -> UserVerification {
    match v.and_then(Value::as_str) {
        Some("required") => UserVerification::Required,
        Some("discouraged") => UserVerification::Discouraged,
        _ => UserVerification::Preferred,
    }
}

fn timeout(map: &Map<String, Value>) -> Option<u32> {
    map.get("timeout")
        .and_then(Value::as_u64)
        .map(|t| u32::try_from(t).unwrap_or(u32::MAX))
}

/// The relying party a request names must be this deployment's.
fn check_rp(named: Option<&str>, rp_id: &str) -> Result<(), RouteError> {
    match named {
        None => Ok(()),
        Some(id) if id == rp_id => Ok(()),
        Some(_) => Err(RouteError::RefusedRp),
    }
}

fn parse_create(body: &Value, rp_id: &str) -> Result<CreateRequest, RouteError> {
    let o = options(body)?;
    let rp = o
        .get("rp")
        .and_then(Value::as_object)
        .ok_or(RouteError::BadRequest)?;
    check_rp(rp.get("id").and_then(Value::as_str), rp_id)?;
    let user = o
        .get("user")
        .and_then(Value::as_object)
        .ok_or(RouteError::BadRequest)?;
    let text =
        |m: &Map<String, Value>, k: &str| m.get(k).and_then(Value::as_str).map(str::to_owned);
    let algorithms = o
        .get("pubKeyCredParams")
        .and_then(Value::as_array)
        .ok_or(RouteError::BadRequest)?
        .iter()
        .filter(|p| p.get("type").and_then(Value::as_str) == Some("public-key"))
        .filter_map(|p| p.get("alg").and_then(Value::as_i64))
        .filter_map(|a| i32::try_from(a).ok())
        .collect();
    let selection = o.get("authenticatorSelection").and_then(Value::as_object);
    let pick = |k: &str| selection.and_then(|s| s.get(k));
    let attachment = match pick("authenticatorAttachment").and_then(Value::as_str) {
        Some("platform") => Attachment::Platform,
        Some("cross-platform") => Attachment::CrossPlatform,
        _ => Attachment::Any,
    };
    let resident_key_required = pick("residentKey").and_then(Value::as_str) == Some("required")
        || pick("requireResidentKey").and_then(Value::as_bool) == Some(true);
    Ok(CreateRequest {
        rp_id: rp_id.to_owned(),
        rp_name: text(rp, "name").unwrap_or_else(|| "Lakko".to_owned()),
        user_id: field_bytes(user, "id")?,
        user_name: text(user, "name").ok_or(RouteError::BadRequest)?,
        user_display_name: text(user, "displayName").ok_or(RouteError::BadRequest)?,
        challenge: field_bytes(o, "challenge")?,
        algorithms,
        exclude_credentials: credential_ids(o, "excludeCredentials")?,
        attachment,
        user_verification: user_verification(pick("userVerification")),
        resident_key_required,
        timeout_ms: timeout(o),
        prf_first: optional_bytes(body, "prfFirst")?,
        prf_second: optional_bytes(body, "prfSecond")?,
    })
}

fn parse_get(body: &Value, rp_id: &str) -> Result<GetRequest, RouteError> {
    let o = options(body)?;
    check_rp(o.get("rpId").and_then(Value::as_str), rp_id)?;
    Ok(GetRequest {
        rp_id: rp_id.to_owned(),
        challenge: field_bytes(o, "challenge")?,
        allow_credentials: credential_ids(o, "allowCredentials")?,
        user_verification: user_verification(o.get("userVerification")),
        timeout_ms: timeout(o),
        prf_first: optional_bytes(body, "prfFirst")?,
        prf_second: optional_bytes(body, "prfSecond")?,
    })
}

fn enc(bytes: &[u8]) -> String {
    URL_SAFE_NO_PAD.encode(bytes)
}

fn prf_block(enabled: Option<bool>, first: Option<&[u8; 32]>, second: Option<&[u8; 32]>) -> Value {
    json!({
        "enabled": enabled,
        "first": first.map(|b| enc(b)),
        "second": second.map(|b| enc(b)),
    })
}

fn create_answer(r: &CreateResult) -> Value {
    let id = enc(&r.credential_id);
    let mut response = json!({
        "clientDataJSON": enc(&r.client_data_json),
        "attestationObject": enc(&r.attestation_object),
    });
    // As the web client does: no `transports` field rather than an empty one.
    if !r.transports.is_empty() {
        response["transports"] = json!(r.transports);
    }
    json!({
        "credential": {
            "id": id,
            "rawId": id,
            "type": "public-key",
            "response": response,
            "extensions": {},
        },
        "prf": prf_block(r.prf_enabled, r.prf_first.as_ref(), r.prf_second.as_ref()),
    })
}

fn get_answer(r: &GetResult) -> Value {
    let id = enc(&r.credential_id);
    json!({
        "credential": {
            "id": id,
            "rawId": id,
            "type": "public-key",
            "response": {
                "clientDataJSON": enc(&r.client_data_json),
                "authenticatorData": enc(&r.authenticator_data),
                "signature": enc(&r.signature),
                "userHandle": r.user_handle.as_deref().map(enc),
            },
            "extensions": {},
        },
        "prf": prf_block(None, r.prf_first.as_ref(), r.prf_second.as_ref()),
    })
}

fn json(status: StatusCode, value: &Value) -> Response<Vec<u8>> {
    Response::builder()
        .status(status)
        .header(http::header::CONTENT_TYPE, "application/json")
        .header(http::header::CACHE_CONTROL, "no-store")
        .body(serde_json::to_vec(value).unwrap_or_default())
        .unwrap_or_else(|_| crate::proxy::plain(StatusCode::INTERNAL_SERVER_ERROR, "passkeys"))
}

fn error(status: StatusCode, code: &str) -> Response<Vec<u8>> {
    json(status, &json!({ "error": code }))
}

/// The main window's handle in the form the passkey crate takes.
pub fn window_ref(handle: raw_window_handle::RawWindowHandle) -> WindowRef {
    match handle {
        raw_window_handle::RawWindowHandle::AppKit(h) => {
            WindowRef::AppKitView(h.ns_view.as_ptr() as usize)
        },
        raw_window_handle::RawWindowHandle::Win32(h) => WindowRef::Win32(h.hwnd.get()),
        _ => WindowRef::Unavailable,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const RP: &str = "test.lakko.me";

    fn creation_body() -> Value {
        json!({
            "publicKey": {
                "rp": { "id": RP, "name": "Lakko" },
                "user": { "id": "AQIDBA", "name": "anna", "displayName": "Anna" },
                "challenge": "AAECAwQFBgcICQoLDA0ODw",
                "pubKeyCredParams": [{ "type": "public-key", "alg": -7 }, { "type": "public-key", "alg": -257 }],
                "timeout": 60000,
                "excludeCredentials": [{ "type": "public-key", "id": "CQkJ" }],
                "authenticatorSelection": { "residentKey": "required", "userVerification": "required" },
                "attestation": "none",
                "extensions": {}
            },
            "prfFirst": "bGFra28",
        })
    }

    #[test]
    fn creation_options_become_a_request() {
        let r = parse_create(&creation_body(), RP).expect("parses");
        assert_eq!(r.rp_id, RP);
        assert_eq!(r.user_id, vec![1, 2, 3, 4]);
        assert_eq!(r.user_name, "anna");
        assert_eq!(r.challenge, (0u8..16).collect::<Vec<_>>());
        assert_eq!(r.algorithms, vec![-7, -257]);
        assert_eq!(r.exclude_credentials, vec![vec![9, 9, 9]]);
        assert!(r.resident_key_required);
        assert_eq!(r.user_verification, UserVerification::Required);
        assert_eq!(r.attachment, Attachment::Any);
        assert_eq!(r.timeout_ms, Some(60_000));
        assert_eq!(r.prf_first.as_deref(), Some(&b"lakko"[..]));
        assert!(r.prf_second.is_none());
    }

    #[test]
    fn the_servers_whole_options_object_is_accepted_too() {
        let body = json!({ "publicKey": { "publicKey": creation_body()["publicKey"].clone() } });
        assert!(parse_create(&body, RP).is_ok());
    }

    #[test]
    fn another_relying_party_is_refused() {
        let mut body = creation_body();
        body["publicKey"]["rp"]["id"] = json!("evil.example");
        assert_eq!(parse_create(&body, RP).err(), Some(RouteError::RefusedRp));
        let get =
            json!({ "publicKey": { "challenge": "AAECAwQFBgcICQoLDA0ODw", "rpId": "lakko.me" } });
        assert_eq!(parse_get(&get, RP).err(), Some(RouteError::RefusedRp));
    }

    #[test]
    fn request_options_become_a_request() {
        let body = json!({
            "publicKey": {
                "challenge": "AAECAwQFBgcICQoLDA0ODw",
                "rpId": RP,
                "allowCredentials": [{ "type": "public-key", "id": "CQkJ" }],
                "userVerification": "discouraged",
            },
            "prfFirst": "AQ",
            "prfSecond": "Ag",
        });
        let r = parse_get(&body, RP).expect("parses");
        assert_eq!(r.allow_credentials, vec![vec![9, 9, 9]]);
        assert_eq!(r.user_verification, UserVerification::Discouraged);
        assert_eq!(r.prf_first, Some(vec![1]));
        assert_eq!(r.prf_second, Some(vec![2]));
        // No rpId: the deployment's own.
        let bare = json!({ "publicKey": { "challenge": "AAECAwQFBgcICQoLDA0ODw" } });
        assert_eq!(parse_get(&bare, RP).map(|r| r.rp_id), Ok(RP.to_owned()));
    }

    #[test]
    fn malformed_bodies_are_bad_requests() {
        for body in [
            json!({}),
            json!({ "publicKey": { "challenge": "!!" } }),
            json!({ "publicKey": { "challenge": "AAEC", "allowCredentials": [{ "id": 5 }] } }),
            json!({ "publicKey": { "challenge": "AAEC" }, "prfFirst": 3 }),
        ] {
            assert_eq!(
                parse_get(&body, RP).err(),
                Some(RouteError::BadRequest),
                "{body}"
            );
        }
        let mut no_user = creation_body();
        no_user["publicKey"]["user"] = Value::Null;
        assert_eq!(
            parse_create(&no_user, RP).err(),
            Some(RouteError::BadRequest)
        );
    }

    #[test]
    fn answers_have_the_web_clients_credential_shape() {
        let created = create_answer(&CreateResult {
            client_data_json: b"{}".to_vec(),
            credential_id: vec![0xfb, 0xff],
            attestation_object: vec![1],
            transports: vec![],
            prf_enabled: Some(true),
            prf_first: None,
            prf_second: None,
        });
        assert_eq!(created["credential"]["id"], "-_8");
        assert_eq!(created["credential"]["rawId"], "-_8");
        assert_eq!(created["credential"]["type"], "public-key");
        assert_eq!(created["credential"]["response"]["clientDataJSON"], "e30");
        assert!(created["credential"]["response"]
            .get("transports")
            .is_none());
        assert_eq!(created["credential"]["extensions"], json!({}));
        assert_eq!(
            created["prf"],
            json!({ "enabled": true, "first": null, "second": null })
        );

        let got = get_answer(&GetResult {
            client_data_json: b"{}".to_vec(),
            credential_id: vec![1],
            authenticator_data: vec![2],
            signature: vec![3],
            user_handle: None,
            prf_first: Some([7; 32]),
            prf_second: None,
        });
        assert_eq!(got["credential"]["response"]["userHandle"], Value::Null);
        assert_eq!(got["credential"]["response"]["signature"], "Aw");
        assert_eq!(got["prf"]["first"], enc(&[7; 32]));
        assert_eq!(got["prf"]["enabled"], Value::Null);
    }

    #[test]
    fn errors_name_what_the_page_maps() {
        assert_eq!(RouteError::Os(PasskeyError::Cancelled).code(), "cancelled");
        assert_eq!(RouteError::Os(PasskeyError::Excluded).code(), "excluded");
        assert_eq!(
            RouteError::Os(PasskeyError::NotSupported).code(),
            "unsupported"
        );
        assert_eq!(
            RouteError::Os(PasskeyError::Failed("x".into())).code(),
            "failed"
        );
        assert_eq!(RouteError::RefusedRp.code(), "refused-rp");
        assert!(RouteError::Os(PasskeyError::Cancelled)
            .status()
            .is_client_error());
        assert!(RouteError::RefusedRp.status().is_client_error());
    }

    #[test]
    fn only_an_https_origin_on_the_default_port_names_a_relying_party() {
        let url = |s: &str| reqwest::Url::parse(s).expect("url");
        assert_eq!(
            rp_id_for(&url("https://test.lakko.me")),
            Some(RP.to_owned())
        );
        assert_eq!(rp_id_for(&url("https://test.lakko.me:8443")), None);
        assert_eq!(rp_id_for(&url("http://127.0.0.1:8080")), None);
    }

    #[test]
    fn the_plist_flag_is_read_from_the_bundle() {
        let on = "<dict>\n<key>LakkoPasskeys</key>\n  <true/>\n</dict>";
        let off = "<dict><key>LakkoPasskeys</key><false/></dict>";
        assert!(plist_flag_true(on, PLIST_KEY));
        assert!(!plist_flag_true(off, PLIST_KEY));
        assert!(!plist_flag_true("<dict></dict>", PLIST_KEY));
    }

    #[test]
    fn the_global_is_frozen_and_names_the_method() {
        let host = HostPasskeys {
            rp_id: Some(RP.to_owned()),
            caps: Availability {
                supported: true,
                platform: Some(PlatformMethod::TouchId),
                prf: true,
            },
            busy: AtomicBool::new(false),
        };
        let script = host.script().expect("enabled");
        assert!(script.contains(GLOBAL));
        assert!(script.contains("platform: \"touch-id\", prf: true"));
        let off = HostPasskeys {
            rp_id: None,
            caps: Availability::default(),
            busy: AtomicBool::new(false),
        };
        assert!(off.script().is_none());
    }
}
