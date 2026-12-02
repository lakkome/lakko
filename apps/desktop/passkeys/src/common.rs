// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! The platform-independent half: request bounds, `clientDataJSON`, and the
//! tables that turn an OS answer into a [`PasskeyError`]. Everything here
//! runs in the host tests on any OS.

use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine as _;

use crate::{CreateRequest, GetRequest, PasskeyError};

/// Timeout used when the server names none, in milliseconds. Chosen.
pub const DEFAULT_TIMEOUT_MS: u32 = 300_000;
/// Shortest timeout passed to the OS. Chosen.
pub const MIN_TIMEOUT_MS: u32 = 15_000;
/// Longest timeout passed to the OS. Chosen.
pub const MAX_TIMEOUT_MS: u32 = 600_000;

/// Bounds on what a request may carry. A request outside them is refused
/// before any OS call. WebAuthn bounds where it has one (user handle 64
/// bytes, credential id 1023 bytes); the rest chosen.
const MAX_RP_ID: usize = 253;
const MAX_TEXT: usize = 256;
const MIN_CHALLENGE: usize = 16;
const MAX_CHALLENGE: usize = 1024;
const MAX_USER_ID: usize = 64;
const MAX_CREDENTIAL_ID: usize = 1023;
const MAX_CREDENTIALS: usize = 64;
const MAX_ALGORITHMS: usize = 16;
const MAX_PRF_INPUT: usize = 256;

/// Which ceremony a `clientDataJSON` is for.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ClientDataType {
    /// `webauthn.create`.
    Create,
    /// `webauthn.get`.
    Get,
}

/// The `clientDataJSON` a browser would write for `https://<rp_id>`:
/// `{"type":...,"challenge":<base64url, no padding>,"origin":"https://<rp_id>","crossOrigin":false}`,
/// keys in the order WebAuthn's serialization uses. `services/auth` accepts
/// exactly this origin (its `LAKKO_WEBAUTHN_RP_ORIGIN`). Only Windows uses
/// it: macOS writes its own.
///
/// `rp_id` must already have passed [`valid_rp_id`]; it then needs no JSON
/// escaping.
pub fn client_data_json(kind: ClientDataType, challenge: &[u8], rp_id: &str) -> String {
    let kind = match kind {
        ClientDataType::Create => "webauthn.create",
        ClientDataType::Get => "webauthn.get",
    };
    let challenge = URL_SAFE_NO_PAD.encode(challenge);
    format!(
        r#"{{"type":"{kind}","challenge":"{challenge}","origin":"https://{rp_id}","crossOrigin":false}}"#
    )
}

/// A lower-case DNS name: labels of `a-z`, `0-9` and `-`, not starting or
/// ending with `-`, at least two labels.
pub(crate) fn valid_rp_id(rp_id: &str) -> bool {
    if rp_id.is_empty() || rp_id.len() > MAX_RP_ID {
        return false;
    }
    let labels: Vec<&str> = rp_id.split('.').collect();
    labels.len() >= 2
        && labels.iter().all(|l| {
            !l.is_empty()
                && l.len() <= 63
                && !l.starts_with('-')
                && !l.ends_with('-')
                && l.bytes()
                    .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-')
        })
}

fn bad(code: &str) -> PasskeyError {
    PasskeyError::Failed(code.to_owned())
}

fn check_text(s: &str, code: &str) -> Result<(), PasskeyError> {
    if s.len() > MAX_TEXT || s.contains('\0') {
        return Err(bad(code));
    }
    Ok(())
}

fn check_challenge(c: &[u8]) -> Result<(), PasskeyError> {
    if c.len() < MIN_CHALLENGE || c.len() > MAX_CHALLENGE {
        return Err(bad("bad-challenge"));
    }
    Ok(())
}

fn check_credentials(ids: &[Vec<u8>]) -> Result<(), PasskeyError> {
    if ids.len() > MAX_CREDENTIALS
        || ids
            .iter()
            .any(|id| id.is_empty() || id.len() > MAX_CREDENTIAL_ID)
    {
        return Err(bad("bad-credential-list"));
    }
    Ok(())
}

fn check_prf(first: Option<&Vec<u8>>, second: Option<&Vec<u8>>) -> Result<(), PasskeyError> {
    let bad_len = |v: &Vec<u8>| v.is_empty() || v.len() > MAX_PRF_INPUT;
    if first.is_none() && second.is_some() {
        return Err(bad("bad-prf-input"));
    }
    if first.is_some_and(bad_len) || second.is_some_and(bad_len) {
        return Err(bad("bad-prf-input"));
    }
    Ok(())
}

/// Bounds of a registration request.
pub(crate) fn validate_create(r: &CreateRequest) -> Result<(), PasskeyError> {
    if !valid_rp_id(&r.rp_id) {
        return Err(bad("bad-rp-id"));
    }
    check_text(&r.rp_name, "bad-rp-name")?;
    check_text(&r.user_name, "bad-user-name")?;
    check_text(&r.user_display_name, "bad-user-name")?;
    if r.user_id.is_empty() || r.user_id.len() > MAX_USER_ID {
        return Err(bad("bad-user-id"));
    }
    check_challenge(&r.challenge)?;
    if r.algorithms.is_empty() || r.algorithms.len() > MAX_ALGORITHMS {
        return Err(bad("bad-algorithms"));
    }
    check_credentials(&r.exclude_credentials)?;
    check_prf(r.prf_first.as_ref(), r.prf_second.as_ref())
}

/// Bounds of an assertion request.
pub(crate) fn validate_get(r: &GetRequest) -> Result<(), PasskeyError> {
    if !valid_rp_id(&r.rp_id) {
        return Err(bad("bad-rp-id"));
    }
    check_challenge(&r.challenge)?;
    check_credentials(&r.allow_credentials)?;
    check_prf(r.prf_first.as_ref(), r.prf_second.as_ref())
}

/// The timeout passed to the OS: the server's, clamped, or the default.
#[cfg_attr(not(any(target_os = "macos", windows)), allow(dead_code))]
pub(crate) fn timeout_ms(requested: Option<u32>) -> u32 {
    requested.map_or(DEFAULT_TIMEOUT_MS, |t| {
        t.clamp(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
    })
}

/// A PRF output, kept only when it is the 32 bytes WebAuthn defines.
#[cfg_attr(not(any(target_os = "macos", windows)), allow(dead_code))]
pub(crate) fn prf_output(bytes: &[u8]) -> Option<[u8; 32]> {
    <[u8; 32]>::try_from(bytes).ok()
}

/// macOS: an `ASAuthorizationErrorDomain` code to the error the page knows.
/// Codes from `ASAuthorizationError.h` (1001 canceled, 1006 matched an
/// excluded credential).
#[cfg_attr(not(target_os = "macos"), allow(dead_code))]
pub(crate) fn map_as_error(code: isize) -> PasskeyError {
    match code {
        1001 => PasskeyError::Cancelled,
        1006 => PasskeyError::Excluded,
        1010 => PasskeyError::NotSupported,
        other => PasskeyError::Failed(format!("as-{other}")),
    }
}

/// Windows: an HRESULT from `webauthn.dll` to the error the page knows,
/// following the DOM-error table at the end of Microsoft's `webauthn.h`:
/// `NotAllowedError` (user cancelled, timeout, not found) is a cancel,
/// `InvalidStateError` (`NTE_EXISTS`) an excluded credential,
/// `ConstraintError` (not supported) unsupported. `NTE_INVALID_PARAMETER`,
/// which the table maps to `NotSupportedError`, is kept as a failure here:
/// it means this crate built a wrong request.
#[cfg_attr(not(windows), allow(dead_code))]
pub(crate) fn map_hresult(hr: u32) -> PasskeyError {
    const NTE_USER_CANCELLED: u32 = 0x8009_0036;
    const ERROR_CANCELLED: u32 = 0x8007_04C7;
    const ERROR_TIMEOUT: u32 = 0x8007_05B4;
    const NTE_NOT_FOUND: u32 = 0x8009_0011;
    const NTE_DEVICE_NOT_FOUND: u32 = 0x8009_0035;
    const NTE_EXISTS: u32 = 0x8009_000F;
    const NTE_NOT_SUPPORTED: u32 = 0x8009_0029;
    const ERROR_NOT_SUPPORTED: u32 = 0x8007_0032;
    const NTE_TOKEN_KEYSET_STORAGE_FULL: u32 = 0x8009_0023;
    match hr {
        NTE_USER_CANCELLED | ERROR_CANCELLED | ERROR_TIMEOUT | NTE_NOT_FOUND
        | NTE_DEVICE_NOT_FOUND => PasskeyError::Cancelled,
        NTE_EXISTS => PasskeyError::Excluded,
        NTE_NOT_SUPPORTED | ERROR_NOT_SUPPORTED | NTE_TOKEN_KEYSET_STORAGE_FULL => {
            PasskeyError::NotSupported
        },
        other => PasskeyError::Failed(format!("hr-{other:08x}")),
    }
}

/// Windows: the `WEBAUTHN_AUTHENTICATOR_MAKE_CREDENTIAL_OPTIONS` version to
/// pass for a `webauthn.dll` API version, from the version table at the top
/// of Microsoft's `webauthn.h` (API 1-2: 3, 3: 4, 4-5: 5, 6: 6, 7 and later:
/// 7, the newest layout the `windows` 0.62 binding has).
#[cfg_attr(not(windows), allow(dead_code))]
pub(crate) const fn make_credential_options_version(api: u32) -> u32 {
    match api {
        0..=2 => 3,
        3 => 4,
        4 | 5 => 5,
        6 => 6,
        _ => 7,
    }
}

/// Windows: the `WEBAUTHN_AUTHENTICATOR_GET_ASSERTION_OPTIONS` version for
/// an API version (API 1-2: 4, 3: 5, 4-6: 6, 7 and later: 7).
#[cfg_attr(not(windows), allow(dead_code))]
pub(crate) const fn get_assertion_options_version(api: u32) -> u32 {
    match api {
        0..=2 => 4,
        3 => 5,
        4..=6 => 6,
        _ => 7,
    }
}

/// Windows: PRF on both ceremonies. `bEnablePrf` (make-credential options
/// version 6) and `bPrfEnabled` (credential attestation version 5) arrive
/// with API version 6; the assertion's hmac-secret salts with API 4.
#[cfg_attr(not(windows), allow(dead_code))]
pub(crate) const fn windows_prf_supported(api: u32) -> bool {
    api >= 6
}

/// Windows: the WebAuthn transport names for a `WEBAUTHN_CTAP_TRANSPORT_*`
/// bit set (USB 1, NFC 2, BLE 4, internal 16, hybrid 32; test 8 dropped).
#[cfg_attr(not(windows), allow(dead_code))]
pub(crate) fn transports_from_bits(bits: u32) -> Vec<String> {
    [
        (1, "usb"),
        (2, "nfc"),
        (4, "ble"),
        (16, "internal"),
        (32, "hybrid"),
    ]
    .iter()
    .filter(|(bit, _)| bits & bit != 0)
    .map(|(_, name)| (*name).to_owned())
    .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{CreateRequest, GetRequest};

    fn create() -> CreateRequest {
        CreateRequest {
            rp_id: "test.lakko.me".into(),
            rp_name: "Lakko".into(),
            user_id: vec![7; 16],
            user_name: "anna".into(),
            user_display_name: "Anna".into(),
            challenge: vec![1; 32],
            algorithms: vec![-7, -257],
            ..CreateRequest::default()
        }
    }

    fn get() -> GetRequest {
        GetRequest {
            rp_id: "test.lakko.me".into(),
            challenge: vec![2; 32],
            ..GetRequest::default()
        }
    }

    #[test]
    fn client_data_is_what_a_browser_writes_for_the_rp_origin() {
        let challenge = [0xfb, 0xff, 0x00, 0x01];
        assert_eq!(
            client_data_json(ClientDataType::Get, &challenge, "test.lakko.me"),
            r#"{"type":"webauthn.get","challenge":"-_8AAQ","origin":"https://test.lakko.me","crossOrigin":false}"#
        );
        assert!(
            client_data_json(ClientDataType::Create, &challenge, "lakko.me")
                .starts_with(r#"{"type":"webauthn.create","#)
        );
    }

    #[test]
    fn rp_ids_are_plain_dns_names() {
        for ok in ["test.lakko.me", "lakko.me", "a-b.example.org", "x1.y2"] {
            assert!(valid_rp_id(ok), "{ok}");
        }
        for bad in [
            "",
            "localhost",
            "Test.lakko.me",
            "test.lakko.me.",
            ".lakko.me",
            "-a.lakko.me",
            "a-.lakko.me",
            "lakko.me:443",
            "lakko.me/x",
            "lakko\".me",
            "lakko.me\\",
            "127.0.0.1 x",
        ] {
            assert!(!valid_rp_id(bad), "{bad}");
        }
        assert!(!valid_rp_id(&format!("{}.me", "a".repeat(64))));
    }

    #[test]
    fn a_well_formed_request_passes() {
        assert_eq!(validate_create(&create()), Ok(()));
        assert_eq!(validate_get(&get()), Ok(()));
    }

    #[test]
    fn requests_outside_the_bounds_are_refused() {
        let cases: Vec<(&str, CreateRequest)> = vec![
            (
                "bad-rp-id",
                CreateRequest {
                    rp_id: "evil".into(),
                    ..create()
                },
            ),
            (
                "bad-challenge",
                CreateRequest {
                    challenge: vec![1; 8],
                    ..create()
                },
            ),
            (
                "bad-challenge",
                CreateRequest {
                    challenge: vec![1; 2000],
                    ..create()
                },
            ),
            (
                "bad-user-id",
                CreateRequest {
                    user_id: vec![],
                    ..create()
                },
            ),
            (
                "bad-user-id",
                CreateRequest {
                    user_id: vec![1; 65],
                    ..create()
                },
            ),
            (
                "bad-user-name",
                CreateRequest {
                    user_name: "a\0b".into(),
                    ..create()
                },
            ),
            (
                "bad-algorithms",
                CreateRequest {
                    algorithms: vec![],
                    ..create()
                },
            ),
            (
                "bad-credential-list",
                CreateRequest {
                    exclude_credentials: vec![vec![]],
                    ..create()
                },
            ),
            (
                "bad-credential-list",
                CreateRequest {
                    exclude_credentials: vec![vec![1]; 65],
                    ..create()
                },
            ),
            (
                "bad-prf-input",
                CreateRequest {
                    prf_second: Some(vec![1]),
                    ..create()
                },
            ),
            (
                "bad-prf-input",
                CreateRequest {
                    prf_first: Some(vec![]),
                    ..create()
                },
            ),
        ];
        for (code, req) in cases {
            assert_eq!(
                validate_create(&req),
                Err(PasskeyError::Failed(code.into())),
                "{code}"
            );
        }
        assert_eq!(
            validate_get(&GetRequest {
                allow_credentials: vec![vec![0; 1024]],
                ..get()
            }),
            Err(PasskeyError::Failed("bad-credential-list".into()))
        );
        assert_eq!(
            validate_get(&GetRequest {
                prf_first: Some(vec![0; 257]),
                ..get()
            }),
            Err(PasskeyError::Failed("bad-prf-input".into()))
        );
    }

    #[test]
    fn timeouts_are_clamped() {
        assert_eq!(timeout_ms(None), DEFAULT_TIMEOUT_MS);
        assert_eq!(timeout_ms(Some(1)), MIN_TIMEOUT_MS);
        assert_eq!(timeout_ms(Some(60_000)), 60_000);
        assert_eq!(timeout_ms(Some(u32::MAX)), MAX_TIMEOUT_MS);
    }

    #[test]
    fn os_errors_map_to_what_the_page_knows() {
        assert_eq!(map_as_error(1001), PasskeyError::Cancelled);
        assert_eq!(map_as_error(1006), PasskeyError::Excluded);
        assert_eq!(map_as_error(1004), PasskeyError::Failed("as-1004".into()));
        assert_eq!(map_hresult(0x8009_0036), PasskeyError::Cancelled);
        assert_eq!(map_hresult(0x8007_04C7), PasskeyError::Cancelled);
        assert_eq!(map_hresult(0x8009_000F), PasskeyError::Excluded);
        assert_eq!(map_hresult(0x8009_0029), PasskeyError::NotSupported);
        assert_eq!(
            map_hresult(0x8009_0027),
            PasskeyError::Failed("hr-80090027".into())
        );
    }

    #[test]
    fn windows_struct_versions_follow_the_api_version() {
        assert_eq!(make_credential_options_version(1), 3);
        assert_eq!(make_credential_options_version(3), 4);
        assert_eq!(make_credential_options_version(5), 5);
        assert_eq!(make_credential_options_version(6), 6);
        assert_eq!(make_credential_options_version(9), 7);
        assert_eq!(get_assertion_options_version(1), 4);
        assert_eq!(get_assertion_options_version(4), 6);
        assert_eq!(get_assertion_options_version(9), 7);
        assert!(!windows_prf_supported(5));
        assert!(windows_prf_supported(6));
    }

    #[test]
    fn transports_and_prf_outputs() {
        assert_eq!(
            transports_from_bits(16 | 32 | 8),
            vec!["internal", "hybrid"]
        );
        assert!(transports_from_bits(0).is_empty());
        assert_eq!(prf_output(&[3; 32]), Some([3; 32]));
        assert_eq!(prf_output(&[3; 31]), None);
    }
}
