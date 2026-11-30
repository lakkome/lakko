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
/// The recovery phrase is not on the step (2026-11-29, maintainer): the
/// "Your chats depend on your password" dialog opens after `Continue` by its
/// normal rule and offers it.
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
    }

    @State private var step: Step = .protect
    /// The passkey row (UX 19.1a, "Tapping a row"): the system sheet at
    /// once, the password screen only without a live grant.
    @StateObject private var passkey: ProtectPasskeyFlow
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
        self._passkey = StateObject(
            wrappedValue: ProtectPasskeyFlow(authRepository: authRepository, center: center))
    }

    private var account: SessionAccount? {
        guard case .session(let account) = authRepository.state else { return nil }
        return account
    }

    var body: some View {
        switch step {
        case .protect:
            if passkey.asksPassword {
                ProtectPasskeyPasswordScreen(flow: passkey, proof: passkey.proof)
            } else {
                ProtectAccountScreen(
                    center: center,
                    hasUsername: account?.username.isEmpty == false,
                    onAddEmail: { step = .email },
                    onAddAuthenticator: { step = .authenticator },
                    onAddPasskey: passkey.rowTapped,
                    onLeave: onDone,
                    required: required,
                    passkeyNote: passkey.note.map { (text: $0.text.text, isError: $0.isError) }
                )
            }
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
        }
    }
}

/// The passkey row of "Protect your account" (UX 19.1a, "Tapping a row"),
/// on the step after sign-up and at a landing (19.1c). No screen of it says
/// "passkey": the row runs the existing passkey creation (the system sheet)
/// at once when a fresh-auth grant is live (a sign-up or a password sign-in
/// in the last ten minutes), and otherwise first asks for the password on a
/// screen titled by the row. Every outcome lands back on the step: the row
/// `Done`, or one line under it.
@MainActor
final class ProtectPasskeyFlow: ObservableObject {
    /// The proof of the password screen.
    let proof: FreshAuthProofModel
    @Published private(set) var busy = false
    /// The password screen is up.
    @Published private(set) var asksPassword = false
    /// The line under the row, until the row is used again.
    @Published private(set) var note: (text: UiText, isError: Bool)?

    private let authRepository: AuthRepository
    private let center: AccountProtectionCenter

    init(authRepository: AuthRepository, center: AccountProtectionCenter) {
        self.authRepository = authRepository
        self.center = center
        self.proof = FreshAuthProofModel(surface: .addPasskey, repository: authRepository)
    }

    /// The row the person tapped, named by what unlocks this device.
    var kind: PasskeyRowKind {
        DeviceUnlockProbe.live.passkeyRowKind(passkeysUsable: true) ?? .screenLock
    }

    func rowTapped() {
        guard !busy else { return }
        note = nil
        proof.refresh()
        switch SignupPasskeyStep.onTap(proofLive: proof.proofLive) {
        case .openSheet:
            turnOn()
        case .askPassword:
            NSLog("[protect] no live fresh-auth grant, asking for the password")
            asksPassword = true
        }
    }

    /// Back from the password screen.
    func back() {
        guard !busy else { return }
        asksPassword = false
    }

    /// `Continue` on the password screen: the password is checked, then the
    /// system sheet opens. A failed check stays in the block.
    func continueWithPassword() {
        guard !busy, proof.layout.ready else { return }
        busy = true
        Task {
            let proven = await proof.ensure()
            busy = false
            guard proven else { return }
            turnOn()
        }
    }

    private func land(_ line: (text: UiText, isError: Bool)?) {
        note = line
        asksPassword = false
    }

    private func turnOn() {
        guard !busy else { return }
        guard case .session(let account) = authRepository.state,
              let secrets = authRepository.identitySecrets else {
            land((.key("common.error.session_not_ready"), true))
            return
        }
        guard let freshGrant = authRepository.liveFreshGrant() else {
            // The grant ran out on the way: the password screen.
            proof.proofExpired()
            asksPassword = true
            return
        }
        busy = true
        let nickname = Localization.text("auth.signup.passkey.default_name")
        Task {
            defer { busy = false }
            let client = WebauthnClient()
            // A password check on the way may have rotated the session.
            client.setSessionToken(authRepository.identitySecrets?.sessionToken ?? secrets.sessionToken)
            do {
                let added = try await PasskeyAdder.add(
                    client: client,
                    registration: WebauthnRegistration(),
                    userName: account.username,
                    nickname: nickname,
                    account: (accountIdBytes: secrets.accountId, accountIdB64: account.accountIdB64),
                    freshGrant: freshGrant,
                    presentationAnchor: currentPresentationAnchor()
                )
                // The keys are stored for it with nothing to choose (UX 10.2
                // steps 2 and 3).
                let outcome = await PasskeyKeysEnrollment
                    .live(authRepository: authRepository, client: client)
                    .storeAfterAdd(added)
                center.passkeyAdded()
                land(SignupPasskeyStep.keysNoteKey(outcome)
                    .map { (.key($0), false) })
            } catch {
                let failure = SignupPasskeyStep.failure(error)
                switch failure {
                case .proofNeeded:
                    // The grant ran out between the two calls: the password
                    // screen, with no error styling. Nothing was added.
                    authRepository.dropFreshAuth()
                    proof.proofExpired()
                    asksPassword = true
                case .stay, .alreadyExists, .error:
                    if failure == .error { NSLog("[protect] WARN turning on the passkey row failed") }
                    if let key = SignupPasskeyStep.noteKey(failure) {
                        land((.key(key), failure != .stay))
                    }
                }
            }
        }
    }
}

/// The password screen in front of the system sheet, shown only without a
/// live fresh-auth grant: titled by the row, "Enter your password to turn
/// on Face ID.", `Continue`.
struct ProtectPasskeyPasswordScreen: View {
    @ObservedObject var flow: ProtectPasskeyFlow
    @ObservedObject var proof: FreshAuthProofModel
    @ObservedObject private var l10n = Localization.shared

    var body: some View {
        let kind = flow.kind
        AuthScreen {
            AuthTitle(title: l10n.t(kind.titleKey), subtitle: l10n.t(kind.passwordKey))
            FreshAuthBlock(model: proof, showsHelp: false, onSubmit: flow.continueWithPassword)
            AuthPrimaryButton(
                title: l10n.t("protect.continue"),
                busy: flow.busy,
                busyTitle: l10n.t("common.checking"),
                disabled: !proof.layout.ready,
                action: flow.continueWithPassword
            )
            AuthLinkRow(title: l10n.t("common.back"), disabled: flow.busy, action: flow.back)
        }
        .task { await proof.opened() }
        .onDisappear { proof.closed() }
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

    /// The line under the row after a failure, or `nil` for none.
    static func noteKey(_ failure: Failure) -> String? {
        switch failure {
        case .stay: return cancelledKey
        case .alreadyExists: return "protect.passkey.already"
        case .error: return "protect.passkey.failed"
        case .proofNeeded: return nil
        }
    }

    /// The line under the row (still `Done`) when the passkey was made but
    /// its keys were not stored and can be (the second system sheet closed,
    /// another passkey answered it, the server or the network failed, no
    /// phrase on this device): it signs in, but cannot bring back the chats
    /// until fixed in Settings > Passkeys.
    static func keysNoteKey(_ outcome: PasskeyKeysAddOutcome) -> String? {
        switch outcome {
        // Stored, or a passkey that cannot carry keys at all (nothing to
        // fix): no line, as on web and Android.
        case .stored, .noPrf: return nil
        case .phraseMissing, .cancelled, .otherPasskey, .unavailable, .keysFailed:
            return "protect.passkey.no_keys"
        }
    }

    /// What tapping the row does (UX 19.1a, "Tapping a row").
    enum Tap: Equatable {
        /// The system sheet at once: a fresh-auth grant is live (sign-up,
        /// or a password sign-in in the last ten minutes).
        case openSheet
        /// The password screen first.
        case askPassword
    }

    static func onTap(proofLive: Bool) -> Tap {
        proofLive ? .openSheet : .askPassword
    }
}
