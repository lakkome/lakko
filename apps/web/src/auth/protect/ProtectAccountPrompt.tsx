// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * "Protect your account" (docs/ux/identity-recovery.md 19.1a and 19.1c;
 * ADR-0075 D9, amended 2026-11-26): the one step after sign-up, and the
 * step shown before the app at every session landing to an account with a
 * username and no second way in.
 *
 * A second way to confirm it is you is REQUIRED: a recovery email, an
 * authenticator app or a passkey. There is no `Not now`: `Continue` is the
 * only way off the step, and it is disabled until one of the three is done.
 *
 * The recovery phrase is not on this step (maintainer, 2026-11-29): the step
 * is about the second way in only. "Your chats depend on your password"
 * (19.1d) is the dialog `AccountNotices` opens once after the step, where the
 * phrase is offered, and Settings carries it for as long as it applies.
 *
 * Rendered by the route GUARDS for as long as `auth.protectStepOwed()`,
 * whichever route the person is on and again after a reload
 * (`phrase-gate.ts`). The sign-up's fresh-auth proof covers the three
 * flows, so nothing more is asked unless more than ten minutes passed.
 *
 * Every decision is `protect-step.ts` and `factors.ts`.
 */
import { createResource, createSignal, createUniqueId, For, Match, onMount, Show, Switch, type JSX } from "solid-js";

import { useAuth } from "../AuthContext";
import { TotpSetup } from "../RecoveryFactors";
import { ownSealFacts } from "../seal/own-seals";
import { PasskeyOffer } from "../SignupPhrasePrompt";
import { WebauthnClient } from "../webauthn-client";
import { t } from "../../l10n";
import { isDesktop } from "../../platform";
import { AuthLayout } from "../../ui/AuthLayout";
import { Icon, type IconName } from "../../ui/icons";
import { isProtectStepOwed } from "./account-protection";
import { accountFactors, refreshFactors } from "./factors";
import { plainStore } from "./local";
import { WarningNote } from "./PasswordOnlyNotice";
import { browserPasskeyRows, PASSKEY_ROW, readPasskeyDeviceFacts, type PasskeyRowKind } from "./passkey-rows";
import { phraseProtectedHere, protectionStatus } from "./protection-state";
import {
  protectStepCanContinue,
  protectStepDone,
  protectStepRows,
  protectStepTitleKey,
  protectStepTotpWarning,
  type ProtectFactorRow,
} from "./protect-step";
import { RecoveryEmailForm } from "./RecoveryEmailForm";

const ROW: Record<Exclude<ProtectFactorRow, "passkey">, { icon: IconName; titleKey: string; bodyKey: string }> = {
  email: { icon: "envelope", titleKey: "protect.email.title", bodyKey: "protect.email.body" },
  totp: { icon: "smartphone", titleKey: "protect.totp.title", bodyKey: "protect.totp.body" },
};

/** The look of one row: a factor row, or one of the passkey rows. */
function rowView(choice: ProtectFactorRow, kind: PasskeyRowKind | null): { icon: IconName; titleKey: string; bodyKey: string } {
  return choice === "passkey" && kind !== null ? PASSKEY_ROW[kind] : ROW[choice as Exclude<ProtectFactorRow, "passkey">];
}

export default function ProtectAccountPrompt(): JSX.Element {
  const auth = useAuth();
  const [picked, setPicked] = createSignal<ProtectFactorRow | null>(null);
  // The system passkey sheet was closed: one plain line under the row.
  const [passkeyCancelled, setPasskeyCancelled] = createSignal(false);
  const continueHelpId = createUniqueId();
  // The passkey rows are named by what unlocks this device (UX 19.1a,
  // 2026-11-30); none while the browser has not answered yet.
  const [passkeyFacts] = createResource(() =>
    readPasskeyDeviceFacts(isDesktop(), WebauthnClient.isWebauthnAvailable()),
  );
  const passkeyRows = (): PasskeyRowKind[] => {
    const f = passkeyFacts();
    return f === undefined ? [] : browserPasskeyRows(f);
  };

  const account = (): { accountIdB64: string; username: string } | null => {
    const s = auth.state();
    return s.kind === "session"
      ? { accountIdB64: s.account.accountId, username: s.account.username.trim() }
      : null;
  };
  const accountId = (): string | null => account()?.accountIdB64 ?? null;
  const hasUsername = (): boolean => (account()?.username.length ?? 0) > 0;
  const factors = () => accountFactors(accountId());
  const seals = () => ownSealFacts(accountId());
  const phraseSaved = (): boolean => seals()?.phrase === true || phraseProtectedHere(accountId());
  const rows = () =>
    protectStepRows(protectionStatus(accountId())?.available ?? null, hasUsername(), passkeyRows().length > 0);
  const done = (): ProtectFactorRow[] => protectStepDone(factors());
  const canContinue = (): boolean => protectStepCanContinue(factors());
  const totpWarning = (): string | null => protectStepTotpWarning(factors(), phraseSaved());
  // Read once: the heading does not change while the step is up.
  const titleKey = protectStepTitleKey(
    (() => {
      const id = accountId();
      return id !== null && isProtectStepOwed(plainStore(), id);
    })(),
  );

  function refresh(): void {
    const acct = account();
    const token = auth.identitySecrets()?.sessionToken ?? null;
    if (acct !== null && token !== null) void refreshFactors(acct.accountIdB64, token);
  }
  onMount(refresh);

  /** Back on the step from one of the flows. */
  function back(): void {
    setPicked(null);
    refresh();
  }
  function open(row: ProtectFactorRow): void {
    setPasskeyCancelled(false);
    setPicked(row);
  }
  function onContinue(): void {
    if (!canContinue()) return;
    // The step says nothing about the phrase: the once-per-device dialog of
    // 19.1d opens after it when the chats hang on the password alone.
    auth.finishProtectStep();
  }

  const row = (choice: ProtectFactorRow, kind: PasskeyRowKind | null = null, last = true): JSX.Element => {
    // Every passkey row is Done once the account has a passkey: any of them
    // signs in with it.
    const isDone = (): boolean => done().includes(choice);
    const view = rowView(choice, kind);
    const body = (): JSX.Element => (
      <>
        <span class="lk-card-row-icon">
          <Icon name={view.icon} size={20} />
        </span>
        <span class="lk-method-row-body">
          <span class="lk-method-row-title">
            {t(view.titleKey)}
            <Show when={isDone()}>
              {" "}
              <span class="lk-badge muted">{t("protect.done")}</span>
            </Show>
          </span>
          <span class="lk-method-row-sub">{t(view.bodyKey)}</span>
        </span>
      </>
    );
    return (
      <li>
        {/* A row marked Done can be opened again only from Settings. */}
        <Show
          when={!isDone()}
          fallback={<div class="lk-method-row">{body()}</div>}
        >
          <button type="button" class="lk-method-row" onClick={() => open(choice)}>
            {body()}
            <Icon name="chevron-forward" size={14} />
          </button>
        </Show>
        <Show when={choice === "passkey" && last && passkeyCancelled() && !isDone()}>
          <p class="lk-muted" role="status">
            {t("protect.passkey.cancelled")}
          </p>
        </Show>
      </li>
    );
  };

  return (
    <AuthLayout>
      <Switch>
        <Match when={picked() === "email"}>
          <h1>{t("recovery_email.title")}</h1>
          <RecoveryEmailForm onDone={back} onCancel={back} cancelLabel={t("common.back")} />
        </Match>
        <Match when={picked() === "totp"}>
          <h1>{t("protect.totp.title")}</h1>
          <TotpSetup onDone={back} onBack={back} />
        </Match>
        <Match when={picked() === "passkey"}>
          {/* The existing passkey creation, which stores the keys for it, under
              the sign-up's proof; then back to the step. */}
          <PasskeyOffer
            onAdded={refresh}
            onDone={back}
            onCancelled={() => {
              setPasskeyCancelled(true);
              back();
            }}
          />
        </Match>
        <Match when={true}>
          <h1>{t(titleKey)}</h1>
          <p class="lk-auth-lede">{t("protect.body")}</p>
          <ul class="lk-method-list">
            <For each={rows()}>
              {(choice) =>
                choice === "passkey" ? (
                  <For each={passkeyRows()}>
                    {(kind, i) => row(choice, kind, i() === passkeyRows().length - 1)}
                  </For>
                ) : (
                  row(choice)
                )
              }
            </For>
          </ul>
          <Show when={totpWarning()}>{(key) => <WarningNote text={t(key())} />}</Show>
          <button
            type="button"
            class="primary"
            disabled={!canContinue()}
            aria-describedby={canContinue() ? undefined : continueHelpId}
            onClick={onContinue}
          >
            {t("protect.continue")}
          </button>
          <Show when={!canContinue()}>
            <p class="lk-muted" id={continueHelpId}>
              {t("protect.continue_needs")}
            </p>
          </Show>
        </Match>
      </Switch>
    </AuthLayout>
  );
}
