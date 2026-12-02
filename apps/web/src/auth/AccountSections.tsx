// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * The session / device / account controls of Settings
 * (`docs/ux/settings.md`): Log out and Delete account under Profile, Forget
 * this device under Devices. The destructive ones sit behind the app's own
 * confirmation (ADR-0045 UX section 14). The data export is
 * `settings/export/ExportPage.tsx`.
 */
import { revokeAllMintedLinks } from "../contacts/own-links";
import { deleteOwnedChannelVaults } from "../channels/channel-vault-head";
import { deleteOwnedChannelsVaults } from "../channels/owned";
import { base64Encode } from "./account-id";
import { createSignal, Show, type JSX } from "solid-js";
import { useNavigate } from "@solidjs/router";

import { useAuth } from "./AuthContext";
import {
  DELETE_ACCOUNT_BODY_KEY,
  DELETE_ACCOUNT_CONFIRM_KEY,
  DELETE_ACCOUNT_TITLE_KEY,
  forgetDeviceConfirmation,
} from "./destructive-confirm";
import { deleteAccountSteps, deleteSurfaceView, PROOF_COPY } from "./fresh-auth";
import { createProofGate, proofFailureFromError } from "./proof-gate";
import { ProofBlock } from "./ProofBlock";
import { ModalLayer } from "../ui/ModalLayer";
import { requestConfirm } from "../ui/confirm-dialog";
import {
  WebauthnClient,
  WebauthnHttpError,
  WebauthnUserCancelledError,
  actionHashForDeleteAccount,
} from "./webauthn-client";
import { DiscoveryClient } from "../discovery/client";
import { runAccountDeletion } from "./account-deletion";
import { sessionTokens } from "./session-token-provider";
import { buildDeletionCleanups, prepareDeletionTokens } from "./account-deletion-cleanups";
import {
  bindingSigner,
  buildStatementCleanups,
  isStatementConversation,
  type StatementTarget,
} from "./account-deleted-statement";
import { useChats } from "../chat/ChatContext";
import { ChatClient } from "../chat/client";
import { durableSnapshotHook } from "../chat/persist-hooks";
import { loadWasm } from "../wasm";
import { paths } from "../routes/paths";
import { Icon } from "../ui/icons";
import { t } from "../l10n";
import { isDesktop } from "../platform";
import { deleteBlockedUntilMs } from "./recall";
import { displayLocale } from "../l10n/display-locale";

/** Settings > Profile: Log out (`docs/ux/settings.md` section 3). Keeps
 *  local stores intact, so logging in again on this device stays cheap.
 *  `guard` runs the action once unsaved profile changes are answered. */
export function LogOutCard(props: { readonly guard: (action: () => void) => void }): JSX.Element {
  const auth = useAuth();
  const navigate = useNavigate();
  function onLogout(): void {
    auth.logout();
    navigate(paths.login, { replace: true });
  }
  return (
    <section class="lk-card">
      <div class="lk-card-row">
        <span class="lk-card-row-icon">
          <Icon name="logout" size={20} />
        </span>
        <div class="lk-card-row-body">
          <span class="lk-card-row-title">{t("settings.account.log_out")}</span>
          <span class="lk-card-row-sub">{t("settings.account.log_out.sub")}</span>
        </div>
        <button type="button" class="lk-card-row-action" onClick={() => props.guard(onLogout)}>
          {t("settings.account.log_out")}
        </button>
      </div>
    </section>
  );
}

/** Settings > Profile, last: Delete account, the flow of section 17.3. */
export function DeleteAccountCard(props: { readonly guard: (action: () => void) => void }): JSX.Element {
  const [deleting, setDeleting] = createSignal(false);
  return (
    <section class="lk-card danger">
      <h2>{t("settings.account.delete.confirm")}</h2>
      <div class="lk-card-row">
        <span class="lk-card-row-icon">
          <Icon name="person-circle-xmark" size={20} />
        </span>
        <div class="lk-card-row-body">
          <span class="lk-card-row-sub">{t("settings.account.delete.sub")}</span>
        </div>
        <button
          type="button"
          class="danger lk-card-row-action"
          onClick={() => props.guard(() => setDeleting(true))}
        >
          {t("settings.account.delete.confirm")}
        </button>
      </div>
      <Show when={deleting()}>
        <DeleteAccountDialog onClose={() => setDeleting(false)} />
      </Show>
    </section>
  );
}

/** Settings > Devices, last: Forget this device (`docs/ux/settings.md`
 *  section 6); the confirmation is unchanged. */
export function ForgetDeviceCard(): JSX.Element {
  const auth = useAuth();
  const navigate = useNavigate();
  async function onForgetDevice(): Promise<void> {
    if (!(await requestConfirm(forgetDeviceConfirmation()))) return;
    await auth.forgetDevice();
    navigate(paths.login, { replace: true });
  }
  return (
    <section class="lk-card danger">
      <h2>{t("settings.account.forget_device.label")}</h2>
      <div class="lk-card-row">
        <span class="lk-card-row-icon">
          <Icon name="devices" size={20} />
        </span>
        <div class="lk-card-row-body">
          <span class="lk-card-row-sub">
            {isDesktop() ? t("settings.account.forget_device.sub_desktop") : t("settings.account.forget_device.sub")}
          </span>
        </div>
        <button type="button" class="danger lk-card-row-action" onClick={() => void onForgetDevice()}>
          {t("settings.account.forget_device.confirm")}
        </button>
      </div>
    </section>
  );
}

/**
 * `Delete your account?` (docs/ux/identity-recovery.md section 17.3): the
 * app's own dialog, with the shared proof block between the body and the
 * actions. An account with a passkey is asked for the passkey gesture for
 * this deletion (ADR-0014), whatever was proven before: that one gesture
 * is the proof, and no passkey sign-in precedes it. An account without one
 * proves the password unless a proof is live.
 */
/** Whose account the dialog deletes, and with what. */
export interface DeleteAccountTarget {
  readonly accountId: Uint8Array;
  /** The bearer of every deletion request: the access token, or a suspended
   *  account's restricted session (ADR-0099), which opens auth's
   *  `DELETE /account`, discovery's `DELETE /discovery/account` and
   *  storage's `DELETE /backup` and nothing else. */
  readonly bearer: string;
  readonly usernameKnown: boolean;
  /** The local cleanup once the servers deleted the account. */
  readonly finish: () => Promise<void>;
}

export function DeleteAccountDialog(props: {
  readonly onClose: () => void;
  /** ADR-0099: a suspended account on a device that holds none of its keys
   *  passes its own target; otherwise the signed-in session is the target. */
  readonly target?: DeleteAccountTarget;
}): JSX.Element {
  const auth = useAuth();
  const target = (): DeleteAccountTarget | null => {
    if (props.target !== undefined) return props.target;
    const secrets = auth.identitySecrets();
    if (secrets === null) return null;
    const s = auth.state();
    return {
      accountId: secrets.accountId,
      bearer: secrets.sessionToken,
      usernameKnown: s.kind === "session" && s.account.username.trim().length > 0,
      finish: () => auth.forgetDevice(),
    };
  };
  const client = (): WebauthnClient | null => {
    const tg = target();
    if (tg === null) return null;
    const c = new WebauthnClient();
    c.setSessionToken(tg.bearer);
    return c;
  };
  const chats = useChats();
  const [busy, setBusy] = createSignal(false);
  const [noPassword, setNoPassword] = createSignal(false);
  const [error, setError] = createSignal<string | null>(null);
  const gate = createProofGate({
    auth,
    copy: PROOF_COPY.deleteAccount,
    // The passkey case is the dialog's own (the gesture for this deletion).
    offerPasskey: false,
    busy,
    sessionToken: () => target()?.bearer ?? null,
    usernameKnown: () => target()?.usernameKnown === true,
  });
  const surface = () =>
    deleteSurfaceView({
      // Unknown (the list could not be read) is drawn as "no passkey"; the
      // server still asks for the gesture when the account has one.
      hasPasskey: gate.hasPasskey() === true,
      proofLive: gate.proofLive(),
      revealed: gate.view().visible,
      noPassword: noPassword(),
    });
  const canDelete = (): boolean => {
    if (busy()) return false;
    const kind = surface().kind;
    if (kind === "cannot") return false;
    return kind === "passkey" ? true : gate.view().ready;
  };

  function close(): void {
    if (busy()) return;
    gate.clear();
    props.onClose();
  }

  /** The passkey gesture bound to this deletion (ADR-0014). */
  async function assertDeletion(accountId: Uint8Array): Promise<void> {
    const c = client();
    if (c === null) throw new Error("signed out");
    await c.assertAction(await actionHashForDeleteAccount(accountId));
  }

  /**
   * ADR-0098 section 1: one account-deleted statement per conversation this
   * device holds, posted after the auth deletion and before the wipe. Built
   * here because the conversations and the signing identity live in the chat
   * context; no session is needed (the DS publish is proved by the epoch key).
   */
  async function statementCleanups(accountIdB64: string) {
    const device = chats.identity();
    if (device === null) return [];
    let boundKey: Uint8Array | undefined;
    try {
      boundKey = device.accountPublicKey ?? undefined;
    } catch {
      boundKey = undefined;
    }
    const signer = bindingSigner(boundKey, [
      chats.conversationAccountIdentity(),
      chats.accountIdentity(),
      ...chats.ownPredecessorIdentities(),
    ]);
    if (signer === null) return [];
    const publisher = new ChatClient(undefined, {
      identityProvider: () => chats.identity(),
      onPersist: durableSnapshotHook(chats, () => accountIdB64),
    });
    const targets: StatementTarget[] = [];
    for (const entry of chats.groups()) {
      if (!isStatementConversation(entry.group)) continue;
      let groupId: Uint8Array;
      try {
        groupId = entry.group.groupId;
      } catch {
        continue;
      }
      targets.push({
        groupId,
        publish: async (plaintext) => {
          // The person's own action: held only while this device is behind.
          await publisher.broadcastControl(null, entry.group, plaintext, { personAction: true });
        },
      });
    }
    const wasm = await loadWasm();
    return buildStatementCleanups(targets, signer.ed25519Seed, (seed, groupId) =>
      wasm.composeAccountDeletedEnvelope(seed, groupId),
    );
  }

  async function onDelete(): Promise<void> {
    if (!canDelete()) return;
    const c = client();
    const secrets = target();
    if (c === null || secrets === null) {
      setError(t("common.error.session_not_ready"));
      return;
    }
    const kind = surface().kind;
    const steps = deleteAccountSteps(kind);
    if (steps === null) return;
    setError(null);
    setBusy(true);
    let grant: string | null = null;
    try {
      if (steps.ensureProof) {
        grant = await gate.ensure();
        if (grant === null) return;
      } else {
        // The gesture for this deletion is the proof at the server. The
        // grant header rides along only when a proof happens to be live.
        grant = auth.freshProof();
      }
      if (steps.actionGesture) await assertDeletion(secrets.accountId);
      // ADR-0078 section 10: the invite ledgers name no owner, so the
      // directory cannot delete this account's links. Revoke every live link
      // this device keeps a record of first, while the session still works;
      // one it has no record of lives until it expires or is used up.
      try {
        const links = new DiscoveryClient();
        links.setSessionToken(secrets.bearer);
        await revokeAllMintedLinks(links, base64Encode(secrets.accountId));
      } catch {
        /* best-effort: the deletion does not wait on a link */
      }
      // ADR-0064 section 1: the saved copies of the channels this account
      // owns, while the account still exists. Bounded; never throws.
      await deleteOwnedChannelVaults();
      // ADR-0101 section 7 item 9: the list of the channels the account owns
      // and every lock of it, signed, before the account goes. Bounded;
      // never throws. A device that holds no keys has nothing to sign with:
      // the vaults then stay on the storage service, unnamed and unopenable.
      const lineage = chats.conversationAccountIdentity();
      if (lineage !== null) await deleteOwnedChannelsVaults({ lineageIdentity: lineage });
      // The push tokens the cleanups will spend are bought first (auth issues
      // none once the account is gone). Then auth: it can refuse (the recall window), and then nothing else
      // is removed. After it, what only this device can remove from the
      // servers goes (its push subscriptions), then the backup blob and the
      // directory entry, each with a short bounded retry, then the wipe.
      await runAccountDeletion({
        beforeAuth: () => prepareDeletionTokens(base64Encode(secrets.accountId)),
        deleteAtAuth: async () => {
          try {
            await c.deleteAccount(grant);
          } catch (err) {
            // An account whose passkey list could not be read: the server
            // names the missing gesture with a `403` that is not the proof's.
            if (
              err instanceof WebauthnHttpError &&
              err.status === 403 &&
              proofFailureFromError(err).kind !== "required" &&
              !steps.actionGesture
            ) {
              await assertDeletion(secrets.accountId);
              await c.deleteAccount(grant);
            } else {
              throw err;
            }
          }
        },
        afterAuth: () => sessionTokens.markAccountDeleted(),
        // ADR-0098: the statements run to the end before any other cleanup
        // starts (walk 10: removing the directory entry at the same time
        // stopped them).
        firstCleanups: async () => {
          try {
            return await statementCleanups(base64Encode(secrets.accountId));
          } catch {
            // eslint-disable-next-line no-console
            console.warn("[account] delete: statements not built");
            return [];
          }
        },
        cleanups: async () => buildDeletionCleanups(base64Encode(secrets.accountId), secrets.bearer),
        wipe: async () => {
          gate.clear();
          // Wipes this device and lands on the sign-in screen (ADR-0099: a
          // suspended account's own target supplies its local cleanup).
          await secrets.finish();
        },
      });
    } catch (err) {
      // ADR-0074 section 1.3: while the account can still be taken back
      // after a key reset, the server refuses the deletion and names the
      // date. Nothing was deleted and the proof is not at fault.
      const blockedUntilMs =
        err instanceof WebauthnHttpError ? deleteBlockedUntilMs(err.status, err.body) : null;
      if (blockedUntilMs !== null) {
        setError(
          t("settings.account.delete.blocked", {
            date: new Date(blockedUntilMs).toLocaleDateString(displayLocale(), {
              dateStyle: "medium",
            }),
          }),
        );
        return;
      }
      const failure = gate.failed(err, grant);
      if (err instanceof WebauthnUserCancelledError || failure.kind === "cancelled") {
        setError(t("settings.account.delete.error.cancelled"));
      } else if (failure.kind === "other-account") {
        setError(t("proof.passkey.other_account"));
      } else if (failure.kind === "passkey-failed") {
        setError(t("proof.passkey.failed"));
      } else if (
        // On the passkey surface no block is drawn, so a refused proof
        // (not expected: the gesture is the proof) is worded here.
        (failure.kind !== "required" || kind === "passkey") &&
        failure.kind !== "rate-limited" &&
        failure.kind !== "offline"
      ) {
        console.warn("[account] delete failed", err instanceof Error ? err.name : "unknown");
        setError(t("settings.account.delete.error.generic"));
      }
    } finally {
      setBusy(false);
    }
  }

  return (
    <ModalLayer open title={t(DELETE_ACCOUNT_TITLE_KEY)} onClose={close}>
      {/* The body precedes the actions in DOM order, which is focus order. */}
      <p>{t(DELETE_ACCOUNT_BODY_KEY)}</p>
      <Show when={surface().kind === "passkey"}>
        <p class="lk-muted">{t("proof.passkey.notice")}</p>
      </Show>
      <Show when={surface().kind === "block"}>
        <ProofBlock gate={gate}>
          <div>
            <button
              type="button"
              class="ghost"
              disabled={busy()}
              onClick={() => {
                gate.clear();
                setNoPassword(true);
              }}
            >
              {t("proof.no_password_link")}
            </button>
          </div>
        </ProofBlock>
      </Show>
      <Show when={surface().kind === "cannot"}>
        <p>{t("proof.delete.cannot")}</p>
        <div>
          <button type="button" class="ghost" onClick={() => setNoPassword(false)}>
            {t("proof.know_password_link")}
          </button>
        </div>
      </Show>
      <Show when={error() !== null}>
        <div class="form-error" role="alert">{error()}</div>
      </Show>
      <div class="lk-actions">
        <button type="button" disabled={busy()} onClick={close}>
          {t("common.cancel")}
        </button>
        <Show when={surface().kind !== "cannot"}>
          <button
            type="button"
            class="danger"
            disabled={!canDelete()}
            onClick={() => void onDelete()}
          >
            {busy() ? t("settings.account.delete.working") : t(DELETE_ACCOUNT_CONFIRM_KEY)}
          </button>
        </Show>
      </div>
    </ModalLayer>
  );
}
