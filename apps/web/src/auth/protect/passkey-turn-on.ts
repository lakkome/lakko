// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * Turning on one of the passkey rows of "Protect your account"
 * (docs/ux/identity-recovery.md 19.1a, "Tapping a row", 2026-11-30): the
 * browser's passkey sheet opens at once, with no screen of ours in between
 * and none that says "passkey". This is the ceremony itself (create the
 * passkey under a live fresh-auth grant, publish it in the account's
 * protection, store its keys when the browser gave a secret); the step
 * decides when a password is asked for first.
 *
 * Moved from `PasskeyOffer` (SignupPhrasePrompt.tsx), whose intermediate
 * "Add a passkey" card the 2026-11-30 review removed.
 */
import { useAuth } from "../AuthContext";
import { t } from "../../l10n";
import { addPasskey } from "../passkey-add";
import { storeKeysForPasskey, type StoreKeysOutcome } from "../passkey-keys-store";
import { addNoPrfPasskey } from "../passkey-no-prf";
import type { ProofGate } from "../proof-gate";
import { useWebauthnClient } from "../use-webauthn-client";
import { WebauthnCredentialExistsError, WebauthnUserCancelledError } from "../webauthn-client";
import { accountFactors, notePasskeyCount, refreshFactors } from "./factors";
import { notePasskeyAdded } from "./password-only-state";

/** How a turn-on ended. */
export type TurnOnResult =
  /** The passkey exists; the row becomes `Done`. `keysFailed`: storing
   *  the keys that bring back the chats failed (the line
   *  `protect.passkey.no_keys` under the row; Settings > Passkeys repairs). */
  | { readonly kind: "added"; readonly keysFailed: boolean }
  /** The system sheet was closed: nothing was added. */
  | { readonly kind: "cancelled" }
  /** The fresh-auth grant was refused or ran out: the password screen
   *  shows the gate's own line. */
  | { readonly kind: "proof" }
  /** Anything else: the catalog key of the line under the row. */
  | { readonly kind: "failed"; readonly key: string };

/** Whether the keys of a new passkey were NOT stored, so the chats cannot
 *  come back with it yet (the line `protect.passkey.no_keys`). Only
 *  `stored`, and `no-prf` (no secret to store them under, said nowhere),
 *  show no line; every other outcome does, the phrase-needed ones and a
 *  closed second sheet included (coordinator 2026-11-30, as on Android). */
export function storingKeysFailed(outcome: StoreKeysOutcome): boolean {
  return outcome !== "stored" && outcome !== "no-prf";
}

/** The ceremony, bound to this session. Call inside a component. */
export function usePasskeyTurnOn(): { run(gate: ProofGate, grant: string): Promise<TurnOnResult> } {
  const auth = useAuth();
  const { client, username } = useWebauthnClient();

  async function run(gate: ProofGate, grant: string): Promise<TurnOnResult> {
    const c = client();
    const name = username();
    const st = auth.state();
    const secrets = auth.identitySecrets();
    if (c === null || name === null || name.length === 0) {
      return { kind: "failed", key: "common.error.session_not_ready" };
    }
    try {
      const passkey = await addPasskey({
        client: c,
        username: name,
        freshGrant: grant,
        nickname: t("auth.signup.passkey.default_name"),
        account:
          st.kind === "session" && secrets !== null
            ? { accountIdBytes: secrets.accountId, accountIdB64: st.account.accountId }
            : null,
      });
      // ADR-0101 section 10 (UX 19.1d): the account's protection is published
      // with this passkey in it when it gave a secret for that.
      if (st.kind === "session") {
        const keepsChats = await auth.passkeySealAdded({
          credentialIdB64: passkey.credentialIdB64,
          sealPrfOutput: passkey.sealPrfOutput,
        });
        notePasskeyAdded(st.account.accountId, keepsChats);
        const current = accountFactors(st.account.accountId);
        notePasskeyCount(st.account.accountId, (current?.passkeys ?? 0) + 1);
        if (secrets !== null) void refreshFactors(st.account.accountId, secrets.sessionToken);
      }
      // Storing its keys: only a failure is said on the step (the line
      // `protect.passkey.no_keys`); Settings > Passkeys shows the rest per
      // passkey and offers the repair.
      let outcome: StoreKeysOutcome = "no-prf";
      if (passkey.outcome === "store-keys" && st.kind === "session" && secrets !== null) {
        outcome = await storeKeysForPasskey({
          client: c,
          accountIdB64: st.account.accountId,
          accountSeed: secrets.accountIdentitySeed,
          sessionToken: secrets.sessionToken,
          credentialIdB64: passkey.credentialIdB64,
          prfOutput: passkey.prfOutput,
        });
      }
      if (outcome === "no-prf" && st.kind === "session") {
        // Remembered on the device, so Settings does not offer the repair.
        try {
          addNoPrfPasskey(
            typeof localStorage === "undefined" ? undefined : localStorage,
            st.account.accountId,
            passkey.credentialIdB64,
          );
        } catch {
          // No storage here: Settings offers the repair, which answers the same.
        }
      }
      return { kind: "added", keysFailed: storingKeysFailed(outcome) };
    } catch (err) {
      if (err instanceof WebauthnUserCancelledError) return { kind: "cancelled" };
      if (err instanceof WebauthnCredentialExistsError) {
        // The provider already holds a passkey for this account (UX 10.2).
        return { kind: "failed", key: "protect.passkey.already" };
      }
      const failure = gate.failed(err, grant).kind;
      if (failure === "required" || failure === "rate-limited" || failure === "offline") {
        return { kind: "proof" };
      }
      // eslint-disable-next-line no-console
      console.warn("[protect] turning on a passkey row failed", err instanceof Error ? err.name : "unknown");
      return { kind: "failed", key: "protect.passkey.failed" };
    }
  }

  return { run };
}
