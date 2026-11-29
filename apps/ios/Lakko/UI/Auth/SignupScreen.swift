// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import SwiftUI

/// The sign-up form (UX spec section 5.6): username with the live
/// availability hint, name, password, confirm, Create account. Pushed
/// from ``WelcomeScreen``.
///
/// The step that follows a successful sign-up ("Protect your account") is
/// NOT rendered here: the repository lands the session
/// as part of sign-up, which replaces the anonymous stack, so the app root
/// is told through ``SignupViewModel/onSignedUp`` and shows
/// ``SignupProtectScreen`` over the session until the user is through.
public struct SignupScreen: View {

    @ObservedObject public var viewModel: SignupViewModel
    public var onNavigateToLogin: () -> Void
    @ObservedObject private var l10n = Localization.shared

    public init(
        viewModel: SignupViewModel,
        onNavigateToLogin: @escaping () -> Void = {}
    ) {
        self.viewModel = viewModel
        self.onNavigateToLogin = onNavigateToLogin
    }

    public var body: some View {
        AuthScreen {
            // `docs/ux/beta-notice.md` section 3: above the form, and above
            // the "Lakko is full" state when that replaces the form.
            BetaNoticeBanner()
            if viewModel.mode == .form {
                // `docs/ux/supporters.md` section 1.2 — a supporter place is
                // held on this device for this sign-up.
                if viewModel.placeHeld {
                    AuthHint(text: l10n.t("auth.signup.code.held"))
                }
                AuthTitle(title: l10n.t("auth.signup.title"))

                VStack(alignment: .leading, spacing: 6) {
                    AuthTextField(
                        label: l10n.t("auth.username.label"),
                        text: $viewModel.username,
                        contentType: .username,
                        disabled: viewModel.busy
                    )
                    // ADR-0048 section 4: the reason, as the user types.
                    if let hint = viewModel.usernameHint {
                        AuthHint(text: hint, isError: true)
                    } else {
                        AuthHint(text: l10n.t("auth.signup.username.hint"))
                    }
                }

                VStack(alignment: .leading, spacing: 6) {
                    AuthTextField(
                        label: l10n.t("auth.signup.name.label"),
                        placeholder: viewModel.username,
                        text: $viewModel.displayName,
                        contentType: .name,
                        capitalization: .words,
                        autocorrect: false,
                        disabled: viewModel.busy
                    )
                    if let nameError = viewModel.displayNameError {
                        AuthHint(text: nameError, isError: true)
                    } else {
                        AuthHint(text: l10n.t("auth.signup.name.hint"))
                    }
                }

                AuthSecureField(
                    label: l10n.t("auth.password.label"),
                    text: $viewModel.password,
                    contentType: .newPassword,
                    disabled: viewModel.busy
                )
                AuthHint(text: l10n.t(
                    "auth.password.hint", counts: ["count": UInt64(SignupViewModel.minPasswordLength)]))

                AuthSecureField(
                    label: l10n.t("auth.password.confirm.label"),
                    text: $viewModel.confirm,
                    contentType: .newPassword,
                    disabled: viewModel.busy,
                    submitLabel: .go,
                    onSubmit: viewModel.onSubmit
                )

                if let error = viewModel.error {
                    AuthHint(text: error, isError: true)
                }

                // ADR-0054 S4 / `docs/ux/anti-abuse.md` section 1: the one heavy
                // wait in the app. The button becomes a disabled working row, one
                // line below it, and `Cancel` back to the filled-in form.
                AuthPrimaryButton(
                    title: l10n.t(viewModel.rateLimited ? "common.try_again" : "auth.signup.submit"),
                    busy: viewModel.busy,
                    busyTitle: SignupViewModel.workingTitle,
                    action: viewModel.rateLimited ? viewModel.onTryAgain : viewModel.onSubmit
                )
                LegalSignupNotice()
                if viewModel.busy {
                    AuthHint(text: SignupViewModel.workingNote)
                    if viewModel.cancellable {
                        AuthSecondaryButton(title: l10n.t("common.cancel"), action: viewModel.onCancel)
                    }
                }

                AuthLinkRow(
                    message: "auth.signup.have_account",
                    title: l10n.t("auth.login.submit"),
                    disabled: viewModel.busy,
                    action: onNavigateToLogin
                )
            } else if viewModel.mode == .supporterCode {
                // `docs/ux/supporters.md` section 1.1 — the code entry, in
                // place of the full state.
                AuthTitle(title: l10n.t("auth.signup.code.title"))
                VStack(alignment: .leading, spacing: 6) {
                    // The body line labels the field.
                    AuthTextField(
                        label: l10n.t("auth.signup.code.body"),
                        text: $viewModel.supporterCode,
                        contentType: .oneTimeCode,
                        capitalization: .characters,
                        autocorrect: false,
                        disabled: viewModel.codeChecking,
                        submitLabel: .go,
                        onSubmit: viewModel.onSubmitSupporterCode
                    )
                    if let line = viewModel.codeLine {
                        AuthHint(text: l10n.t(line.key), isError: true)
                    }
                }
                AuthPrimaryButton(
                    title: l10n.t("auth.signup.code.continue"),
                    busy: viewModel.codeChecking,
                    busyTitle: l10n.t("auth.signup.code.checking"),
                    disabled: !viewModel.canContinueCode,
                    action: viewModel.onSubmitSupporterCode
                )
                AuthSecondaryButton(
                    title: l10n.t("auth.signup.code.back"),
                    disabled: viewModel.codeChecking,
                    action: viewModel.onSupporterCodeBack
                )
            } else {
                // `docs/ux/beta-account-cap.md` section 2 — the beta is full.
                // `docs/ux/supporters.md` section 1.2 — a held place another
                // account already spent says so above it.
                if viewModel.codeUsed {
                    AuthHint(text: l10n.t("auth.signup.code.used"), isError: true)
                }
                AuthTitle(
                    title: l10n.t("auth.signup.closed.title"),
                    subtitle: l10n.t("auth.signup.closed.body"))
                AuthPrimaryButton(
                    title: l10n.t("auth.signup.closed.retry"),
                    busy: viewModel.mode == .checking,
                    busyTitle: l10n.t("auth.signup.closed.checking"),
                    action: viewModel.onRetryOpen
                )
                AuthSecondaryButton(
                    title: l10n.t("auth.signup.closed.log_in"),
                    disabled: viewModel.mode == .checking,
                    action: onNavigateToLogin
                )
                AuthLinkRow(
                    title: l10n.t("auth.signup.code.link"),
                    disabled: viewModel.mode == .checking,
                    action: viewModel.onOpenSupporterCode
                )
            }
        }
        .navigationTitle("")
        .navigationBarTitleDisplayMode(.inline)
        // The beta account cap: asked when the screen opens.
        .task { await viewModel.onAppear() }
        // Leaving the screen while working cancels the work.
        .onDisappear { viewModel.onCancel() }
    }
}

/// The step after sign-up, shown by the app root over the freshly landed
/// session; `onDone` lets the session through (UX 19.1a). The same step is
/// shown at any later landing of an account with a username and no second
/// way in (`required`, UX 19.1c).
///
/// "Protect your account": a second way to confirm it is you is required:
/// `Add an email`, `Use an authenticator app` or `Create a passkey`. Each
/// runs its flow and returns here with its row marked done; `Continue` is
/// the only way off the step and is enabled once one of the three is done.
/// `Save a recovery phrase`, the first row (Recommended), does not count
/// toward `Continue` and returns here too.
/// The passkey row runs the existing passkey creation under sign-up's fresh
/// grant; the keys are then stored for the passkey with nothing to choose,
/// wherever the platform can carry them (UX `docs/ux/identity-recovery.md`
/// 10.2).
struct SignupProtectScreen: View {
    @ObservedObject var authRepository: AuthRepository
    @ObservedObject var center: AccountProtectionCenter
    /// The landing rule put the step here (UX 19.1c).
    var required = false
    let onDone: () -> Void

    private enum Step: Equatable {
        case protect
        case email
        case authenticator
        case phrase
        case passkey
        /// The result line of the passkey step, then back to the step.
        case result(UiText)
    }

    @State private var step: Step = .protect
    @State private var busy = false
    @State private var error: UiText?
    /// The sheet of the passkey row was dismissed: one plain line under the
    /// row, until the row is used again.
    @State private var passkeyCancelled = false
    /// UX 17.1 — the proof block of the passkey step, the same one Settings
    /// > Passkeys draws. Absent while the proof of the signup finish is
    /// live; on screen once the step sat open past its ten minutes.
    @StateObject private var proof: FreshAuthProofModel
    @ObservedObject private var l10n = Localization.shared

    init(
        authRepository: AuthRepository,
        center: AccountProtectionCenter,
        required: Bool = false,
        onDone: @escaping () -> Void
    ) {
        self.authRepository = authRepository
        self.center = center
        self.required = required
        self.onDone = onDone
        self._proof = StateObject(
            wrappedValue: FreshAuthProofModel(surface: .addPasskey, repository: authRepository))
    }

    private var account: SessionAccount? {
        guard case .session(let account) = authRepository.state else { return nil }
        return account
    }

    /// Back to the step with the passkey row marked done.
    private func passkeyDone() {
        center.passkeyAdded()
        step = .protect
    }

    var body: some View {
        switch step {
        case .protect:
            ProtectAccountScreen(
                center: center,
                hasUsername: account?.username.isEmpty == false,
                onAddEmail: { step = .email },
                onAddAuthenticator: { step = .authenticator },
                onAddPasskey: {
                    error = nil
                    passkeyCancelled = false
                    step = .passkey
                },
                onSavePhrase: { step = .phrase },
                onLeave: {
                    // The step said it; the app does not say it again.
                    center.closePasswordOnlyNoticeAfterSignUp(accountIdB64: account?.accountIdB64)
                    onDone()
                },
                required: required,
                passkeyNote: passkeyCancelled
                    ? (text: l10n.t(SignupPasskeyStep.cancelledKey), isError: false) : nil
            )
        case .email:
            // Sign-up counts as the proof: nothing more is asked here.
            VStack(spacing: 0) {
                RecoveryEmailScreen(
                    authRepository: authRepository, center: center, onDone: { step = .protect })
                AuthLinkRow(title: l10n.t("common.back"), action: { step = .protect })
                    .padding(.bottom, 16)
            }
            .background(Color.lakkoBackground.ignoresSafeArea())
        case .authenticator:
            AuthenticatorSetupScreen(
                authRepository: authRepository, atSignUp: true,
                onSetUp: { center.authenticatorAdded() },
                onClose: { step = .protect })
        case .phrase:
            // Saving a phrase changes no key (UX 19.5): the words the device
            // holds are shown and confirmed, and the step is returned to.
            VStack(spacing: 0) {
                SavePhraseScreen(
                    authRepository: authRepository, center: center,
                    onDone: { step = .protect })
                AuthLinkRow(title: l10n.t("common.back"), action: { step = .protect })
                    .padding(.bottom, 16)
            }
            .background(Color.lakkoBackground.ignoresSafeArea())
        case .passkey:
            AuthScreen {
                AuthTitle(
                    title: l10n.t("protect.passkey.title"),
                    subtitle: l10n.t("protect.passkey.body"))
                FreshAuthBlock(model: proof, onSubmit: addPasskey)
                if let error {
                    AuthHint(text: error.text, isError: true)
                }
                AuthPrimaryButton(
                    title: l10n.t("auth.signup.passkey.add"),
                    busy: busy,
                    busyTitle: l10n.t(
                        SignupPasskeyStep.busyTitleKey(checkingProof: proof.layout.working)),
                    disabled: !proof.layout.ready,
                    action: addPasskey
                )
                AuthLinkRow(title: l10n.t("common.back"), disabled: busy, action: { step = .protect })
            }
            .task { await proof.opened() }
            .onDisappear { proof.closed() }
        case .result(let line):
            AuthScreen {
                AuthTitle(title: l10n.t("protect.passkey.title"))
                AuthHint(text: line.text)
                AuthPrimaryButton(title: l10n.t("protect.continue"), action: passkeyDone)
            }
        }
    }

    private func addPasskey() {
        guard !busy, proof.layout.ready else { return }
        guard let account, let secrets = authRepository.identitySecrets else {
            error = .key("common.error.session_not_ready")
            return
        }
        busy = true
        error = nil
        Task {
            defer { busy = false }
            // The fresh-auth proof first: the proof of the signup finish is
            // live here, and nothing is asked. Past its ten minutes the
            // block is on screen and its password is checked now; a failure
            // stays in the block.
            guard await proof.ensure(), let freshGrant = authRepository.liveFreshGrant() else {
                if proof.proofLive { proof.proofExpired() }
                return
            }
            let client = WebauthnClient()
            // The proof may have rotated the session.
            client.setSessionToken(authRepository.identitySecrets?.sessionToken ?? secrets.sessionToken)
            do {
                let added = try await PasskeyAdder.add(
                    client: client,
                    registration: WebauthnRegistration(),
                    userName: account.username,
                    nickname: l10n.t("auth.signup.passkey.default_name"),
                    account: (accountIdBytes: secrets.accountId, accountIdB64: account.accountIdB64),
                    freshGrant: freshGrant,
                    presentationAnchor: currentPresentationAnchor()
                )
                // The passkey is added; its keys are stored with nothing to
                // choose (UX 10.2 steps 2 and 3).
                let outcome = await PasskeyKeysEnrollment
                    .live(authRepository: authRepository, client: client)
                    .storeAfterAdd(added)
                step = .result(outcome.message(nickname: added.nickname))
            } catch {
                switch SignupPasskeyStep.failure(error) {
                case .stay:
                    // The system sheet was dismissed: back on the step, one
                    // plain line under the passkey row.
                    passkeyCancelled = true
                    step = .protect
                case .proofNeeded:
                    // The proof ran out between the two calls: the block
                    // appears, with no error styling. Nothing was added.
                    authRepository.dropFreshAuth()
                    proof.proofExpired()
                case .alreadyExists:
                    self.error = .key("settings.passkeys.error.already_exists")
                case .error:
                    NSLog("[signup] WARN adding a passkey failed")
                    self.error = .key("auth.signup.passkey.error")
                }
            }
        }
    }
}

/// The pure decisions of the passkey row's sub-step.
enum SignupPasskeyStep {

    /// The line under the passkey row after a dismissed sheet.
    static let cancelledKey = "protect.passkey.cancelled"

    enum Failure: Equatable {
        /// The passkey sheet was dismissed: not an error; back on the step
        /// with ``cancelledKey`` under the passkey row.
        case stay
        /// `403 fresh-auth-required`: the proof block appears.
        case proofNeeded
        /// The device's passkey provider already holds a passkey for this
        /// account: nothing was created, and it is not a device failure.
        case alreadyExists
        case error
    }

    /// What a failed add leaves on the step.
    static func failure(_ error: Error) -> Failure {
        if AuthErrorCopy.isPasskeyCancelled(error) { return .stay }
        if case .alreadyExists = error as? WebauthnRegistration.RegistrationError { return .alreadyExists }
        if FreshAuthRefusal.isRequired(error) { return .proofNeeded }
        return .error
    }

    /// The button's working word: the password check of the proof block,
    /// then the platform's passkey sheet.
    static func busyTitleKey(checkingProof: Bool) -> String {
        checkingProof ? "common.checking" : "recovery.passkey.waiting"
    }
}
