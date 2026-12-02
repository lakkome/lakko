// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import { createResource, createSignal, onCleanup, Show, type JSX } from "solid-js";

import { useAuth } from "../AuthContext";
import { showPhraseOffered, threeWordsShown } from "./account-protection";
import { phraseRevealStep, publishOwedView } from "../key-reset-owed";
import { createPublishWaitClock, directoryCooldownOf } from "../publish-wait-clock";
import { authLimitMessage, isOffline, screenText } from "../auth-error-copy";
import { phraseWords } from "../phrase-confirm";
import { WaitNotice } from "../recover/FormNotices";
import { isThreeWordsSuspended, threeWordsSettingsLine as threeWordsLine } from "../recover/three-words";
import { attemptsRetryAfterSecs, createRetryCountdown } from "../recover/retry-countdown";
import { Icon } from "../../ui/icons";
import { PasswordField } from "../../ui/PasswordField";
import { PhraseGrid } from "../../ui/PhraseGrid";
import { t } from "../../l10n";

/**
 * Settings > Security > Protect your account: the `Recovery phrase` row
 * (`docs/ux/settings.md` section 5). `Save a recovery phrase` when none is
 * saved (`onSave`); once saved, `Show recovery phrase` behind the password
 * (or a plain confirmation for an account without one), the words in place,
 * Hide. Under the row, on a device that holds the phrase, the three-words
 * sign-in line. The words never outlive the screen they were shown on.
 */
export function PhraseRow(props: {
  /** The account's phrase is saved (the published protection). */
  readonly phraseProtected: () => boolean;
  readonly onSave: () => void;
}): JSX.Element {
  const auth = useAuth();
  // Whether this device holds the phrase. Only the fact is kept here; the
  // words are read again when the person asks to see them.
  const [held] = createResource(async () => (await auth.devicePhrase()) !== null);
  const saved = (): boolean => held() === true;
  // Paused after the saved phrase was refused at log in (three-words.ts).
  const wordsSuspended = (): boolean => {
    const st = auth.state();
    if (st.kind !== "session") return false;
    const storage = typeof localStorage === "undefined" ? undefined : localStorage;
    return isThreeWordsSuspended(storage, st.account.accountId);
  };
  // "pending": a recovery-credential replace is owed, so the words are
  // withheld (as on the automatic phrase screen) until "Try again" succeeds.
  type Step = "closed" | "pending" | "asking" | "shown";
  const [step, setStep] = createSignal<Step>("closed");
  const [password, setPassword] = createSignal("");
  const [busy, setBusy] = createSignal(false);
  const [error, setError] = createSignal<string | null>(null);
  const [words, setWords] = createSignal<string[]>([]);
  const wait = createRetryCountdown();

  // An account without a username has no password to ask for.
  const hasPassword = (): boolean => {
    const s = auth.state();
    return s.kind === "session" && s.account.username.trim().length > 0;
  };

  function hide(): void {
    setWords([]);
    setPassword("");
    setError(null);
    setStep("closed");
  }
  // The words never outlive the page they were shown on.
  onCleanup(() => setWords([]));

  /** "Show recovery phrase": the pending explanation while the publish of
   *  a reset is owed (UX 15.4), else the re-authentication step. */
  function open(): void {
    setError(null);
    setStep(
      phraseRevealStep({ phraseOnDevice: saved(), publishOwed: auth.publishOwed() }) ===
        "publish-pending"
        ? "pending"
        : "asking",
    );
  }

  async function onRetryCredential(): Promise<void> {
    setError(null);
    setBusy(true);
    try {
      await auth.retryOwedPublish();
      // Nothing is owed any more: on to the re-authentication step.
      setStep("asking");
    } catch (err) {
      // UX 15.4: the directory's cool-down is said by the waiting copy.
      if (directoryCooldownOf(err) !== null) return;
      const secs = attemptsRetryAfterSecs(err);
      if (secs !== null) wait.startFor(secs);
      else {
        setError(
          isOffline(err)
            ? t("recovery_phrase.fresh.publish_error")
            : (screenText(err) ?? authLimitMessage(err) ?? t("recovery_phrase.fresh.error.generic")),
        );
      }
    } finally {
      setBusy(false);
    }
  }

  // UX 15.4 "Waiting for the directory", while the pending explanation is
  // open: the minutes count down and the publish is retried by itself.
  const pendingWait = (): number | null => (step() === "pending" ? auth.owedPublishWaitUntilMs() : null);
  const clock = createPublishWaitClock({ waitUntilMs: pendingWait, busy, retry: onRetryCredential });
  const owedView = () =>
    publishOwedView({
      waitUntilMs: pendingWait(),
      nowMs: clock.nowMs(),
      retrying: busy(),
      wordsShown: true,
      signInNeeded: false,
    });

  async function reveal(): Promise<void> {
    const phrase = await auth.devicePhrase();
    // Decided again at the moment of showing: the debt may have appeared or
    // been settled since the row was opened.
    const decision = phraseRevealStep({
      phraseOnDevice: phrase !== null,
      publishOwed: auth.publishOwed(),
    });
    if (decision === "not-saved" || phrase === null) {
      setError(t("settings.recovery.phrase.not_saved_here"));
      return;
    }
    if (decision === "publish-pending") {
      setPassword("");
      setStep("pending");
      return;
    }
    setWords(phraseWords(phrase));
    setPassword("");
    setStep("shown");
  }

  async function onSubmit(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    setError(null);
    setBusy(true);
    try {
      if (hasPassword() && !(await auth.verifyPassword(password()))) {
        setError(t("settings.recovery.phrase.wrong_password"));
        return;
      }
      await reveal();
    } catch (err) {
      const secs = attemptsRetryAfterSecs(err);
      if (secs !== null) wait.startFor(secs);
      else {
        // eslint-disable-next-line no-console
        console.warn("[recovery] password check failed", err);
        setError(
          isOffline(err)
            ? t("common.error.offline")
            : (authLimitMessage(err) ?? t("settings.recovery.phrase.error.generic")),
        );
      }
    } finally {
      setBusy(false);
    }
  }

  return (
    <>
      <div class="lk-card-row">
        <span class="lk-card-row-icon">
          <Icon name="key" size={20} />
        </span>
        <div class="lk-card-row-body">
          <span class="lk-card-row-title">{t("recovery_phrase.label")}</span>
          <span class="lk-card-row-sub">{t("protect.phrase.body")}</span>
        </div>
        <Show
          when={showPhraseOffered(props.phraseProtected(), saved())}
          fallback={
            <Show when={!props.phraseProtected()}>
              <button type="button" class="lk-card-row-action" onClick={() => props.onSave()}>
                {t("protect.phrase.title")}
              </button>
            </Show>
          }
        >
          <Show when={step() === "closed"}>
            <button type="button" class="lk-card-row-action" onClick={open}>
              {t("settings.recovery.phrase.show")}
            </button>
          </Show>
        </Show>
      </div>
      {/* ADR-0075 section 11: three words exist only for a phrase-protected
          account; the line is drawn on a device that holds the phrase. */}
      <Show when={threeWordsShown(props.phraseProtected()) && saved()}>
        <p class="lk-card-row-sub lk-protect-words">{t(threeWordsLine(true, wordsSuspended()))}</p>
      </Show>
      <Show when={step() === "pending"}>
        <div class={owedView().waiting ? "lk-alert" : "lk-alert danger"} role="alert">
          {(() => {
            const view = owedView();
            return view.minutes === null ? t(view.textKey) : t(view.textKey, { minutes: view.minutes });
          })()}
        </div>
        <Show when={error() !== null}>
          <div class="form-error" role="alert">
            {error()}
          </div>
        </Show>
        <WaitNotice remainingMs={wait.remainingMs} />
        <div class="lk-actions">
          <Show when={owedView().tryAgain}>
            <button
              class="primary"
              type="button"
              disabled={busy() || wait.waiting()}
              onClick={() => void onRetryCredential()}
            >
              {busy() ? t("common.checking") : t("common.try_again")}
            </button>
          </Show>
          <button type="button" class="ghost" disabled={busy()} onClick={hide}>
            {t("common.cancel")}
          </button>
        </div>
      </Show>
      <Show when={step() === "asking"}>
        <form onSubmit={(e) => void onSubmit(e)}>
          <Show
            when={hasPassword()}
            fallback={<p class="lk-muted">{t("settings.recovery.phrase.confirm_show")}</p>}
          >
            <p class="lk-muted">{t("settings.recovery.phrase.password_prompt")}</p>
            <PasswordField
              label={t("auth.password.label")}
              autocomplete="current-password"
              value={password}
              setValue={setPassword}
              disabled={busy}
            />
          </Show>
          <Show when={error() !== null}>
            <div class="form-error" role="alert">
              {error()}
            </div>
          </Show>
          <WaitNotice remainingMs={wait.remainingMs} />
          <div class="lk-actions">
            <button class="primary" type="submit" disabled={busy() || wait.waiting()}>
              {busy() ? t("common.checking") : t("settings.recovery.phrase.show")}
            </button>
            <button type="button" class="ghost" disabled={busy()} onClick={hide}>
              {t("common.cancel")}
            </button>
          </div>
        </form>
      </Show>
      <Show when={step() === "shown"}>
        <PhraseGrid words={words} />
        <p class="form-info">{t("recovery_phrase.save.anyone_with_words")}</p>
        <div class="lk-actions">
          <button type="button" onClick={hide}>
            {t("settings.recovery.phrase.hide")}
          </button>
        </div>
      </Show>
    </>
  );
}
