// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * "Save your recovery phrase": new recovery words, as a guided flow
 * (docs/ux/client-redesign.md section 5.6). Shown after the account keys
 * were changed on this device (a key reset, taking the account back, a key
 * rotation, "Save a recovery phrase" of ADR-0075), never by a sign-up: the
 * phrase is not shown at sign-up any more (ADR-0075 D2), and the file keeps
 * its name from before that decision.
 *
 *
 *   1. the 12 numbered words, reading across the rows (3 x 4 at phone
 *      width, 4 x 3 on a wide screen), Copy and a short explanation;
 *   2. a check: three words at random positions, typed back from the notes,
 *      plus the acknowledgement, before Done.
 *
 * No passkey offer follows: section 9's step 3 belonged to the phrase at
 * sign-up, which section 19 (ADR-0075) retired; a passkey is one of the
 * choices of "Protect your account" (19.1a, `protect/passkey-turn-on.ts`).
 *
 * The phrase is acknowledged when the check ends, so a reload in the middle
 * shows the phrase again from step 1.
 *
 * It is rendered by the route GUARDS, from `auth.signupPhrase()`, for as long
 * as that phrase is unacknowledged, whichever route the user is on and again
 * after a reload; the decision lives in `auth/phrase-gate.ts`. The picker and
 * the checker live in `phrase-confirm.ts`.
 */
import { createSignal, Show, type JSX } from "solid-js";
import { useAuth } from "./AuthContext";
import { AuthLayout } from "../ui/AuthLayout";
import { PhraseGrid } from "../ui/PhraseGrid";
import { phraseWords } from "./phrase-confirm";
import { PhraseCheckForm } from "./PhraseCheckForm";
import { t } from "../l10n";

type Step = "show" | "confirm";

const TOTAL_STEPS = 2;

/**
 * Render the pending new words. Acknowledging them clears the phrase; the
 * guard that rendered this then re-decides what to show (the route it wraps,
 * or the `?return=` target on a public auth page).
 */
export default function SignupPhrasePrompt(): JSX.Element {
  const auth = useAuth();
  const words = (): string[] => phraseWords(auth.signupPhrase() ?? "");
  const [step, setStep] = createSignal<Step>("show");

  return (
    <AuthLayout>
      <Show
        when={step() === "confirm"}
        fallback={
          <>
            <h1>{t("recovery_phrase.save.title")}</h1>
            <p class="lk-auth-step">{t("recovery_phrase.step", { current: 1, total: TOTAL_STEPS })}</p>
            <p class="lk-auth-lede">{t("recovery_phrase.save.lede")}</p>
            <PhraseGrid words={words} />
            <p class="form-info">{t("recovery_phrase.save.no_screenshot")}</p>
            <button class="primary" type="button" onClick={() => setStep("confirm")}>
              {t("recovery_phrase.save.written")}
            </button>
          </>
        }
      >
        <h1>{t("recovery_phrase.check.title")}</h1>
        <PhraseCheckForm
          words={words()}
          stepLabel={t("recovery_phrase.step", { current: 2, total: TOTAL_STEPS })}
          submitLabel={t("common.done")}
          onConfirmed={() => auth.acknowledgeSignupPhrase()}
          onBack={() => setStep("show")}
        />
      </Show>
    </AuthLayout>
  );
}
