// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! Windows: `webauthn.dll` (Windows 10 1903 and later).
//!
//! `WebAuthNAuthenticatorMakeCredential` / `GetAssertion` show the system's
//! own dialog (Windows Hello, a phone, a security key), parented to the
//! window passed in, and block until it closes; the caller runs them off the
//! UI thread. The caller-built `clientDataJSON` names the origin
//! `https://<rp id>` ([`crate::client_data_json`]); Windows hashes it and the
//! authenticator signs over the hash. Windows checks no association between
//! the calling program and the relying party.
//!
//! Struct versions follow the API version `webauthn.dll` reports
//! ([`crate::common::make_credential_options_version`]); fields newer than
//! the version passed are left zero and fields newer than the version an
//! answer carries are not read. PRF: `bEnablePrf` at registration and the
//! global hmac-secret salts at assertion, as PRF inputs (Windows applies the
//! WebAuthn PRF hashing itself; the raw-salt flag is not set). None of this
//! has been run on a Windows machine.

use std::ffi::c_void;

use windows::core::{BOOL, PCWSTR};
use windows::Win32::Foundation::HWND;
use windows::Win32::Networking::WindowsWebServices::{
    WebAuthNAuthenticatorGetAssertion, WebAuthNAuthenticatorMakeCredential, WebAuthNFreeAssertion,
    WebAuthNFreeCredentialAttestation, WebAuthNGetApiVersionNumber,
    WebAuthNIsUserVerifyingPlatformAuthenticatorAvailable, WEBAUTHN_ASSERTION,
    WEBAUTHN_ATTESTATION_CONVEYANCE_PREFERENCE_NONE, WEBAUTHN_AUTHENTICATOR_ATTACHMENT_ANY,
    WEBAUTHN_AUTHENTICATOR_ATTACHMENT_CROSS_PLATFORM, WEBAUTHN_AUTHENTICATOR_ATTACHMENT_PLATFORM,
    WEBAUTHN_AUTHENTICATOR_GET_ASSERTION_OPTIONS, WEBAUTHN_AUTHENTICATOR_MAKE_CREDENTIAL_OPTIONS,
    WEBAUTHN_CLIENT_DATA, WEBAUTHN_CLIENT_DATA_CURRENT_VERSION, WEBAUTHN_COSE_CREDENTIAL_PARAMETER,
    WEBAUTHN_COSE_CREDENTIAL_PARAMETERS, WEBAUTHN_COSE_CREDENTIAL_PARAMETER_CURRENT_VERSION,
    WEBAUTHN_CREDENTIAL_ATTESTATION, WEBAUTHN_CREDENTIAL_EX,
    WEBAUTHN_CREDENTIAL_EX_CURRENT_VERSION, WEBAUTHN_CREDENTIAL_LIST,
    WEBAUTHN_CREDENTIAL_TYPE_PUBLIC_KEY, WEBAUTHN_HASH_ALGORITHM_SHA_256,
    WEBAUTHN_HMAC_SECRET_SALT, WEBAUTHN_HMAC_SECRET_SALT_VALUES, WEBAUTHN_RP_ENTITY_INFORMATION,
    WEBAUTHN_RP_ENTITY_INFORMATION_CURRENT_VERSION, WEBAUTHN_USER_ENTITY_INFORMATION,
    WEBAUTHN_USER_ENTITY_INFORMATION_CURRENT_VERSION,
    WEBAUTHN_USER_VERIFICATION_REQUIREMENT_DISCOURAGED,
    WEBAUTHN_USER_VERIFICATION_REQUIREMENT_PREFERRED,
    WEBAUTHN_USER_VERIFICATION_REQUIREMENT_REQUIRED,
};

use crate::common::{
    client_data_json, get_assertion_options_version, make_credential_options_version, map_hresult,
    prf_output, timeout_ms, transports_from_bits, windows_prf_supported, ClientDataType,
};
use crate::{
    Attachment, Availability, CreateRequest, CreateResult, GetRequest, GetResult, PasskeyError,
    PlatformMethod, UserVerification, WindowRef,
};

/// The credential-attestation version that carries `bPrfEnabled`.
const ATTESTATION_VERSION_PRF: u32 = 5;
/// The assertion version that carries `pHmacSecret`.
const ASSERTION_VERSION_HMAC: u32 = 3;
/// The get-assertion options version that carries `pHmacSecretSaltValues`.
const GET_OPTIONS_VERSION_HMAC: u32 = 6;
/// The make-credential options versions that carry `bPreferResidentKey`
/// and `bEnablePrf`.
const MAKE_OPTIONS_VERSION_PREFER_RK: u32 = 4;
const MAKE_OPTIONS_VERSION_PRF: u32 = 6;

fn api_version() -> u32 {
    // SAFETY: takes no arguments and only reports the DLL's version.
    unsafe { WebAuthNGetApiVersionNumber() }
}

pub(crate) fn availability() -> Availability {
    let api = api_version();
    // SAFETY: takes no arguments; returns a BOOL through the binding.
    let hello =
        unsafe { WebAuthNIsUserVerifyingPlatformAuthenticatorAvailable() }.is_ok_and(BOOL::as_bool);
    Availability {
        supported: api >= 1,
        platform: hello.then_some(PlatformMethod::WindowsHello),
        prf: windows_prf_supported(api),
    }
}

/// A NUL-terminated UTF-16 copy of `s` (validated to hold no NUL).
fn wide(s: &str) -> Vec<u16> {
    s.encode_utf16().chain(std::iter::once(0)).collect()
}

fn len_u32(len: usize) -> Result<u32, PasskeyError> {
    u32::try_from(len).map_err(|_| PasskeyError::Failed("too-long".to_owned()))
}

fn hwnd(window: WindowRef) -> Result<HWND, PasskeyError> {
    match window {
        // The address of the window handle, as the host read it from the
        // window's raw handle.
        WindowRef::Win32(h) => Ok(HWND(h as *mut c_void)),
        _ => Err(PasskeyError::Failed("no-window".to_owned())),
    }
}

const fn uv_requirement(uv: UserVerification) -> u32 {
    match uv {
        UserVerification::Required => WEBAUTHN_USER_VERIFICATION_REQUIREMENT_REQUIRED,
        UserVerification::Preferred => WEBAUTHN_USER_VERIFICATION_REQUIREMENT_PREFERRED,
        UserVerification::Discouraged => WEBAUTHN_USER_VERIFICATION_REQUIREMENT_DISCOURAGED,
    }
}

const fn attachment(a: Attachment) -> u32 {
    match a {
        Attachment::Any => WEBAUTHN_AUTHENTICATOR_ATTACHMENT_ANY,
        Attachment::Platform => WEBAUTHN_AUTHENTICATOR_ATTACHMENT_PLATFORM,
        Attachment::CrossPlatform => WEBAUTHN_AUTHENTICATOR_ATTACHMENT_CROSS_PLATFORM,
    }
}

/// Copy `len` bytes at `ptr`, or nothing for a null pointer.
///
/// # Safety
///
/// `ptr` is null or points at `len` readable bytes that stay valid for the
/// call (memory owned by an attestation or assertion not yet freed).
unsafe fn copy(ptr: *const u8, len: u32) -> Vec<u8> {
    if ptr.is_null() || len == 0 {
        return Vec::new();
    }
    // SAFETY: the caller's contract above.
    unsafe { std::slice::from_raw_parts(ptr, len as usize) }.to_vec()
}

/// A credential list in the `WEBAUTHN_CREDENTIAL_LIST` shape. The vectors
/// own every pointer the list hands to the OS; keep it alive across the
/// call.
struct CredentialList {
    _ids: Vec<Vec<u8>>,
    _entries: Vec<WEBAUTHN_CREDENTIAL_EX>,
    _pointers: Vec<*mut WEBAUTHN_CREDENTIAL_EX>,
    list: WEBAUTHN_CREDENTIAL_LIST,
}

impl CredentialList {
    fn new(ids: &[Vec<u8>]) -> Result<Self, PasskeyError> {
        let mut ids: Vec<Vec<u8>> = ids.to_vec();
        let mut entries = Vec::with_capacity(ids.len());
        for id in &mut ids {
            entries.push(WEBAUTHN_CREDENTIAL_EX {
                dwVersion: WEBAUTHN_CREDENTIAL_EX_CURRENT_VERSION,
                cbId: len_u32(id.len())?,
                pbId: id.as_mut_ptr(),
                pwszCredentialType: WEBAUTHN_CREDENTIAL_TYPE_PUBLIC_KEY,
                dwTransports: 0,
            });
        }
        let mut pointers: Vec<*mut WEBAUTHN_CREDENTIAL_EX> =
            entries.iter_mut().map(std::ptr::from_mut).collect();
        let list = WEBAUTHN_CREDENTIAL_LIST {
            cCredentials: len_u32(pointers.len())?,
            ppCredentials: pointers.as_mut_ptr(),
        };
        // Moving the vectors into the struct moves their headers, not their
        // heap buffers, so the pointers above stay valid.
        Ok(Self {
            _ids: ids,
            _entries: entries,
            _pointers: pointers,
            list,
        })
    }
}

/// Frees a credential attestation when dropped.
struct AttestationGuard(*mut WEBAUTHN_CREDENTIAL_ATTESTATION);

impl Drop for AttestationGuard {
    fn drop(&mut self) {
        // SAFETY: the pointer came from `WebAuthNAuthenticatorMakeCredential`
        // and is freed exactly once, here.
        unsafe { WebAuthNFreeCredentialAttestation(Some(self.0)) };
    }
}

/// Frees an assertion when dropped.
struct AssertionGuard(*mut WEBAUTHN_ASSERTION);

impl Drop for AssertionGuard {
    fn drop(&mut self) {
        // SAFETY: the pointer came from `WebAuthNAuthenticatorGetAssertion`
        // and is freed exactly once, here.
        unsafe { WebAuthNFreeAssertion(self.0) };
    }
}

fn client_data(kind: ClientDataType, challenge: &[u8], rp_id: &str) -> Vec<u8> {
    client_data_json(kind, challenge, rp_id).into_bytes()
}

pub(crate) fn create(window: WindowRef, r: &CreateRequest) -> Result<CreateResult, PasskeyError> {
    let hwnd = hwnd(window)?;
    let api = api_version();
    if api < 1 {
        return Err(PasskeyError::NotSupported);
    }
    let options_version = make_credential_options_version(api);
    let prf = windows_prf_supported(api) && r.prf_first.is_some();

    let mut client_json = client_data(ClientDataType::Create, &r.challenge, &r.rp_id);
    let client = WEBAUTHN_CLIENT_DATA {
        dwVersion: WEBAUTHN_CLIENT_DATA_CURRENT_VERSION,
        cbClientDataJSON: len_u32(client_json.len())?,
        pbClientDataJSON: client_json.as_mut_ptr(),
        pwszHashAlgId: WEBAUTHN_HASH_ALGORITHM_SHA_256,
    };
    let rp_id = wide(&r.rp_id);
    let rp_name = wide(&r.rp_name);
    let rp = WEBAUTHN_RP_ENTITY_INFORMATION {
        dwVersion: WEBAUTHN_RP_ENTITY_INFORMATION_CURRENT_VERSION,
        pwszId: PCWSTR(rp_id.as_ptr()),
        pwszName: PCWSTR(rp_name.as_ptr()),
        pwszIcon: PCWSTR::null(),
    };
    let mut user_id = r.user_id.clone();
    let user_name = wide(&r.user_name);
    let display_name = wide(&r.user_display_name);
    let user = WEBAUTHN_USER_ENTITY_INFORMATION {
        dwVersion: WEBAUTHN_USER_ENTITY_INFORMATION_CURRENT_VERSION,
        cbId: len_u32(user_id.len())?,
        pbId: user_id.as_mut_ptr(),
        pwszName: PCWSTR(user_name.as_ptr()),
        pwszIcon: PCWSTR::null(),
        pwszDisplayName: PCWSTR(display_name.as_ptr()),
    };
    let mut params: Vec<WEBAUTHN_COSE_CREDENTIAL_PARAMETER> = r
        .algorithms
        .iter()
        .map(|alg| WEBAUTHN_COSE_CREDENTIAL_PARAMETER {
            dwVersion: WEBAUTHN_COSE_CREDENTIAL_PARAMETER_CURRENT_VERSION,
            pwszCredentialType: WEBAUTHN_CREDENTIAL_TYPE_PUBLIC_KEY,
            lAlg: *alg,
        })
        .collect();
    let cose = WEBAUTHN_COSE_CREDENTIAL_PARAMETERS {
        cCredentialParameters: len_u32(params.len())?,
        pCredentialParameters: params.as_mut_ptr(),
    };
    let mut exclude = CredentialList::new(&r.exclude_credentials)?;

    let mut options = WEBAUTHN_AUTHENTICATOR_MAKE_CREDENTIAL_OPTIONS {
        dwVersion: options_version,
        dwTimeoutMilliseconds: timeout_ms(r.timeout_ms),
        dwAuthenticatorAttachment: attachment(r.attachment),
        bRequireResidentKey: BOOL::from(r.resident_key_required),
        dwUserVerificationRequirement: uv_requirement(r.user_verification),
        dwAttestationConveyancePreference: WEBAUTHN_ATTESTATION_CONVEYANCE_PREFERENCE_NONE,
        ..WEBAUTHN_AUTHENTICATOR_MAKE_CREDENTIAL_OPTIONS::default()
    };
    if !r.exclude_credentials.is_empty() {
        options.pExcludeCredentialList = &raw mut exclude.list;
    }
    if options_version >= MAKE_OPTIONS_VERSION_PREFER_RK {
        options.bPreferResidentKey = BOOL::from(r.resident_key_required);
    }
    if options_version >= MAKE_OPTIONS_VERSION_PRF && prf {
        options.bEnablePrf = BOOL::from(true);
    }

    // SAFETY: every pointer passed (and every pointer inside the structs)
    // points at memory owned by locals of this function that outlive the
    // call; the struct versions name only fields this binding lays out; the
    // HWND is the host's main window. Blocks until the dialog closes.
    let attestation = unsafe {
        WebAuthNAuthenticatorMakeCredential(
            hwnd,
            &raw const rp,
            &raw const user,
            &raw const cose,
            &raw const client,
            Some(&raw const options),
        )
    }
    .map_err(|e| map_hresult(e.code().0.cast_unsigned()))?;
    if attestation.is_null() {
        return Err(PasskeyError::Failed("no-attestation".to_owned()));
    }
    let guard = AttestationGuard(attestation);
    // SAFETY: non-null, returned by the call above, freed by `guard` after
    // the last read below.
    let a = unsafe { &*guard.0 };
    // SAFETY: each pointer/length pair is owned by the attestation.
    let (attestation_object, credential_id) = unsafe {
        (
            copy(a.pbAttestationObject, a.cbAttestationObject),
            copy(a.pbCredentialId, a.cbCredentialId),
        )
    };
    if attestation_object.is_empty() || credential_id.is_empty() {
        return Err(PasskeyError::Failed("no-attestation".to_owned()));
    }
    let prf_enabled =
        (prf && a.dwVersion >= ATTESTATION_VERSION_PRF).then(|| a.bPrfEnabled.as_bool());
    let transports = transports_from_bits(a.dwUsedTransport);
    drop(guard);
    Ok(CreateResult {
        client_data_json: client_json,
        credential_id,
        attestation_object,
        transports,
        prf_enabled,
        prf_first: None,
        prf_second: None,
    })
}

pub(crate) fn get(window: WindowRef, r: &GetRequest) -> Result<GetResult, PasskeyError> {
    let hwnd = hwnd(window)?;
    let api = api_version();
    if api < 1 {
        return Err(PasskeyError::NotSupported);
    }
    let options_version = get_assertion_options_version(api);

    let mut client_json = client_data(ClientDataType::Get, &r.challenge, &r.rp_id);
    let client = WEBAUTHN_CLIENT_DATA {
        dwVersion: WEBAUTHN_CLIENT_DATA_CURRENT_VERSION,
        cbClientDataJSON: len_u32(client_json.len())?,
        pbClientDataJSON: client_json.as_mut_ptr(),
        pwszHashAlgId: WEBAUTHN_HASH_ALGORITHM_SHA_256,
    };
    let rp_id = wide(&r.rp_id);
    let mut allow = CredentialList::new(&r.allow_credentials)?;

    let mut first = r.prf_first.clone().unwrap_or_default();
    let mut second = r.prf_second.clone().unwrap_or_default();
    let mut salt = WEBAUTHN_HMAC_SECRET_SALT {
        cbFirst: len_u32(first.len())?,
        pbFirst: first.as_mut_ptr(),
        cbSecond: len_u32(second.len())?,
        pbSecond: if second.is_empty() {
            std::ptr::null_mut()
        } else {
            second.as_mut_ptr()
        },
    };
    let mut salts = WEBAUTHN_HMAC_SECRET_SALT_VALUES {
        pGlobalHmacSalt: &raw mut salt,
        cCredWithHmacSecretSaltList: 0,
        pCredWithHmacSecretSaltList: std::ptr::null_mut(),
    };
    let prf = windows_prf_supported(api) && !first.is_empty();

    let mut options = WEBAUTHN_AUTHENTICATOR_GET_ASSERTION_OPTIONS {
        dwVersion: options_version,
        dwTimeoutMilliseconds: timeout_ms(r.timeout_ms),
        dwAuthenticatorAttachment: WEBAUTHN_AUTHENTICATOR_ATTACHMENT_ANY,
        dwUserVerificationRequirement: uv_requirement(r.user_verification),
        ..WEBAUTHN_AUTHENTICATOR_GET_ASSERTION_OPTIONS::default()
    };
    if !r.allow_credentials.is_empty() {
        options.pAllowCredentialList = &raw mut allow.list;
    }
    if prf && options_version >= GET_OPTIONS_VERSION_HMAC {
        options.pHmacSecretSaltValues = &raw mut salts;
    }

    // SAFETY: as in `create`: every pointer points at locals that outlive
    // the call, the versions name only laid-out fields, the HWND is the
    // host's main window.
    let assertion = unsafe {
        WebAuthNAuthenticatorGetAssertion(
            hwnd,
            PCWSTR(rp_id.as_ptr()),
            &raw const client,
            Some(&raw const options),
        )
    }
    .map_err(|e| map_hresult(e.code().0.cast_unsigned()))?;
    if assertion.is_null() {
        return Err(PasskeyError::Failed("no-assertion".to_owned()));
    }
    let guard = AssertionGuard(assertion);
    // SAFETY: non-null, returned by the call above, freed by `guard` after
    // the last read below.
    let a = unsafe { &*guard.0 };
    // SAFETY: each pointer/length pair is owned by the assertion.
    let (authenticator_data, signature, credential_id, user_id) = unsafe {
        (
            copy(a.pbAuthenticatorData, a.cbAuthenticatorData),
            copy(a.pbSignature, a.cbSignature),
            copy(a.Credential.pbId, a.Credential.cbId),
            copy(a.pbUserId, a.cbUserId),
        )
    };
    let (mut prf_first, mut prf_second) = (None, None);
    if prf && a.dwVersion >= ASSERTION_VERSION_HMAC && !a.pHmacSecret.is_null() {
        // SAFETY: non-null and owned by the assertion.
        let hmac = unsafe { &*a.pHmacSecret };
        // SAFETY: each pointer/length pair is owned by the assertion.
        let (out_first, out_second) = unsafe {
            (
                copy(hmac.pbFirst, hmac.cbFirst),
                copy(hmac.pbSecond, hmac.cbSecond),
            )
        };
        prf_first = prf_output(&out_first);
        prf_second = prf_output(&out_second);
    }
    drop(guard);
    if authenticator_data.is_empty() || signature.is_empty() || credential_id.is_empty() {
        return Err(PasskeyError::Failed("no-assertion".to_owned()));
    }
    Ok(GetResult {
        client_data_json: client_json,
        credential_id,
        authenticator_data,
        signature,
        user_handle: (!user_id.is_empty()).then_some(user_id),
        prf_first,
        prf_second,
    })
}
