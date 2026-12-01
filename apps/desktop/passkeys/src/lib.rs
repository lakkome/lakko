// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! Passkeys through the operating system for the Lakko desktop host
//! (ADR-0085, amendment of 2026-12-01).
//!
//! The desktop app's webview has no usable WebAuthn for Lakko's relying
//! party (the page is served from the app's own scheme, not from the
//! relying party's origin), so the host asks the operating system instead:
//!
//! - macOS: AuthenticationServices (`ASAuthorizationController` with the
//!   platform public-key credential provider; third-party passkey managers
//!   appear in the same sheet on macOS 14 and later). The system writes
//!   `clientDataJSON` with the origin `https://<rp id>`. It needs the app to
//!   be signed with the associated-domains entitlement for the relying party
//!   and an embedded provisioning profile; without them every ceremony fails.
//! - Windows: `webauthn.dll` (`WebAuthNAuthenticatorMakeCredential` /
//!   `GetAssertion`). This crate writes `clientDataJSON` itself with the
//!   origin `https://<rp id>` ([`client_data_json`]).
//! - Anything else: [`availability`] says nothing is supported and every
//!   ceremony answers [`PasskeyError::NotSupported`].
//!
//! The API takes and returns raw bytes; the host owns the JSON the web
//! client and the server speak. The relying-party check (the page may only
//! ask for the deployment's own passkeys) is the host's.
//!
//! This is the only crate of the desktop app with `unsafe` code: the crate
//! denies it, and only the platform modules allow it, each block with a
//! `// SAFETY:` comment.

#![deny(unsafe_code)]

mod common;

#[cfg(target_os = "macos")]
#[allow(unsafe_code)]
mod macos;
#[cfg(target_os = "macos")]
use macos as platform;

#[cfg(windows)]
#[allow(unsafe_code)]
mod windows;
#[cfg(windows)]
use self::windows as platform;

#[cfg(not(any(target_os = "macos", windows)))]
mod other;
#[cfg(not(any(target_os = "macos", windows)))]
use other as platform;

use std::fmt;

pub use common::{
    client_data_json, ClientDataType, DEFAULT_TIMEOUT_MS, MAX_TIMEOUT_MS, MIN_TIMEOUT_MS,
};

/// How the operating system checks it is the person, named on the
/// "Protect your account" step.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PlatformMethod {
    /// macOS with a usable Touch ID sensor.
    TouchId,
    /// Windows with Windows Hello set up.
    WindowsHello,
}

/// What this computer can do with passkeys.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct Availability {
    /// Whether ceremonies can run at all on this OS version (macOS 13 and
    /// later; Windows with `webauthn.dll`). Says nothing about the app's
    /// signing: a macOS build without the associated-domains entitlement
    /// reports `true` here and fails every ceremony.
    pub supported: bool,
    /// The built-in method, when there is one.
    pub platform: Option<PlatformMethod>,
    /// Whether a ceremony can evaluate the PRF extension (macOS 15 and
    /// later; Windows when `webauthn.dll` reports API version 6 or later).
    pub prf: bool,
}

/// The user-verification requirement of a ceremony.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum UserVerification {
    /// The authenticator must verify the person.
    Required,
    /// Verify when the authenticator can.
    #[default]
    Preferred,
    /// Do not ask for verification.
    Discouraged,
}

/// Which kind of authenticator a registration may use.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum Attachment {
    /// Any authenticator the system offers.
    #[default]
    Any,
    /// The computer's own.
    Platform,
    /// A roaming one (a security key, a phone).
    CrossPlatform,
}

/// A registration, as the server's creation options name it, in raw bytes.
#[derive(Clone, Default)]
pub struct CreateRequest {
    /// Relying-party id, e.g. `test.lakko.me`.
    pub rp_id: String,
    /// Relying-party name.
    pub rp_name: String,
    /// The user handle (`user.id`).
    pub user_id: Vec<u8>,
    /// `user.name`.
    pub user_name: String,
    /// `user.displayName`.
    pub user_display_name: String,
    /// The server's challenge.
    pub challenge: Vec<u8>,
    /// COSE algorithm ids of `pubKeyCredParams`, in the server's order.
    pub algorithms: Vec<i32>,
    /// Credential ids that must not be registered again.
    pub exclude_credentials: Vec<Vec<u8>>,
    /// `authenticatorSelection.authenticatorAttachment`.
    pub attachment: Attachment,
    /// `authenticatorSelection.userVerification`.
    pub user_verification: UserVerification,
    /// `residentKey == "required"` or `requireResidentKey`.
    pub resident_key_required: bool,
    /// The server's timeout, in milliseconds.
    pub timeout_ms: Option<u32>,
    /// PRF input `first`, when the page asks for PRF.
    pub prf_first: Option<Vec<u8>>,
    /// PRF input `second`.
    pub prf_second: Option<Vec<u8>>,
}

impl fmt::Debug for CreateRequest {
    // Names and ids are user data; never printed.
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("CreateRequest")
            .field("exclude_credentials", &self.exclude_credentials.len())
            .field("attachment", &self.attachment)
            .field("user_verification", &self.user_verification)
            .field("resident_key_required", &self.resident_key_required)
            .field("prf", &self.prf_first.is_some())
            .finish_non_exhaustive()
    }
}

/// An assertion, as the server's request options name it, in raw bytes.
#[derive(Clone, Default)]
pub struct GetRequest {
    /// Relying-party id.
    pub rp_id: String,
    /// The server's challenge.
    pub challenge: Vec<u8>,
    /// Credential ids the server allows; empty = any discoverable passkey.
    pub allow_credentials: Vec<Vec<u8>>,
    /// `userVerification`.
    pub user_verification: UserVerification,
    /// The server's timeout, in milliseconds.
    pub timeout_ms: Option<u32>,
    /// PRF input `first`.
    pub prf_first: Option<Vec<u8>>,
    /// PRF input `second`.
    pub prf_second: Option<Vec<u8>>,
}

impl fmt::Debug for GetRequest {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("GetRequest")
            .field("allow_credentials", &self.allow_credentials.len())
            .field("user_verification", &self.user_verification)
            .field("prf", &self.prf_first.is_some())
            .finish_non_exhaustive()
    }
}

/// A new passkey.
#[derive(Clone, Default)]
pub struct CreateResult {
    /// The exact `clientDataJSON` the authenticator signed over.
    pub client_data_json: Vec<u8>,
    /// The new credential's id.
    pub credential_id: Vec<u8>,
    /// The CBOR attestation object.
    pub attestation_object: Vec<u8>,
    /// Transports, as WebAuthn names them; may be empty.
    pub transports: Vec<String>,
    /// Whether the credential supports PRF; `None` when the system said
    /// nothing.
    pub prf_enabled: Option<bool>,
    /// PRF output for `first`, when evaluated at registration. A secret.
    pub prf_first: Option<[u8; 32]>,
    /// PRF output for `second`. A secret.
    pub prf_second: Option<[u8; 32]>,
}

impl fmt::Debug for CreateResult {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("CreateResult")
            .field("transports", &self.transports)
            .field("prf_enabled", &self.prf_enabled)
            .field("prf_first", &self.prf_first.is_some())
            .field("prf_second", &self.prf_second.is_some())
            .finish_non_exhaustive()
    }
}

/// A signed assertion.
#[derive(Clone, Default)]
pub struct GetResult {
    /// The exact `clientDataJSON` the authenticator signed over.
    pub client_data_json: Vec<u8>,
    /// The credential used.
    pub credential_id: Vec<u8>,
    /// Authenticator data.
    pub authenticator_data: Vec<u8>,
    /// The signature.
    pub signature: Vec<u8>,
    /// The user handle, when the authenticator returned one.
    pub user_handle: Option<Vec<u8>>,
    /// PRF output for `first`. A secret.
    pub prf_first: Option<[u8; 32]>,
    /// PRF output for `second`. A secret.
    pub prf_second: Option<[u8; 32]>,
}

impl fmt::Debug for GetResult {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("GetResult")
            .field("user_handle", &self.user_handle.is_some())
            .field("prf_first", &self.prf_first.is_some())
            .field("prf_second", &self.prf_second.is_some())
            .finish_non_exhaustive()
    }
}

/// Why a ceremony did not produce a credential.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PasskeyError {
    /// The person closed the sheet, or it timed out (WebAuthn's
    /// `NotAllowedError`).
    Cancelled,
    /// A registration matched an excluded credential (`InvalidStateError`).
    Excluded,
    /// This OS cannot do it (`NotSupportedError`).
    NotSupported,
    /// Anything else. The string is a short code, never user data.
    Failed(String),
}

impl fmt::Display for PasskeyError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Cancelled => f.write_str("cancelled"),
            Self::Excluded => f.write_str("excluded"),
            Self::NotSupported => f.write_str("unsupported"),
            Self::Failed(code) => write!(f, "failed: {code}"),
        }
    }
}

impl std::error::Error for PasskeyError {}

/// The window the system sheet is attached to.
///
/// Held as an address, not a pointer, so it can cross threads; the platform
/// module turns it back into a reference only where the OS allows (macOS: on
/// the main thread). The host passes its main window, which lives for the
/// whole run (closing it hides it).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WindowRef {
    /// macOS: the address of the window's content `NSView`.
    AppKitView(usize),
    /// Windows: the window's `HWND`.
    Win32(isize),
    /// No window could be named.
    Unavailable,
}

/// What this computer can do with passkeys. Cheap enough to call at start.
pub fn availability() -> Availability {
    platform::availability()
}

/// Create a passkey. Blocks until the person finishes, cancels or the
/// timeout passes; never call it from the main thread (on macOS the sheet
/// runs there).
pub fn create(window: WindowRef, request: &CreateRequest) -> Result<CreateResult, PasskeyError> {
    common::validate_create(request)?;
    platform::create(window, request)
}

/// Sign in with a passkey (an assertion). Same threading rule as [`create`].
pub fn get(window: WindowRef, request: &GetRequest) -> Result<GetResult, PasskeyError> {
    common::validate_get(request)?;
    platform::get(window, request)
}

#[cfg(test)]
mod tests {
    /// Reads this machine's answer; prints it. Run by hand with
    /// `cargo test -- --ignored --nocapture`: the result depends on the OS
    /// version and the hardware, so it asserts only what holds everywhere.
    #[test]
    #[ignore = "depends on this machine"]
    fn availability_on_this_machine() {
        let a = super::availability();
        eprintln!("availability: {a:?}");
        assert!(a.supported || (a.platform.is_none() && !a.prf));
    }
}
