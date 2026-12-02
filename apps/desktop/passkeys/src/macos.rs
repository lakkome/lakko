// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! macOS: AuthenticationServices.
//!
//! A ceremony is one `ASAuthorizationController` with one platform
//! public-key credential request, run on the main thread (AppKit and the
//! controller require it) and attached to the main Lakko window. The caller
//! blocks on a channel; the controller's delegate, a small Objective-C class
//! defined here, reads the system's answer on the main thread and sends it
//! back. One ceremony runs at a time.
//!
//! What the system needs and this code cannot check: the app must carry the
//! `com.apple.developer.associated-domains` entitlement with
//! `webcredentials:<rp id>`, an embedded provisioning profile that allows
//! it, and the relying party must list the app's `<team>.<bundle id>` in its
//! apple-app-site-association. Without them the controller fails (an
//! `ASAuthorizationError` 1004, reported as `Failed("as-1004")`).
//!
//! Version gates, read once from `NSProcessInfo`: passkeys from macOS 13
//! (`ASAuthorizationController.cancel`, the platform provider as shipped
//! with passkeys); PRF from macOS 15 (`ASAuthorizationPublicKeyCredentialPRF*`);
//! `excludedCredentials` from macOS 14.4, set through `msg_send!` because the
//! `objc2-authentication-services` 0.3 binding does not have it, and only
//! when the request answers to the selector.

use std::cell::{Cell, RefCell};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc;
use std::time::Duration;

use dispatch2::{run_on_main, DispatchQueue};
use objc2::rc::Retained;
use objc2::runtime::{AnyObject, ProtocolObject};
use objc2::{
    define_class, msg_send, sel, AnyThread, DefinedClass, MainThreadMarker, MainThreadOnly,
};
use objc2_app_kit::{NSView, NSWindow};
use objc2_authentication_services::{
    ASAuthorization, ASAuthorizationController, ASAuthorizationControllerDelegate,
    ASAuthorizationControllerPresentationContextProviding, ASAuthorizationErrorDomain,
    ASAuthorizationPlatformPublicKeyCredentialAssertion,
    ASAuthorizationPlatformPublicKeyCredentialAssertionRequest,
    ASAuthorizationPlatformPublicKeyCredentialDescriptor,
    ASAuthorizationPlatformPublicKeyCredentialProvider,
    ASAuthorizationPlatformPublicKeyCredentialRegistration,
    ASAuthorizationPlatformPublicKeyCredentialRegistrationRequest,
    ASAuthorizationPublicKeyCredentialAssertion,
    ASAuthorizationPublicKeyCredentialAssertionRequest,
    ASAuthorizationPublicKeyCredentialAttestationKindNone,
    ASAuthorizationPublicKeyCredentialPRFAssertionInput,
    ASAuthorizationPublicKeyCredentialPRFAssertionInputValues,
    ASAuthorizationPublicKeyCredentialPRFRegistrationInput,
    ASAuthorizationPublicKeyCredentialRegistration,
    ASAuthorizationPublicKeyCredentialRegistrationRequest,
    ASAuthorizationPublicKeyCredentialUserVerificationPreference,
    ASAuthorizationPublicKeyCredentialUserVerificationPreferenceDiscouraged,
    ASAuthorizationPublicKeyCredentialUserVerificationPreferencePreferred,
    ASAuthorizationPublicKeyCredentialUserVerificationPreferenceRequired, ASAuthorizationRequest,
    ASPublicKeyCredential,
};
use objc2_foundation::{
    NSArray, NSData, NSError, NSObject, NSObjectProtocol, NSOperatingSystemVersion, NSProcessInfo,
    NSString,
};
use objc2_local_authentication::{LABiometryType, LAContext, LAPolicy};

use crate::common::{map_as_error, prf_output, timeout_ms};
use crate::{
    Availability, CreateRequest, CreateResult, GetRequest, GetResult, PasskeyError, PlatformMethod,
    UserVerification, WindowRef,
};

/// How long after the request's own timeout the caller stops waiting for
/// the delegate and cancels the controller. Chosen.
const GRACE: Duration = Duration::from_mins(1);

fn os_at_least(major: isize, minor: isize) -> bool {
    let v = NSOperatingSystemVersion {
        majorVersion: major,
        minorVersion: minor,
        patchVersion: 0,
    };
    NSProcessInfo::processInfo().isOperatingSystemAtLeastVersion(v)
}

fn passkeys_supported() -> bool {
    os_at_least(13, 0)
}

fn prf_supported() -> bool {
    os_at_least(15, 0)
}

/// Whether this Mac has a Touch ID sensor the person can use now.
fn touch_id() -> bool {
    // SAFETY: `LAContext` is an `AnyThread` class; `new` has no
    // preconditions.
    let context = unsafe { LAContext::new() };
    // SAFETY: a plain query with a valid policy constant; it shows no UI.
    // `biometryType` is meaningful only after this call, which is why it is
    // made first.
    let usable = unsafe {
        context.canEvaluatePolicy_error(LAPolicy::DeviceOwnerAuthenticationWithBiometrics)
    }
    .is_ok();
    // SAFETY: a property read on the context above.
    usable && unsafe { context.biometryType() } == LABiometryType::TouchID
}

pub(crate) fn availability() -> Availability {
    if !passkeys_supported() {
        return Availability::default();
    }
    Availability {
        supported: true,
        platform: touch_id().then_some(PlatformMethod::TouchId),
        prf: prf_supported(),
    }
}

/// What a delegate sends back.
enum Outcome {
    Created(Result<CreateResult, PasskeyError>),
    Got(Result<GetResult, PasskeyError>),
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Kind {
    Create,
    Get,
}

struct DelegateIvars {
    generation: u64,
    kind: Kind,
    prf: bool,
    window: Retained<NSWindow>,
    sender: RefCell<Option<mpsc::Sender<Outcome>>>,
}

define_class!(
    // SAFETY:
    // - NSObject has no subclassing requirements.
    // - `Delegate` does not implement `Drop`.
    // - It is main-thread-only: the controller calls it on the main thread,
    //   and its ivars hold a main-thread `NSWindow`.
    #[unsafe(super(NSObject))]
    #[thread_kind = MainThreadOnly]
    #[name = "LakkoDesktopPasskeyDelegate"]
    #[ivars = DelegateIvars]
    struct Delegate;

    unsafe impl NSObjectProtocol for Delegate {}

    unsafe impl ASAuthorizationControllerDelegate for Delegate {
        #[unsafe(method(authorizationController:didCompleteWithAuthorization:))]
        fn did_complete(
            &self,
            _controller: &ASAuthorizationController,
            authorization: &ASAuthorization,
        ) {
            // SAFETY: a property read on the object the system just handed
            // to its delegate.
            let credential = unsafe { authorization.credential() };
            let any: &AnyObject = credential.as_ref();
            let outcome = match self.ivars().kind {
                Kind::Create => Outcome::Created(read_registration(any, self.ivars().prf)),
                Kind::Get => Outcome::Got(read_assertion(any, self.ivars().prf)),
            };
            self.finish(outcome);
        }

        #[unsafe(method(authorizationController:didCompleteWithError:))]
        fn did_fail(&self, _controller: &ASAuthorizationController, error: &NSError) {
            let err = map_ns_error(error);
            let outcome = match self.ivars().kind {
                Kind::Create => Outcome::Created(Err(err)),
                Kind::Get => Outcome::Got(Err(err)),
            };
            self.finish(outcome);
        }
    }

    unsafe impl ASAuthorizationControllerPresentationContextProviding for Delegate {
        #[unsafe(method_id(presentationAnchorForAuthorizationController:))]
        fn anchor(&self, _controller: &ASAuthorizationController) -> Retained<NSWindow> {
            self.ivars().window.clone()
        }
    }
);

impl Delegate {
    fn new(mtm: MainThreadMarker, ivars: DelegateIvars) -> Retained<Self> {
        let this = mtm.alloc::<Self>().set_ivars(ivars);
        // SAFETY: NSObject's designated initialiser on a fresh allocation.
        unsafe { msg_send![super(this), init] }
    }

    fn finish(&self, outcome: Outcome) {
        if let Some(sender) = self.ivars().sender.borrow_mut().take() {
            // The caller may have stopped waiting (timeout); nothing to do.
            let _ = sender.send(outcome);
        }
        // Release the controller and this delegate after the callback has
        // returned, never from inside it.
        let generation = self.ivars().generation;
        DispatchQueue::main().exec_async(move || release(generation));
    }
}

/// The ceremony in flight on the main thread: its number, the controller and
/// the delegate the controller holds only weakly.
struct Current {
    generation: u64,
    controller: Retained<ASAuthorizationController>,
    _delegate: Retained<Delegate>,
}

thread_local! {
    // Only ever touched on the main thread.
    static CURRENT: RefCell<Option<Current>> = const { RefCell::new(None) };
    static BUSY: Cell<bool> = const { Cell::new(false) };
}

static GENERATION: AtomicU64 = AtomicU64::new(1);

/// Drop the ceremony `generation` if it is still the current one.
fn release(generation: u64) {
    CURRENT.with(|c| {
        let mut c = c.borrow_mut();
        if c.as_ref().is_some_and(|cur| cur.generation == generation) {
            *c = None;
            BUSY.with(|b| b.set(false));
        }
    });
}

/// Cancel the ceremony `generation` (the caller gave up waiting).
fn cancel(generation: u64) {
    let current = CURRENT.with(|c| {
        let mut c = c.borrow_mut();
        if c.as_ref().is_some_and(|cur| cur.generation == generation) {
            BUSY.with(|b| b.set(false));
            c.take()
        } else {
            None
        }
    });
    if let Some(cur) = current {
        // SAFETY: `cancel` exists from macOS 13, which `availability` and the
        // callers require; called on the main thread on a live controller.
        unsafe { cur.controller.cancel() };
    }
}

fn map_ns_error(error: &NSError) -> PasskeyError {
    // SAFETY: reading an immutable framework constant.
    let domain = unsafe { ASAuthorizationErrorDomain };
    if &*error.domain() == domain {
        map_as_error(error.code())
    } else {
        PasskeyError::Failed("ns-error".to_owned())
    }
}

/// `None` when the framework does not export the constant (an older macOS).
fn uv_preference(
    uv: UserVerification,
) -> Option<&'static ASAuthorizationPublicKeyCredentialUserVerificationPreference> {
    // SAFETY: reading immutable framework constants (weakly linked).
    unsafe {
        match uv {
            UserVerification::Required => {
                ASAuthorizationPublicKeyCredentialUserVerificationPreferenceRequired
            },
            UserVerification::Preferred => {
                ASAuthorizationPublicKeyCredentialUserVerificationPreferencePreferred
            },
            UserVerification::Discouraged => {
                ASAuthorizationPublicKeyCredentialUserVerificationPreferenceDiscouraged
            },
        }
    }
}

fn prf_values(
    first: &[u8],
    second: Option<&[u8]>,
) -> Retained<ASAuthorizationPublicKeyCredentialPRFAssertionInputValues> {
    let first = NSData::with_bytes(first);
    let second = second.map(NSData::with_bytes);
    // SAFETY: the designated initialiser with two `NSData` arguments, the
    // second optional, as the header declares (macOS 15; callers check).
    unsafe {
        ASAuthorizationPublicKeyCredentialPRFAssertionInputValues::initWithSaltInput1_saltInput2(
            ASAuthorizationPublicKeyCredentialPRFAssertionInputValues::alloc(),
            &first,
            second.as_deref(),
        )
    }
}

fn descriptors(
    ids: &[Vec<u8>],
) -> Retained<NSArray<ASAuthorizationPlatformPublicKeyCredentialDescriptor>> {
    let items: Vec<Retained<ASAuthorizationPlatformPublicKeyCredentialDescriptor>> = ids
        .iter()
        .map(|id| {
            let data = NSData::with_bytes(id);
            // SAFETY: the designated initialiser with an `NSData` id.
            unsafe {
                ASAuthorizationPlatformPublicKeyCredentialDescriptor::initWithCredentialID(
                    ASAuthorizationPlatformPublicKeyCredentialDescriptor::alloc(),
                    &data,
                )
            }
        })
        .collect();
    NSArray::from_retained_slice(&items)
}

fn provider(rp_id: &str) -> Retained<ASAuthorizationPlatformPublicKeyCredentialProvider> {
    let rp = NSString::from_str(rp_id);
    // SAFETY: the designated initialiser with the relying-party id.
    unsafe {
        ASAuthorizationPlatformPublicKeyCredentialProvider::initWithRelyingPartyIdentifier(
            ASAuthorizationPlatformPublicKeyCredentialProvider::alloc(),
            &rp,
        )
    }
}

fn registration_request(r: &CreateRequest, prf: bool) -> Retained<ASAuthorizationRequest> {
    let provider = provider(&r.rp_id);
    let challenge = NSData::with_bytes(&r.challenge);
    let name = NSString::from_str(&r.user_name);
    let user_id = NSData::with_bytes(&r.user_id);
    // SAFETY: the factory method with the three arguments its header
    // declares; the request is used on this (main) thread only.
    let request: Retained<ASAuthorizationPlatformPublicKeyCredentialRegistrationRequest> = unsafe {
        provider.createCredentialRegistrationRequestWithChallenge_name_userID(
            &challenge, &name, &user_id,
        )
    };
    let display = NSString::from_str(&r.user_display_name);
    // SAFETY: setters of the registration-request protocol the class
    // conforms to, given values of the declared types.
    unsafe {
        request.setDisplayName(Some(&display));
        if let Some(uv) = uv_preference(r.user_verification) {
            request.setUserVerificationPreference(uv);
        }
        if let Some(none) = ASAuthorizationPublicKeyCredentialAttestationKindNone {
            request.setAttestationPreference(none);
        }
    }
    if !r.exclude_credentials.is_empty() {
        let responds: bool = request.respondsToSelector(sel!(setExcludedCredentials:));
        if responds {
            let list = descriptors(&r.exclude_credentials);
            // SAFETY: the request answers to `setExcludedCredentials:`
            // (macOS 14.4+), which takes an `NSArray` of platform
            // credential descriptors and returns nothing.
            let () = unsafe { msg_send![&*request, setExcludedCredentials: &*list] };
        }
    }
    if prf {
        let input = match &r.prf_first {
            Some(first) => {
                let values = prf_values(first, r.prf_second.as_deref());
                // SAFETY: the designated initialiser with input values.
                unsafe {
                    ASAuthorizationPublicKeyCredentialPRFRegistrationInput::initWithInputValues(
                        ASAuthorizationPublicKeyCredentialPRFRegistrationInput::alloc(),
                        Some(&values),
                    )
                }
            },
            // SAFETY: a class factory with no arguments.
            None => unsafe {
                ASAuthorizationPublicKeyCredentialPRFRegistrationInput::checkForSupport()
            },
        };
        // SAFETY: `setPrf:` exists from macOS 15, which `prf` was derived
        // from.
        unsafe { request.setPrf(Some(&input)) };
    }
    Retained::into_super(request)
}

fn assertion_request(r: &GetRequest, prf: bool) -> Retained<ASAuthorizationRequest> {
    let provider = provider(&r.rp_id);
    let challenge = NSData::with_bytes(&r.challenge);
    // SAFETY: the factory method with the challenge.
    let request: Retained<ASAuthorizationPlatformPublicKeyCredentialAssertionRequest> =
        unsafe { provider.createCredentialAssertionRequestWithChallenge(&challenge) };
    // SAFETY: setters of the assertion-request protocol and class with
    // values of the declared types.
    unsafe {
        if let Some(uv) = uv_preference(r.user_verification) {
            request.setUserVerificationPreference(uv);
        }
        if !r.allow_credentials.is_empty() {
            request.setAllowedCredentials(&descriptors(&r.allow_credentials));
        }
    }
    if prf {
        if let Some(first) = &r.prf_first {
            let values = prf_values(first, r.prf_second.as_deref());
            // SAFETY: the designated initialiser; one set of input values
            // for every credential, none per credential.
            let input = unsafe {
                ASAuthorizationPublicKeyCredentialPRFAssertionInput::initWithInputValues_perCredentialInputValues(
                    ASAuthorizationPublicKeyCredentialPRFAssertionInput::alloc(),
                    Some(&values),
                    None,
                )
            };
            // SAFETY: `setPrf:` exists from macOS 15.
            unsafe { request.setPrf(Some(&input)) };
        }
    }
    Retained::into_super(request)
}

fn read_registration(any: &AnyObject, prf: bool) -> Result<CreateResult, PasskeyError> {
    let Some(reg) = any.downcast_ref::<ASAuthorizationPlatformPublicKeyCredentialRegistration>()
    else {
        return Err(PasskeyError::Failed("unexpected-credential".to_owned()));
    };
    // SAFETY: property reads on the credential the system returned.
    let (client_data, credential_id, attestation) = unsafe {
        (
            reg.rawClientDataJSON(),
            reg.credentialID(),
            reg.rawAttestationObject(),
        )
    };
    let Some(attestation) = attestation else {
        return Err(PasskeyError::Failed("no-attestation".to_owned()));
    };
    let mut result = CreateResult {
        client_data_json: client_data.to_vec(),
        credential_id: credential_id.to_vec(),
        attestation_object: attestation.to_vec(),
        ..CreateResult::default()
    };
    if prf {
        // SAFETY: `prf` exists from macOS 15, which `prf` was derived from.
        if let Some(out) = unsafe { reg.prf() } {
            // SAFETY: property reads on the output object.
            let (supported, first, second) =
                unsafe { (out.isSupported(), out.first(), out.second()) };
            result.prf_enabled = Some(supported);
            result.prf_first = first.and_then(|d| prf_output(&d.to_vec()));
            result.prf_second = second.and_then(|d| prf_output(&d.to_vec()));
        }
    }
    Ok(result)
}

fn read_assertion(any: &AnyObject, prf: bool) -> Result<GetResult, PasskeyError> {
    let Some(assertion) = any.downcast_ref::<ASAuthorizationPlatformPublicKeyCredentialAssertion>()
    else {
        return Err(PasskeyError::Failed("unexpected-credential".to_owned()));
    };
    // SAFETY: property reads on the credential the system returned.
    let (client_data, credential_id, auth_data, signature, user_id) = unsafe {
        (
            assertion.rawClientDataJSON(),
            assertion.credentialID(),
            assertion.rawAuthenticatorData(),
            assertion.signature(),
            assertion.userID(),
        )
    };
    let user_id = user_id.to_vec();
    let mut result = GetResult {
        client_data_json: client_data.to_vec(),
        credential_id: credential_id.to_vec(),
        authenticator_data: auth_data.to_vec(),
        signature: signature.to_vec(),
        user_handle: (!user_id.is_empty()).then_some(user_id),
        ..GetResult::default()
    };
    if prf {
        // SAFETY: `prf` exists from macOS 15.
        if let Some(out) = unsafe { assertion.prf() } {
            // SAFETY: property reads on the output object.
            let (first, second) = unsafe { (out.first(), out.second()) };
            result.prf_first = prf_output(&first.to_vec());
            result.prf_second = second.and_then(|d| prf_output(&d.to_vec()));
        }
    }
    Ok(result)
}

/// Start a ceremony on the main thread. Returns its generation.
fn start(
    mtm: MainThreadMarker,
    window: WindowRef,
    kind: Kind,
    prf: bool,
    request: Retained<ASAuthorizationRequest>,
    sender: mpsc::Sender<Outcome>,
) -> Result<u64, PasskeyError> {
    if BUSY.with(Cell::get) {
        return Err(PasskeyError::Failed("busy".to_owned()));
    }
    let WindowRef::AppKitView(addr) = window else {
        return Err(PasskeyError::Failed("no-window".to_owned()));
    };
    let ptr = addr as *mut NSView;
    // SAFETY: `addr` is the address of the main window's content view, read
    // by the host from the window's raw handle; that window lives for the
    // whole run (closing it hides it), and this runs on the main thread,
    // where AppKit objects may be used. `retain` returns `None` for null.
    let Some(view) = (unsafe { Retained::retain(ptr) }) else {
        return Err(PasskeyError::Failed("no-window".to_owned()));
    };
    let Some(ns_window) = view.window() else {
        return Err(PasskeyError::Failed("no-window".to_owned()));
    };
    let generation = GENERATION.fetch_add(1, Ordering::Relaxed);
    let delegate = Delegate::new(
        mtm,
        DelegateIvars {
            generation,
            kind,
            prf,
            window: ns_window,
            sender: RefCell::new(Some(sender)),
        },
    );
    let requests = NSArray::from_retained_slice(&[request]);
    // SAFETY: the designated initialiser with one request.
    let controller = unsafe {
        ASAuthorizationController::initWithAuthorizationRequests(
            ASAuthorizationController::alloc(),
            &requests,
        )
    };
    // SAFETY: the delegate and the presentation provider are the same
    // main-thread object, kept alive in `CURRENT` until the ceremony ends;
    // `performRequests` is called once, on the main thread.
    unsafe {
        controller.setDelegate(Some(ProtocolObject::from_ref(&*delegate)));
        controller.setPresentationContextProvider(Some(ProtocolObject::from_ref(&*delegate)));
    }
    BUSY.with(|b| b.set(true));
    CURRENT.with(|c| {
        *c.borrow_mut() = Some(Current {
            generation,
            controller: controller.clone(),
            _delegate: delegate,
        });
    });
    // SAFETY: see above.
    unsafe { controller.performRequests() };
    Ok(generation)
}

fn run<F>(
    window: WindowRef,
    timeout: Option<u32>,
    kind: Kind,
    build: F,
) -> Result<Outcome, PasskeyError>
where
    F: FnOnce(bool) -> Retained<ASAuthorizationRequest> + Send,
{
    if !passkeys_supported() {
        return Err(PasskeyError::NotSupported);
    }
    if MainThreadMarker::new().is_some() {
        // Waiting here would block the thread the sheet runs on.
        return Err(PasskeyError::Failed("main-thread".to_owned()));
    }
    let prf = prf_supported();
    let (sender, receiver) = mpsc::channel();
    let generation = run_on_main(move |mtm| start(mtm, window, kind, prf, build(prf), sender))?;
    let wait = Duration::from_millis(u64::from(timeout_ms(timeout))) + GRACE;
    if let Ok(outcome) = receiver.recv_timeout(wait) {
        Ok(outcome)
    } else {
        run_on_main(move |_| cancel(generation));
        Err(PasskeyError::Cancelled)
    }
}

pub(crate) fn create(
    window: WindowRef,
    request: &CreateRequest,
) -> Result<CreateResult, PasskeyError> {
    let r = request.clone();
    match run(window, request.timeout_ms, Kind::Create, move |prf| {
        registration_request(&r, prf)
    })? {
        Outcome::Created(result) => result,
        Outcome::Got(_) => Err(PasskeyError::Failed("unexpected-credential".to_owned())),
    }
}

pub(crate) fn get(window: WindowRef, request: &GetRequest) -> Result<GetResult, PasskeyError> {
    let r = request.clone();
    match run(window, request.timeout_ms, Kind::Get, move |prf| {
        assertion_request(&r, prf)
    })? {
        Outcome::Got(result) => result,
        Outcome::Created(_) => Err(PasskeyError::Failed("unexpected-credential".to_owned())),
    }
}
