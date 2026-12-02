// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import LocalAuthentication
import SwiftUI

/// The device-authentication gate in front of "Show recovery phrase": Face
/// ID, Touch ID or the device passcode (`deviceOwnerAuthentication`). A
/// seam so the screen's rule can be tested without a system prompt.
struct DeviceOwnerGate {

    enum Outcome: Equatable {
        /// The device confirmed its owner.
        case confirmed
        /// The person dismissed the prompt: nothing to say.
        case cancelled
        /// The device has no passcode, so it cannot confirm anyone.
        case unavailable
        /// The check failed.
        case failed
    }

    var authenticate: (_ reason: String) async -> Outcome

    /// The system prompt.
    static let live = DeviceOwnerGate { reason in
        let context = LAContext()
        var policyError: NSError?
        guard context.canEvaluatePolicy(.deviceOwnerAuthentication, error: &policyError) else {
            return .unavailable
        }
        do {
            return try await context.evaluatePolicy(
                .deviceOwnerAuthentication, localizedReason: reason) ? .confirmed : .failed
        } catch let error as LAError {
            switch error.code {
            case .userCancel, .appCancel, .systemCancel: return .cancelled
            case .passcodeNotSet: return .unavailable
            default: return .failed
            }
        } catch {
            return .failed
        }
    }
}

/// The recovery phrase row of Settings > Security > Protect your account
/// (`docs/ux/settings.md` section 5, amended 2026-12-02; the separate
/// Recovery page is gone): "Show recovery phrase" behind the device's own
/// check, the words in place, Hide, and under it the three-words line of a
/// device that holds the phrase. Shown only for an account whose phrase was
/// saved; the "Save a recovery phrase" row is ``AccountProtectionSection``'s.
struct RecoveryPhraseInline: View {
    @ObservedObject var authRepository: AuthRepository
    var gate: DeviceOwnerGate = .live

    /// The phrase while it is on screen; `nil` when hidden.
    @State private var shownPhrase: String?
    @State private var phraseError: UiText?
    @State private var checking = false
    /// Whether a recovery-credential replace is owed for this account on
    /// this device: the words are withheld until it succeeds.
    @State private var credentialOwed = false
    @State private var retryBusy = false
    @State private var retryError: UiText?
    @StateObject private var retryWait = RetryCountdown()
    @Environment(\.scenePhase) private var scenePhase
    @ObservedObject private var l10n = Localization.shared

    private var account: SessionAccount? {
        guard case .session(let account) = authRepository.state else { return nil }
        return account
    }

    private var phraseStoredHere: Bool {
        guard let account else { return false }
        return DevicePhrase.isStored(accountIdB64: account.accountIdB64)
    }

    /// What "Show recovery phrase" does right now (``PhraseReveal``).
    private var reveal: PhraseReveal {
        PhraseReveal.decide(replaceOwed: credentialOwed, phraseStored: phraseStoredHere)
    }

    /// The three-words line (``ThreeWords/settingsLineKey(phraseSaved:suspended:)``).
    private var wordsLineKey: String {
        ThreeWords.settingsLineKey(
            phraseSaved: phraseStoredHere,
            suspended: account.map { ThreeWordsBudgetStore().isSuspended(accountIdB64: $0.accountIdB64) } ?? false
        )
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            phraseRow
            // Section 5: under the row, on a device that holds the phrase.
            if phraseStoredHere {
                Text(l10n.t(wordsLineKey))
                    .font(.footnote)
                    .foregroundStyle(Color.lakkoTextMuted)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .padding(.vertical, 4)
        .task { credentialOwed = authRepository.sessionPublishOwed }
        // The words leave the screen when the app does.
        .onChange(of: scenePhase) { _, phase in
            if phase != .active { shownPhrase = nil }
        }
        .onDisappear { shownPhrase = nil }
    }

    // MARK: - Rows

    @ViewBuilder
    private var phraseRow: some View {
        VStack(alignment: .leading, spacing: 10) {
            Label(l10n.t("recovery.method.phrase.title"), icon: .key)
                .foregroundStyle(Color.lakkoText)
            Text(l10n.t("settings.recovery.phrase.sub"))
                .font(.footnote)
                .foregroundStyle(Color.lakkoTextMuted)
            HStack(spacing: 8) {
                LkIconView(phraseStoredHere ? .checkmarkCircleFill : .exclamationCircle, size: 20)
                    .foregroundStyle(phraseStoredHere ? Color.lakkoSuccess : Color.lakkoWarning)
                Text(l10n.t(phraseStoredHere
                     ? "settings.recovery.phrase.saved_here"
                     : "settings.recovery.phrase.not_saved_here"))
                    .font(.subheadline)
            }
            if reveal == .withheldCredentialPending {
                // The new keys are not published yet (UX 15.4): withheld
                // until the owed publish lands. While the directory's
                // cool-down runs, the minutes left and no Try again; the
                // publish runs by itself when it is over.
                TimelineView(.periodic(from: .now, by: 1)) { context in
                    withheldPhrase(publishDisplay(at: context.date))
                }
                .task(id: authRepository.keyResetPublishWait) { await retryWhenTheWaitIsOver() }
            } else if let shownPhrase {
                AuthHint(text: l10n.t("settings.recovery.phrase.confirm_show"))
                PhraseGrid(words: PhraseWords.words(of: shownPhrase))
                AuthHint(text: l10n.t("recovery_phrase.save.anyone_with_words"))
                AuthSecondaryButton(title: l10n.t("settings.recovery.phrase.hide")) {
                    self.shownPhrase = nil
                }
            } else if phraseStoredHere {
                if let phraseError {
                    AuthHint(text: phraseError.text, isError: true)
                }
                AuthSecondaryButton(
                    title: l10n.t(checking ? "common.checking" : "settings.recovery.phrase.show"),
                    icon: .eye,
                    disabled: checking,
                    action: showPhrase
                )
            }
        }
    }

    private func publishDisplay(at date: Date) -> PublishOwedDisplay {
        let wait = authRepository.keyResetPublishWait
        return PublishOwedDisplay.decide(
            copyKey: "recovery_phrase.fresh.publish_owed",
            showsWords: true,
            waitUntilMs: wait != nil && wait?.accountIdB64 == account?.accountIdB64 ? wait?.untilMs : nil,
            needsSignIn: false,
            nowMs: Int64(date.timeIntervalSince1970 * 1000))
    }

    @ViewBuilder
    private func withheldPhrase(_ display: PublishOwedDisplay) -> some View {
        switch display.message {
        case .copy(let key):
            AuthHint(text: l10n.t(key), isError: true)
            if let retryError {
                AuthHint(text: retryError.text, isError: true)
            }
            WaitNotice(countdown: retryWait)
        case .waiting(let key, let minutes):
            AuthHint(text: l10n.t(key, counts: ["minutes": UInt64(minutes)]))
        }
        if display.showsTryAgain {
            AuthSecondaryButton(
                title: l10n.t(retryBusy ? "common.checking" : "common.try_again"),
                disabled: retryBusy || retryWait.waiting,
                action: retryCredential
            )
        }
    }

    /// Sleep until the directory's cool-down is over, then publish once.
    private func retryWhenTheWaitIsOver() async {
        guard let pending = authRepository.keyResetPublishWait,
              pending.accountIdB64 == account?.accountIdB64 else { return }
        let delayMs = pending.untilMs + PublishOwedDisplay.retryMarginMs - Int64(Date().timeIntervalSince1970 * 1000)
        if delayMs > 0 {
            try? await Task.sleep(nanoseconds: UInt64(delayMs) * 1_000_000)
        }
        guard !Task.isCancelled, authRepository.keyResetPublishWait == pending else { return }
        retryCredential()
    }

    // MARK: - Actions

    /// "Show recovery phrase": the device confirms its owner first (Face
    /// ID, Touch ID or the passcode). The phrase is read from the device,
    /// never from a server.
    private func showPhrase() {
        guard !checking else { return }
        // The background retry may have settled the debt, or a debt may
        // have been recorded since the page opened: read it again.
        credentialOwed = authRepository.sessionPublishOwed
        guard reveal != .withheldCredentialPending else {
            shownPhrase = nil
            return
        }
        checking = true
        phraseError = nil
        Task {
            let outcome = await gate.authenticate(l10n.t("settings.recovery.phrase.device_auth_reason"))
            checking = false
            switch outcome {
            case .confirmed:
                credentialOwed = authRepository.sessionPublishOwed
                if credentialOwed {
                    shownPhrase = nil
                } else if let phrase = authRepository.devicePhrase() {
                    shownPhrase = phrase
                } else {
                    phraseError = .key("settings.recovery.phrase.not_saved_here")
                }
            case .cancelled:
                break
            case .unavailable:
                phraseError = .key("settings.recovery.phrase.device_auth_unavailable")
            case .failed:
                phraseError = .key("settings.recovery.phrase.device_auth_failed")
            }
        }
    }

    /// `Try again` under the withheld phrase: the same publish a session
    /// landing retries in the background. The words stay withheld until it
    /// succeeds; the person then taps "Show recovery phrase".
    private func retryCredential() {
        guard !retryBusy else { return }
        retryBusy = true
        retryError = nil
        Task {
            do {
                try await authRepository.retrySessionKeyResetPublish()
            } catch {
                if authRepository.keyResetPublishWait != nil {
                    // The directory's cool-down: the waiting copy says it.
                    retryError = nil
                } else if let secs = RetryCountdown.attemptsRetryAfterSecs(error) {
                    retryWait.start(forSecs: secs)
                } else if case .network = error as? AuthClientError {
                    retryError = .key("common.error.offline")
                } else if let err = error as? AuthClientError, let limit = AuthRateLimit.copy(for: err) {
                    retryError = UiText { limit }
                } else if error is KeyResetSignInRequired {
                    retryError = .key("recovery_phrase.fresh.sign_in_to_finish")
                } else {
                    retryError = .key("recovery_phrase.fresh.publish_error")
                }
            }
            credentialOwed = authRepository.sessionPublishOwed
            retryBusy = false
        }
    }
}
