// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * Settings > Devices (docs/ux/settings.md section 6, docs/ux/second-device.md
 * section 3): the list of this account's devices with "This device" and
 * Remove, and one "Add a device" button that reveals the pairing flow as a
 * secondary panel — show a code for this device, or scan the code another
 * device shows. A device without a camera asks through the "Is this you?"
 * prompt (ADR-0049), which the app shell shows on every screen.
 *
 * The authenticator recovery factor that used to share this page lives
 * under Settings > Security > Recovery
 * (`auth/RecoveryFactors.tsx`).
 *
 * The device-group plumbing lives in `devices/orchestrator.ts` and
 * `devices/remove.ts`; this file is the Solid view + the QR-render / camera
 * bits.
 */
import {
  createSignal,
  createEffect,
  on,
  onCleanup,
  Show,
  Switch,
  Match,
  For,
  type JSX,
} from "solid-js";
import { A } from "@solidjs/router";
import { Icon } from "../ui/icons";
import { useAuth } from "../auth/AuthContext";
import { useForgetThisDevice } from "../auth/AccountSections";
import { newWordsShown } from "../auth/protect/account-protection";
import { phraseProtectedHere } from "../auth/protect/protection-state";
import { AuthClient } from "../auth/client";
import { useBackgroundReceive } from "../chat/BackgroundReceiveContext";
import { useChats } from "../chat/ChatContext";
import { ownKeysB64Of } from "../profile/own-key";
import { deviceIdB64Url } from "../auth/session-device";
import { useDeviceRemoval } from "../devices/removal-runtime";
import { reloadWhenRosterChanges } from "../devices/roster-reload";
import { useDeviceGroupSync } from "../devices/sync/DeviceGroupSyncContext";
import { removalRowState } from "../devices/removal";
import { REMOVE_DEVICE_COPY, ROTATE_COPY, revokeFailureLine } from "../devices/removal-copy";
import { BrandedQr } from "../ui/BrandedQr";
import { ModalLayer } from "../ui/ModalLayer";
import { getDeviceKey } from "../auth/key-store";
import {
  WebauthnClient,
  WebauthnHttpError,
  actionHashForRemoveDevice,
} from "../auth/webauthn-client";
import {
  prepareJoinFlow,
  runScanFlow,
  type JoinSession,
} from "../devices/orchestrator";
import { listDevices, type DeviceListItem } from "../devices/remove";
import { useKeyRotation, type RotateResult } from "../devices/key-rotation-runtime";
import { rotationCommitted, rotationStepLine, type RotationStepLine,
} from "../devices/key-rotation";
import { ownPairingHandle, parsePairingQrPayload } from "../devices/pairing";
import { pairingConfirmTitle } from "../devices/pairing-copy";
import { afterScanLinked } from "../devices/scan-linked";
import { recoveryHalfFor } from "../devices/recovery-sender";
import jsQR from "jsqr";
import { paths } from "./paths";
import { currentLanguage, t } from "../l10n";
import { screenText } from "../auth/auth-error-copy";
import { FreshAuthRequiredError, PROOF_COPY } from "../auth/fresh-auth";
import { createProofGate } from "../auth/proof-gate";
import { ProofBlock } from "../auth/ProofBlock";
import {
  addedNotice,
  devicesVisit,
  enterDevicesVisit,
  highlightedDeviceKeys,
  leaveDevicesVisit,
  noteDeviceLetIn,
} from "../devices/added-notice";
import { DeviceAddedExplanation } from "../devices/DeviceAddedNotice";
import { bytesToHex } from "../chat/folders/folder-model";
import {
  currentOwnFields,
  deviceCards,
  ownDeviceCard,
  startPairingLocate,
  type PairingPlace,
} from "../devices/device-card-runtime";
import {
  countryNameOf,
  deviceRowView,
  orderDeviceRows,
  pairingCardView,
  selfRowCard,
  type StoredDeviceCard,
  type DeviceIconKind,
  type DeviceRowInput,
  type DeviceRowView,
  type RowWords,
} from "../devices/device-cards";
import type { IconName } from "../ui/icons";
import { displayLocale } from "../l10n/display-locale";
import { paintVideoBehind } from "../media/video-overlay";

/**
 * The text a failure shows (ADR-0061 section 6): a sentence written for a
 * screen (a keyed error, a pairing sentence) in the current language,
 * otherwise the flow's generic key. The diagnostic goes to the log. Returned
 * as a function so it renders in the language current when it is shown.
 */
function failureText(err: unknown, genericKey: string): () => string {
  console.warn("[devices] failed", err);
  return () => screenText(err) ?? t(genericKey);
}

const noDeviceKey = (): string => t("settings.devices.error.no_device_key");

/** The camera error, by the `getUserMedia` failure name. */
function cameraFailure(err: unknown): () => string {
  console.warn("[devices] camera failed", err);
  const name = err instanceof DOMException ? err.name : "";
  if (name === "NotAllowedError" || name === "SecurityError") {
    return () => t("devices.scan.error.camera_denied_browser");
  }
  if (name === "NotFoundError" || name === "OverconstrainedError") {
    return () => t("devices.scan.error.no_camera");
  }
  return () => t("devices.scan.error.camera_failed");
}

type AddMode = "closed" | "pick" | "show" | "scan";

export default function DevicesSection(): JSX.Element {
  const auth = useAuth();
  const deviceSync = useDeviceGroupSync();
  // UX 17.5 "What counts as seen": opening this screen while a device is
  // pending acknowledges every pending device for the account; a device
  // that becomes pending while the screen is open and in front is seen too.
  // The highlight and the explanation stay for this visit (`devicesVisit`)
  // and go when the screen is left.
  const [pageVisible, setPageVisible] = createSignal(
    typeof document === "undefined" || document.visibilityState !== "hidden",
  );
  if (typeof document !== "undefined") {
    const onVisibility = (): void => {
      setPageVisible(document.visibilityState !== "hidden");
    };
    document.addEventListener("visibilitychange", onVisibility);
    onCleanup(() => document.removeEventListener("visibilitychange", onVisibility));
  }
  createEffect(() => {
    // `ready`: an acknowledgement is written into the synced state, so a
    // visit opened before it loaded acknowledges once it has.
    if (!deviceSync.ready() || !pageVisible() || !addedNotice().visible) return;
    const keys = enterDevicesVisit();
    if (keys.length > 0) void deviceSync.acknowledgeDevices(keys);
  });
  onCleanup(leaveDevicesVisit);
  const [add, setAdd] = createSignal<AddMode>("closed");
  // UX 17.5: a device carrying the `New` label was just removed here.
  const [removedNew, setRemovedNew] = createSignal(false);
  // UX second-device 2.1: a scanned device was linked; the list is read
  // again (bumped) and, when the new device got no keys, the existing
  // keys-not-sent line shows under it. No "added" line.
  const [listVersion, setListVersion] = createSignal(0);
  const [keysNotSent, setKeysNotSent] = createSignal(false);
  function onScanLinked(recoveryPublished: boolean): void {
    const next = afterScanLinked({ recoveryPublished });
    setKeysNotSent(next.keysNotSent);
    if (next.reloadList) setListVersion((v) => v + 1);
    setAdd(next.add);
  }

  const session = (): {
    accountIdB64: string;
    accountIdBytes: Uint8Array;
    username: string;
  } | null => {
    const s = auth.state();
    const secrets = auth.identitySecrets();
    if (s.kind !== "session" || secrets === null) return null;
    return {
      accountIdB64: s.account.accountId,
      accountIdBytes: secrets.accountId,
      username: s.account.username,
    };
  };
  // ADR-0056: both halves of adding a device address the account by the
  // login handle of its username, so an account with no username (a guest)
  // cannot add one.
  const hasUsername = (): boolean => (session()?.username.trim().length ?? 0) > 0;

  return (
    <>
        <div class="lk-page-head">
          <h1>{t("settings.section.devices")}</h1>
          <p>{t("settings.devices.section_lede")}</p>
        </div>
        {/* UX 17.5: a device joined the account. The explanation stays for
            this visit; after a `New` device is removed, the line below it
            takes its place. */}
        <DeviceAddedExplanation view={devicesVisit()} />
        <Show when={removedNew()}>
          <div class="lk-alert accent lk-device-added" role="status">
            <div class="lk-fill">{t("settings.devices.removed_change_password")}</div>
            <A href={paths.settingsSection("security")} class="lk-button-link">
              {t("settings.password.change")}
            </A>
            <button type="button" class="small ghost" onClick={() => setRemovedNew(false)}>
              {t("common.dismiss")}
            </button>
          </div>
        </Show>
        {/* UX 15.3: after a reset on this device, the other devices are not
            devices of the account any more and the account holds no list of
            them; one dismissible note for the rest of the session. */}
        <Show when={auth.keyResetNote()}>
          <div class="lk-alert info" role="status">
            <div class="lk-fill">{t("settings.devices.reset_note")}</div>
            <button type="button" class="small" onClick={() => auth.dismissKeyResetNote()}>
              {t("common.dismiss")}
            </button>
          </div>
        </Show>
        <Show
          when={session() !== null}
          fallback={<p class="form-error">{t("settings.devices.sign_in_first")}</p>}
        >
          <section class="lk-card">
            <DevicesListView
              accountIdB64={session()!.accountIdB64}
              accountIdBytes={session()!.accountIdBytes}
              onRemovedNew={() => setRemovedNew(true)}
              reloadKey={listVersion}
            />
            <Show when={keysNotSent()}>
              <p class="form-info" role="status">
                {t("device_link.keys_not_sent")}
              </p>
            </Show>
            <div class="lk-actions">
              <button
                type="button"
                class="primary"
                aria-expanded={add() !== "closed"}
                disabled={!hasUsername()}
                onClick={() => {
                  setKeysNotSent(false);
                  setAdd(add() === "closed" ? "pick" : "closed");
                }}
              >
                <Icon name="plus" size={20} />
                {t("devices.add.title")}
              </button>
            </div>
            <Show when={!hasUsername()}>
              <p class="lk-meta" style={{ margin: 0 }}>{t("device_link.pairing.needs_username")}</p>
            </Show>
          </section>
          <Show when={add() !== "closed" && hasUsername()}>
            <section class="lk-card" aria-label={t("devices.add.title")}>
              <Switch>
                <Match when={add() === "pick"}>
                  <h2>{t("devices.add.title")}</h2>
                  <p class="lk-card-desc">{t("settings.devices.add.lede")}</p>
                  <div class="lk-device-add">
                    <button type="button" class="lk-option-card" onClick={() => setAdd("scan")}>
                      <Icon name="qrcode-scan" size={24} />
                      <strong>{t("devices.add.side.scan")}</strong>
                      <span>{t("devices.add.side.scan_detail")}</span>
                    </button>
                    <button type="button" class="lk-option-card" onClick={() => setAdd("show")}>
                      <Icon name="qrcode" size={24} />
                      <strong>{t("devices.add.side.show")}</strong>
                      <span>{t("devices.add.side.show_detail")}</span>
                    </button>
                  </div>
                  <p class="lk-meta" style={{ margin: 0 }}>
                    {t("settings.devices.add.no_camera", {
                      method: t("recovery.method.device.title"),
                      prompt: t("device_link.request.title"),
                    })}
                  </p>
                </Match>
                <Match when={add() === "show"}>
                  <PairView
                    accountIdB64={session()!.accountIdB64}
                    accountIdBytes={session()!.accountIdBytes}
                    username={session()!.username}
                    onBack={() => setAdd("pick")}
                  />
                </Match>
                <Match when={add() === "scan"}>
                  <ScanView
                    accountIdB64={session()!.accountIdB64}
                    accountIdBytes={session()!.accountIdBytes}
                    username={session()!.username}
                    onBack={() => setAdd("pick")}
                    onLinked={onScanLinked}
                  />
                </Match>
              </Switch>
            </section>
          </Show>
        </Show>
    </>
  );
}

/** The words a device row needs, in the current language (ADR-0080). */
export function deviceRowWords(): RowWords {
  const locale = currentLanguage();
  return {
    device: t("devices.row.device"),
    online: t("devices.row.online"),
    app: (version) => (version === "" ? t("devices.row.app_name") : t("devices.row.app", { version })),
    place: (city, country) => t("devices.row.place", { city, country }),
    countryName: (code) => countryNameOf(code, locale),
  };
}

/** The icon of a row, by platform (docs/ux/second-device.md section 3). */
export function deviceIconName(kind: DeviceIconKind): IconName {
  switch (kind) {
    case "phone":
      return "smartphone";
    case "tablet":
      return "tablet";
    case "computer":
      return "laptop";
    case "browser":
      return "globe";
    default:
      return "devices";
  }
}

// ---- Your devices (list + remove) -------------------------------

function DevicesListView(props: {
  readonly accountIdB64: string;
  readonly accountIdBytes: Uint8Array;
  /** A row that carried the `New` label was removed. */
  readonly onRemovedNew: () => void;
  /** Read the list again when this changes (a device was linked here). */
  readonly reloadKey: () => number;
}): JSX.Element {
  const forgetThisDevice = useForgetThisDevice();
  /** UX 17.5: the row is a device the notice is about (pending, or seen on
   *  this visit). */
  const isNew = (device: DeviceListItem): boolean =>
    !device.isSelf && highlightedDeviceKeys().has(bytesToHex(device.signaturePublicKey));
  /** Only the first highlighted row is scrolled into view. */
  let scrolledToNew = false;
  const auth = useAuth();
  // ADR-0074 section 2.3: removing a device is one operation with an owed
  // record (`devices/removal.ts`); the sheet below starts it.
  const removal = useDeviceRemoval();
  const sync = useDeviceGroupSync();
  type State =
    | { kind: "loading" }
    | { kind: "ready"; devices: readonly DeviceListItem[] }
    | { kind: "error"; message: () => string };
  const [state, setState] = createSignal<State>({ kind: "loading" });
  /** The rows of the two sections, from the roster and the cards. */
  const sections = (): { self: DeviceRowInput | null; others: DeviceRowInput[] } => {
    const s = state();
    if (s.kind !== "ready") return { self: null, others: [] };
    const cards = deviceCards();
    // UX section 3: this device's row is built from what it knows about
    // itself, never looked up among the cards the others sent.
    const selfCard = selfRowCard(ownDeviceCard(), currentOwnFields(), nowMs());
    return orderDeviceRows(
      s.devices.map((d) => {
        const keyHex = bytesToHex(d.signaturePublicKey);
        const card = d.isSelf ? selfCard : (cards[keyHex] ?? null);
        return { keyHex, leafIndex: d.leafIndex, isSelf: d.isSelf, card };
      }),
    );
  };
  const deviceOf = (row: DeviceRowInput): DeviceListItem | null => {
    const s = state();
    if (s.kind !== "ready") return null;
    return s.devices.find((d) => bytesToHex(d.signaturePublicKey) === row.keyHex) ?? null;
  };
  // The minute ticks so "14:05" becomes "Sun" without a reload.
  const [nowMs, setNowMs] = createSignal(Date.now());
  const tick = setInterval(() => setNowMs(Date.now()), 60_000);
  onCleanup(() => clearInterval(tick));
  const viewOf = (row: DeviceRowInput): DeviceRowView =>
    deviceRowView(row, deviceRowWords(), nowMs(), displayLocale());
  // "Remove all other devices" (UX section 3): its sheet, and each row's own
  // progress while it runs; a row that failed keeps "Could not remove".
  const [removeAllOpen, setRemoveAllOpen] = createSignal(false);
  const [rowRun, setRowRun] = createSignal<Readonly<Record<string, "removing" | "failed">>>({});
  const setRowRunOf = (keyHex: string, value: "removing" | "failed" | null): void => {
    const next = { ...rowRun() };
    if (value === null) delete next[keyHex];
    else next[keyHex] = value;
    setRowRun(next);
  };
  // The remove sheet (UX 18.1): the device it is about and its label.
  const [sheet, setSheet] = createSignal<{ device: DeviceListItem; label: string } | null>(null);
  const [working, setWorking] = createSignal(false);
  const [sheetLine, setSheetLine] = createSignal<(() => string) | null>(null);
  // The row whose owed removal is being continued from its retry button.
  const [retrying, setRetrying] = createSignal<string | null>(null);
  const [rowLine, setRowLine] = createSignal<(() => string) | null>(null);
  const [doneLine, setDoneLine] = createSignal(false);
  // UX 18.1: why the device is removed. Neither is chosen at first and the
  // main button waits for one. "stolen" removes the device AND changes the
  // account keys (ADR-0074 part 3).
  const rotation = useKeyRotation();
  const [reason, setReason] = createSignal<"unused" | "stolen" | null>(null);
  // The device was removed and the keys were not changed: `Try again` /
  // `Not now`, in the sheet (or, after a reload, in the sheet opened from
  // the list's line).
  const [notStarted, setNotStarted] = createSignal(false);
  // The sheet opened from the list's line for a rotation left unfinished.
  const [retryOpen, setRetryOpen] = createSignal(false);
  const [rotateDone, setRotateDone] = createSignal(false);
  /** A rotation whose device was removed but whose keys were not changed. */
  const rotationLeftover = (): boolean => {
    const r = rotation.record();
    return r !== null && !rotationCommitted(r) && r.done.includes("remove");
  };
  const activeLine = (): RotationStepLine | null => {
    const step = rotation.activeStep();
    return step === null ? null : rotationStepLine(step);
  };

  const username = (): string => {
    const s = auth.state();
    return s.kind === "session" ? s.account.username : "";
  };
  const gate = createProofGate({
    auth,
    copy: PROOF_COPY.removeDevice,
    busy: working,
    sessionToken: () =>
      sheet() !== null || retryOpen() || removeAllOpen()
        ? (auth.identitySecrets()?.sessionToken ?? null)
        : null,
    usernameKnown: () => username().trim().length > 0,
  });

  /** The owed record of a row, by the device's id. */
  const recordOf = (device: DeviceListItem) => {
    const id = deviceIdB64Url(device.signaturePublicKey);
    return removal.owed().find((r) => r.deviceIdB64 === id) ?? null;
  };
  const rowState = (device: DeviceListItem) => removalRowState(recordOf(device));
  /** Signed out at the server; the rest is still owed. */
  const finishing = (device: DeviceListItem): boolean => rowState(device) !== "normal";
  /** The owed step waits on the person's passkey (`Finish removing`). */
  const needsPerson = (device: DeviceListItem): boolean => rowState(device) === "needs-person";

  // The roster can move while a read is running: only the newest read lands.
  let loadRun = 0;
  /** Read the list. `quiet`: a list already on screen stays there meanwhile,
   *  and stays if the read fails (the person asked for nothing). */
  async function load(options: { readonly quiet?: boolean } = {}): Promise<void> {
    const run = ++loadRun;
    const quiet = options.quiet === true && state().kind === "ready";
    if (!quiet) setState({ kind: "loading" });
    try {
      const deviceKey = await getDeviceKey(props.accountIdB64);
      if (run !== loadRun) return;
      if (deviceKey === null) {
        if (!quiet) setState({ kind: "error", message: noDeviceKey });
        return;
      }
      const list = await listDevices({
        accountIdBytes: props.accountIdBytes,
        accountIdB64: props.accountIdB64,
        deviceKey,
      });
      if (run !== loadRun) return;
      setState({ kind: "ready", devices: list.devices });
    } catch (err) {
      if (run !== loadRun) return;
      const message = failureText(err, "settings.devices.error.load");
      if (!quiet) setState({ kind: "error", message });
    }
  }

  /**
   * G-13 (ADR-0014 / ADR-0015): the passkey attestation bound to the removed
   * leaf, carried with the DeviceGroup Remove commit so peers can verify it.
   * `null` when the account has no passkey (a 404 from the ceremony start;
   * the DeviceGroup policy is off there). A cancelled gesture or any other
   * failure throws, and the caller removes nothing (fail-closed).
   */
  async function removalAttestation(target: DeviceListItem): Promise<Uint8Array | null> {
    const sessionToken = auth.identitySecrets()?.sessionToken ?? null;
    if (sessionToken === null) return null;
    const wc = new WebauthnClient();
    wc.setSessionToken(sessionToken);
    try {
      const actionHashB64 = await actionHashForRemoveDevice(target.signaturePublicKey);
      const result = await wc.assertAction(actionHashB64);
      return base64UrlDecodeNoPad(result.attestation_b64);
    } catch (err) {
      if (err instanceof WebauthnHttpError && err.status === 404) return null;
      throw err;
    }
  }

  function openSheet(device: DeviceListItem, label: string): void {
    gate.clear();
    setSheetLine(null);
    setRowLine(null);
    setDoneLine(false);
    setRotateDone(false);
    setReason(null);
    setNotStarted(false);
    closeWhenDone = false;
    setSheet({ device, label });
  }

  /** The list's line for a rotation left unfinished: the same sheet, with
   *  the proof block and `Try again` / `Not now`. */
  function openRetrySheet(): void {
    gate.clear();
    setSheetLine(null);
    setReason("stolen");
    setNotStarted(true);
    closeWhenDone = false;
    setRetryOpen(true);
  }

  // `Esc` closes the dialog element even while the removal is running; the
  // state then follows it once the run has its answer (the row shows it).
  let closeWhenDone = false;
  function closeSheet(): void {
    if (working()) {
      closeWhenDone = true;
      return;
    }
    gate.clear();
    setSheetLine(null);
    setSheet(null);
    setRetryOpen(false);
    setNotStarted(false);
  }

  /** What a run of the rotation came to, for the sheet (UX 18.1's table). */
  async function showRotation(result: RotateResult, grant: string | null): Promise<void> {
    if (result.kind === "blocked") {
      setSheetLine(() => REMOVE_DEVICE_COPY.blocked);
      return;
    }
    if (result.kind === "not-ready") {
      setSheetLine(() => () => t("common.error.session_not_ready"));
      return;
    }
    const outcome = result.outcome;
    if (outcome.kind === "not-removed") {
      // Nothing was removed: the removal's own states.
      if (outcome.failure === "proof-required" || outcome.failure === "rate-limited") {
        const failure = gate.failed(result.error ?? new FreshAuthRequiredError(), grant);
        if (failure.kind === "other") setSheetLine(() => REMOVE_DEVICE_COPY.notRevoked);
        return;
      }
      setSheetLine(() => revokeFailureLine(outcome.failure));
      return;
    }
    if (outcome.kind === "not-started") {
      // The device WAS removed; the keys are unchanged.
      setNotStarted(true);
      if (outcome.reason === "proof-required" || outcome.reason === "rate-limited") {
        // The block words these: the proof again, or the wait.
        gate.failed(result.error ?? new FreshAuthRequiredError(), grant);
      }
      setSheetLine(() =>
        outcome.reason === "account-key-required" ? REMOVE_DEVICE_COPY.tryLater : ROTATE_COPY.notStarted,
      );
      await load();
      return;
    }
    // The keys were changed. Publishing still owed: the words are withheld
    // with the existing "publish owed" copy and retried by itself. Complete:
    // the new-phrase screen is up, then this line.
    setWorking(false);
    gate.clear();
    setSheet(null);
    setRetryOpen(false);
    setNotStarted(false);
    if (outcome.kind === "complete") setRotateDone(true);
    await load();
  }

  /** `Remove and change keys`, and `Try again`. */
  async function onConfirmRotate(): Promise<void> {
    if (working()) return;
    const open = sheet();
    setSheetLine(null);
    setWorking(true);
    try {
      const grant = await gate.ensure();
      if (grant === null) return;
      if (open === null || notStarted()) {
        // The record names the device; its removal already has its answer.
        await showRotation(await rotation.retry(grant), grant);
        return;
      }
      const target = open.device;
      const targetWasNew = isNew(target);
      let attestation: Uint8Array | null;
      try {
        attestation = await removalAttestation(target);
      } catch (err) {
        setSheetLine(() => failureText(err, "settings.devices.error.remove"));
        return;
      }
      const result = await rotation.rotate(target.signaturePublicKey, grant, attestation);
      if (result.kind === "ran" && result.outcome.kind !== "not-removed" && targetWasNew) {
        props.onRemovedNew();
      }
      await showRotation(result, grant);
    } catch (err) {
      setSheetLine(() => failureText(err, "settings.devices.error.remove"));
    } finally {
      setWorking(false);
      if (closeWhenDone) {
        closeWhenDone = false;
        closeSheet();
      }
    }
  }

  /** `Not now`: the device stays removed, the keys stay as they are. */
  async function onNotNow(): Promise<void> {
    if (working()) return;
    await rotation.notNow();
    closeSheet();
    await load();
  }

  /** The sheet's main button. Nothing is removed before the proof passes;
   *  nothing else happens when the sign-out at the server is refused. */
  async function onConfirmRemove(): Promise<void> {
    if (reason() === "stolen") {
      await onConfirmRotate();
      return;
    }
    const open = sheet();
    if (open === null || working() || reason() === null) return;
    const target = open.device;
    setSheetLine(null);
    setWorking(true);
    try {
      if (removal.blocked()) {
        setSheetLine(() => REMOVE_DEVICE_COPY.blocked);
        return;
      }
      const grant = await gate.ensure();
      if (grant === null) return;
      const targetWasNew = isNew(target);
      let attestation: Uint8Array | null;
      try {
        attestation = await removalAttestation(target);
      } catch (err) {
        // The gesture was dismissed or failed: the device was not removed.
        setSheetLine(() => failureText(err, "settings.devices.error.remove"));
        return;
      }
      const result = await removal.remove(target.signaturePublicKey, grant, attestation);
      if (result.kind === "blocked") {
        setSheetLine(() => REMOVE_DEVICE_COPY.blocked);
        return;
      }
      if (result.kind === "not-ready") {
        setSheetLine(() => () => t("common.error.session_not_ready"));
        return;
      }
      const outcome = result.outcome;
      if (outcome.kind === "not-revoked") {
        if (outcome.failure === "proof-required" || outcome.failure === "rate-limited") {
          // The block words these: the proof again (no error), or the wait.
          const failure = gate.failed(result.revokeError ?? new FreshAuthRequiredError(), grant);
          if (failure.kind === "other") setSheetLine(() => REMOVE_DEVICE_COPY.notRevoked);
          return;
        }
        setSheetLine(() => revokeFailureLine(outcome.failure));
        return;
      }
      // Signed out at the server: the sheet closes. A removal still
      // finishing shows on the row; nothing is an error from here.
      setWorking(false);
      gate.clear();
      setSheet(null);
      if (outcome.kind === "complete") setDoneLine(true);
      if (targetWasNew) props.onRemovedNew();
      await load();
    } catch (err) {
      setSheetLine(() => failureText(err, "settings.devices.error.remove"));
    } finally {
      setWorking(false);
      if (closeWhenDone) {
        closeWhenDone = false;
        closeSheet();
      }
    }
  }

  /** `Finish removing`: a removal that was signed out at the server but
   *  needs the passkey gesture again to leave the device list (after a
   *  relaunch, or once the first attestation aged out). */
  async function onRetryRow(device: DeviceListItem): Promise<void> {
    const id = deviceIdB64Url(device.signaturePublicKey);
    if (retrying() !== null) return;
    setRetrying(id);
    setRowLine(null);
    try {
      // The passkey again, then the owed steps from the record.
      const attestation = await removalAttestation(device);
      const result = await removal.remove(device.signaturePublicKey, null, attestation);
      if (result.kind === "ran" && result.outcome.kind === "complete") setDoneLine(true);
      await load();
    } catch (err) {
      setRowLine(() => failureText(err, "settings.devices.error.remove"));
    } finally {
      setRetrying(null);
    }
  }

  function openRemoveAll(): void {
    gate.clear();
    setSheetLine(null);
    setDoneLine(false);
    setRemoveAllOpen(true);
  }

  function closeRemoveAll(): void {
    if (working()) return;
    gate.clear();
    setSheetLine(null);
    setRemoveAllOpen(false);
  }

  /** `Remove all`: one proof for all of them, then each device's own
   *  removal (ADR-0074), one after another. A device that could not be
   *  removed keeps its row with its own `Remove`. */
  async function onConfirmRemoveAll(): Promise<void> {
    if (working()) return;
    setSheetLine(null);
    setWorking(true);
    try {
      if (removal.blocked()) {
        setSheetLine(() => REMOVE_DEVICE_COPY.blocked);
        return;
      }
      const grant = await gate.ensure();
      if (grant === null) return;
      const targets = sections()
        .others.map((row) => deviceOf(row))
        .filter((d): d is DeviceListItem => d !== null && !finishing(d));
      setRemoveAllOpen(false);
      gate.clear();
      let anyNew = false;
      for (const target of targets) {
        const keyHex = bytesToHex(target.signaturePublicKey);
        setRowRunOf(keyHex, "removing");
        try {
          const attestation = await removalAttestation(target);
          const result = await removal.remove(target.signaturePublicKey, grant, attestation);
          if (result.kind === "ran" && result.outcome.kind !== "not-revoked") {
            setRowRunOf(keyHex, null);
            if (isNew(target)) anyNew = true;
          } else {
            setRowRunOf(keyHex, "failed");
          }
        } catch (err) {
          setRowRunOf(keyHex, "failed");
          // Say why under the list when the reason has words of its own (the
          // passkey the desktop app cannot use, docs/ux/desktop.md).
          if (screenText(err) !== null) setRowLine(() => failureText(err, "settings.devices.error.remove"));
        }
      }
      if (anyNew) props.onRemovedNew();
      await load();
    } catch (err) {
      setSheetLine(() => failureText(err, "settings.devices.error.remove"));
    } finally {
      setWorking(false);
    }
  }

  createEffect(() => {
    void load();
  });
  // A device linked from the scan route: read the list again so its row
  // shows (docs/ux/second-device.md section 2.1).
  createEffect(
    on(
      () => props.reloadKey(),
      () => void load(),
      { defer: true },
    ),
  );
  // Any commit that changed the account's devices, made here on any route (the
  // code route's prompt lives in the app shell) or received: the list follows
  // the roster (docs/ux/second-device.md section 3).
  reloadWhenRosterChanges(sync.deviceRoster, () => void load({ quiet: true }));
  // A record that finished elsewhere (the whole-session runtime) removes a
  // row: read the list again when the set of records changes.
  createEffect(
    on(
      () => removal.owed().length,
      () => void load(),
      { defer: true },
    ),
  );

  return (
    <div class="lk-stack" style={{ gap: "8px" }}>
      <h2>{t("settings.devices.list.title")}</h2>
      <p class="lk-card-desc">{t("settings.devices.list.lede")}</p>
      {/* ADR-0074 T1 point 15: while a key-reset publish is owed, auth and the
          directory hold different account keys; no removal runs then. */}
      <Show when={removal.blocked()}>
        <p class="form-info" role="status">{REMOVE_DEVICE_COPY.blocked()}</p>
      </Show>
      <Show when={doneLine()}>
        <p class="form-info" role="status">{REMOVE_DEVICE_COPY.done()}</p>
      </Show>
      <Show when={rotateDone()}>
        <p class="form-info" role="status">{ROTATE_COPY.done()}</p>
      </Show>
      {/* UX 18.1: the device was removed, the keys were not changed (a
          rotation left unfinished, also after a relaunch). */}
      <Show when={rotationLeftover() && sheet() === null && !retryOpen()}>
        <div class="form-error" role="alert">
          <p>{ROTATE_COPY.notStarted()}</p>
          <div class="lk-actions">
            <button type="button" class="small ghost" onClick={() => void onNotNow()}>
              {ROTATE_COPY.notNow()}
            </button>
            <button type="button" class="small" onClick={openRetrySheet}>
              {ROTATE_COPY.retry()}
            </button>
          </div>
        </div>
      </Show>
      <Show when={rowLine()}>
        {(line) => (
          <p class="form-error" role="alert">
            {line()()}
          </p>
        )}
      </Show>
      <Switch>
        <Match when={state().kind === "loading"}>
          <p class="lk-muted">{t("common.loading")}</p>
        </Match>
        <Match when={state().kind === "ready"}>
          {(_) => {
            const row = (input: DeviceRowInput): JSX.Element => {
              const device = deviceOf(input);
              const view = (): DeviceRowView => viewOf(input);
              const run = (): "removing" | "failed" | undefined => rowRun()[input.keyHex];
              return (
                <li
                  class="lk-card-row"
                  classList={{ "lk-device-new": device !== null && isNew(device) }}
                  ref={(el) => {
                    // The first new device's row is scrolled into view.
                    if (!scrolledToNew && device !== null && isNew(device)) {
                      scrolledToNew = true;
                      queueMicrotask(() => el.scrollIntoView({ block: "nearest" }));
                    }
                  }}
                >
                  <span class="lk-card-row-icon">
                    <Icon name={deviceIconName(view().icon)} size={20} />
                  </span>
                  <div class="lk-card-row-body">
                    <span class="lk-card-row-title">
                      {view().title}
                      <Show when={device !== null && isNew(device)}>
                        {" "}
                        <span class="lk-badge">{t("settings.devices.new_badge")}</span>
                      </Show>
                    </span>
                    <Show when={view().detail !== ""}>
                      <span class="lk-card-row-sub">{view().detail}</span>
                    </Show>
                    <Show when={view().place !== ""}>
                      <span class="lk-card-row-sub">{view().place}</span>
                    </Show>
                    {/* UX 18.1: signed out, the removal still finishing.
                        No Remove control and no error. */}
                    <Show when={device !== null && finishing(device)}>
                      <span class="lk-card-row-sub" role="status">
                        {REMOVE_DEVICE_COPY.pending()}
                      </span>
                    </Show>
                    <Show when={run() === "removing"}>
                      <span class="lk-card-row-sub" role="status">
                        {REMOVE_DEVICE_COPY.working()}
                      </span>
                    </Show>
                    <Show when={run() === "failed"}>
                      <span class="lk-card-row-sub" role="alert" style={{ color: "var(--danger)" }}>
                        {t("devices.remove_all.row_failed")}
                      </span>
                    </Show>
                  </div>
                  <div class="lk-stack" style={{ gap: "4px", "align-items": "flex-end" }}>
                    <Show when={view().activity !== ""}>
                      <span class="lk-meta">{view().activity}</span>
                    </Show>
                    {/* docs/ux/settings.md section 6: this device's row
                        has Forget where the others have Remove. */}
                    <Show when={input.isSelf}>
                      <button
                        type="button"
                        class="ghost small"
                        style={{ color: "var(--danger)" }}
                        onClick={() => void forgetThisDevice()}
                      >
                        {t("settings.devices.forget")}
                      </button>
                    </Show>
                    <Show when={!input.isSelf && device !== null && run() !== "removing"}>
                      <Show
                        when={device !== null && !finishing(device)}
                        fallback={
                          // Only when the owed step is waiting on the
                          // person: the passkey again, then the rest.
                          <Show when={device !== null && needsPerson(device)}>
                            <button
                              type="button"
                              class="ghost small"
                              disabled={retrying() !== null || removal.blocked()}
                              onClick={() => {
                                if (device !== null) void onRetryRow(device);
                              }}
                            >
                              {REMOVE_DEVICE_COPY.finish()}
                            </button>
                          </Show>
                        }
                      >
                        <button
                          type="button"
                          class="ghost small"
                          style={{ color: "var(--danger)" }}
                          disabled={removal.blocked() || working()}
                          onClick={() => {
                            if (device === null) return;
                            setRowRunOf(input.keyHex, null);
                            openSheet(device, view().title);
                          }}
                        >
                          {t("common.remove")}
                        </button>
                      </Show>
                    </Show>
                  </div>
                </li>
              );
            };
            return (
              <div class="lk-stack" style={{ gap: "12px" }}>
                <Show when={sections().self}>
                  {(self) => (
                    <section class="lk-stack" style={{ gap: "6px" }} aria-label={t("devices.section.this_device")}>
                      <h3>{t("devices.section.this_device")}</h3>
                      <ul class="lk-list tight">{row(self())}</ul>
                    </section>
                  )}
                </Show>
                <Show when={sections().others.length > 0}>
                  <section class="lk-stack" style={{ gap: "6px" }} aria-label={t("devices.section.other_devices")}>
                    <h3>{t("devices.section.other_devices")}</h3>
                    {/* Under the heading, only when there is one to remove. */}
                    <div class="lk-stack" style={{ gap: "2px" }}>
                      <button
                        type="button"
                        class="ghost"
                        style={{ color: "var(--danger)", "align-self": "flex-start" }}
                        disabled={removal.blocked() || working()}
                        onClick={openRemoveAll}
                      >
                        {t("devices.remove_all")}
                      </button>
                      <span class="lk-meta">{t("devices.remove_all.sub")}</span>
                    </div>
                    <ul class="lk-list tight">
                      <For each={sections().others}>{(input) => row(input)}</For>
                    </ul>
                  </section>
                </Show>
              </div>
            );
          }}
        </Match>
        <Match when={state().kind === "error"}>
          {(_) => {
            const s = state();
            const message = s.kind === "error" ? s.message() : "";
            return (
              <div>
                <p class="form-error">{message}</p>
                <button type="button" onClick={() => void load()}>
                  {t("common.try_again")}
                </button>
              </div>
            );
          }}
        </Match>
      </Switch>
      {/* UX 18.1: the app's own sheet, never a system dialog. The proof
          block sits in it; the main button is the only way forward. */}
      <ModalLayer
        open={sheet() !== null || retryOpen()}
        title={reason() === "stolen" ? ROTATE_COPY.title() : REMOVE_DEVICE_COPY.title(sheet()?.label ?? "")}
        onClose={closeSheet}
      >
        <div class="lk-stack" style={{ gap: "12px" }}>
          <Show when={reason() !== "stolen"}>
            <p>{REMOVE_DEVICE_COPY.body()}</p>
          </Show>
          {/* The reason pair: one group, neither chosen at first. Hidden once
              the device is removed (the rotation is being retried). */}
          <Show when={!notStarted() && !(working() && reason() === "stolen")}>
            <div role="radiogroup" aria-label={REMOVE_DEVICE_COPY.title(sheet()?.label ?? "")} class="lk-stack" style={{ gap: "6px" }}>
              <label class="lk-row" style={{ gap: "8px" }}>
                <input
                  type="radio"
                  name="lk-remove-reason"
                  checked={reason() === "unused"}
                  disabled={working()}
                  onChange={() => setReason("unused")}
                />
                <span>{ROTATE_COPY.reasonUnused()}</span>
              </label>
              <label class="lk-row" style={{ gap: "8px" }}>
                <input
                  type="radio"
                  name="lk-remove-reason"
                  checked={reason() === "stolen"}
                  disabled={working()}
                  onChange={() => setReason("stolen")}
                />
                <span>{ROTATE_COPY.reasonStolen()}</span>
              </label>
            </div>
          </Show>
          <Show when={reason() === "stolen"}>
            <Show
              when={working()}
              fallback={
                <Show when={!notStarted()}>
                  <p>{ROTATE_COPY.lede()}</p>
                  <ul class="lk-list tight">
                    <For
                      each={ROTATE_COPY.effects(
                        newWordsShown(phraseProtectedHere(props.accountIdB64), username().trim().length > 0),
                      )}
                    >{(line) => <li>{line}</li>}</For>
                  </ul>
                </Show>
              }
            >
              {/* One line active at a time, no percentage; each is announced
                  once when it becomes active. */}
              <ol class="lk-list tight" aria-live="polite">
                <li aria-current={activeLine() === "remove" ? "step" : undefined} classList={{ "lk-muted": activeLine() !== "remove" }}>
                  {ROTATE_COPY.stepRemove()}
                </li>
                <li aria-current={activeLine() === "keys" ? "step" : undefined} classList={{ "lk-muted": activeLine() !== "keys" }}>
                  {ROTATE_COPY.stepKeys()}
                </li>
                <li aria-current={activeLine() === "devices" ? "step" : undefined} classList={{ "lk-muted": activeLine() !== "devices" }}>
                  {ROTATE_COPY.stepDevices()}
                </li>
              </ol>
            </Show>
          </Show>
          <ProofBlock gate={gate} />
          <Show when={sheetLine()}>
            {(line) => (
              <div class="form-error" role="alert">
                {line()()}
              </div>
            )}
          </Show>
          <div class="lk-actions">
            <Show
              when={notStarted()}
              fallback={
                // Cancel is disabled from the first step.
                <button type="button" disabled={working()} onClick={closeSheet}>
                  {REMOVE_DEVICE_COPY.cancel()}
                </button>
              }
            >
              <button type="button" disabled={working()} onClick={() => void onNotNow()}>
                {ROTATE_COPY.notNow()}
              </button>
            </Show>
            <button
              type="button"
              class="primary danger"
              disabled={working() || reason() === null || !gate.view().ready}
              onClick={() => void onConfirmRemove()}
            >
              {notStarted()
                ? ROTATE_COPY.retry()
                : reason() === "stolen"
                  ? ROTATE_COPY.confirm()
                  : working()
                    ? REMOVE_DEVICE_COPY.working()
                    : REMOVE_DEVICE_COPY.confirm()}
            </button>
          </div>
        </div>
      </ModalLayer>
      {/* UX section 3: Remove all other devices. One proof covers all. */}
      <ModalLayer open={removeAllOpen()} title={t("devices.remove_all.title")} onClose={closeRemoveAll}>
        <div class="lk-stack" style={{ gap: "12px" }}>
          <p>{t("devices.remove_all.body")}</p>
          <ProofBlock gate={gate} />
          <Show when={sheetLine()}>
            {(line) => (
              <div class="form-error" role="alert">
                {line()()}
              </div>
            )}
          </Show>
          <div class="lk-actions">
            <button type="button" disabled={working()} onClick={closeRemoveAll}>
              {REMOVE_DEVICE_COPY.cancel()}
            </button>
            <button
              type="button"
              class="primary danger"
              disabled={working() || !gate.view().ready}
              onClick={() => void onConfirmRemoveAll()}
            >
              {working() ? REMOVE_DEVICE_COPY.working() : t("devices.remove_all.confirm")}
            </button>
          </div>
        </div>
      </ModalLayer>
    </div>
  );
}

// ---- Show a code (this device joins) ----------------------------


function PairView(props: {
  readonly accountIdB64: string;
  readonly accountIdBytes: Uint8Array;
  readonly username: string;
  readonly onBack: () => void;
}): JSX.Element {
  type State =
    | { kind: "idle" }
    | { kind: "preparing" }
    | { kind: "waiting"; session: JoinSession; abort: AbortController }
    | { kind: "joining" }
    | { kind: "done" }
    | { kind: "error"; message: () => string };
  const auth = useAuth();
  const [state, setState] = createSignal<State>({ kind: "idle" });
  /** Set by `onCleanup`. `start` spans several awaits before there is a
   *  session for the cleanup to abort; it checks this after each, so leaving
   *  the panel meanwhile creates no session and starts no long poll. */
  let disposed = false;
  /** docs/ux/second-device.md section 2.1: the one locate request of this
   *  screen, started when the code screen first opens and kept for every
   *  attempt on it. */
  let place: PairingPlace | null = null;

  async function start(): Promise<void> {
    setState({ kind: "preparing" });
    place ??= startPairingLocate();
    const pairingPlace = place;
    try {
      const deviceKey = await getDeviceKey(props.accountIdB64);
      if (disposed) return;
      if (deviceKey === null) {
        setState({ kind: "error", message: noDeviceKey });
        return;
      }
      const loginHandle = await ownPairingHandle(props.username);
      if (disposed) return;
      const sess = await prepareJoinFlow({
        accountIdBytes: props.accountIdBytes,
        accountIdB64: props.accountIdB64,
        deviceKey,
        loginHandle,
        onOwnPredecessorsStored: () => auth.rebindAfterStateBundle(props.accountIdB64),
        place: pairingPlace,
      });
      if (disposed) {
        sess.dispose();
        return;
      }
      const abort = new AbortController();
      setState({ kind: "waiting", session: sess, abort });
      // Fire long-poll; await result inline.
      void (async (): Promise<void> => {
        try {
          const outcome = await sess.awaitWelcome(abort.signal);
          if (outcome.kind === "received") {
            setState({ kind: "joining" });
            // Phase 2a3d8-ui — pass the Welcome's DS cursor so
            // `accept` can poll past it for the scanner-side
            // history catch-up bundle.
            await sess.accept(outcome.welcome, {
              welcomeCursor: outcome.welcomeCursor,
            });
            sess.dispose();
            setState({ kind: "done" });
          } else if (outcome.kind === "timeout") {
            sess.dispose();
            setState({ kind: "error", message: () => t("settings.devices.show.error.timeout") });
          } else {
            // cancelled — silent (user closed the form).
            sess.dispose();
            setState({ kind: "idle" });
          }
        } catch (err) {
          sess.dispose();
          setState({
            kind: "error",
            message: failureText(err, "devices.add.error.generic"),
          });
        }
      })();
    } catch (err) {
      setState({ kind: "error", message: failureText(err, "devices.add.error.generic") });
    }
  }

  function cancel(): void {
    const s = state();
    if (s.kind === "waiting") {
      s.abort.abort();
    }
  }

  onCleanup(() => {
    disposed = true;
    const s = state();
    if (s.kind === "waiting") {
      s.abort.abort();
    }
  });

  return (
    <div class="lk-stack" style={{ gap: "10px" }}>
      <button type="button" class="ghost small" style={{ "align-self": "flex-start" }} onClick={props.onBack}>
        <Icon name="chevron-back" size={20} />
        {t("devices.add.title")}
      </button>
      <h2>{t("devices.add.side.show")}</h2>
      <p class="lk-card-desc">{t("settings.devices.show.lede")}</p>
      <Switch>
        <Match when={state().kind === "idle"}>
          <div class="lk-actions">
            <button class="primary" type="button" onClick={() => void start()}>
              {t("settings.devices.show.start")}
            </button>
          </div>
        </Match>
        <Match when={state().kind === "preparing"}>
          <p class="lk-muted">{t("common.preparing")}</p>
        </Match>
        <Match when={state().kind === "waiting"}>
          <div class="lk-center">
            {/* The wire bytes as base64url text: byte mode, which every
                scanner reads, with no binary-frame surprises. */}
            <BrandedQr
              text={(() => {
                const s = state();
                return s.kind === "waiting" ? base64UrlEncodeNoPad(s.session.qrPayload) : "";
              })()}
              size={288}
            />
            <p class="lk-muted">{t("device_link.qr.waiting")}</p>
            <button type="button" onClick={cancel}>
              {t("common.cancel")}
            </button>
          </div>
        </Match>
        <Match when={state().kind === "joining"}>
          <p class="lk-muted">{t("devices.add.joining")}</p>
        </Match>
        <Match when={state().kind === "done"}>
          <p class="form-info">{t("devices.add.linked")}</p>
        </Match>
        <Match when={state().kind === "error"}>
          {(_) => {
            const s = state();
            const message = s.kind === "error" ? s.message() : "";
            return (
              <div>
                <p class="form-error">{message}</p>
                <button
                  type="button"
                  onClick={() => setState({ kind: "idle" })}
                >
                  {t("common.try_again")}
                </button>
              </div>
            );
          }}
        </Match>
      </Switch>
    </div>
  );
}

// ---- Scan a code (this device admits) ---------------------------

function ScanView(props: {
  readonly accountIdB64: string;
  readonly accountIdBytes: Uint8Array;
  readonly username: string;
  readonly onBack: () => void;
  /** The device was linked: back to the list (docs/ux/second-device.md
   *  section 2.1). `recoveryPublished`: the new device got the keys. */
  readonly onLinked: (recoveryPublished: boolean) => void;
}): JSX.Element {
  // ADR-0018 factor (a): the scanner side also transfers ACCESS +
  // IDENTITY to the fresh device (grant + phrase seed, sealed over
  // the pairing channel). Needs the live IdentitySecrets.
  const auth = useAuth();
  // ADR-0050 section 2.8 — the admission fan-out over every chat.
  const receive = useBackgroundReceive();
  // The state bundle never carries this account's own profile.
  const chats = useChats();
  type State =
    | { kind: "idle" }
    | { kind: "opening" }
    | { kind: "scanning" }
    // ADR-0018 / lakko-security finding #1 — a decoded pairing QR
    // parks here until the user explicitly confirms: the scan now
    // transfers DeviceGroup membership AND the identity seed AND a
    // session grant, so it must not run on a bare camera glance.
    // `card`: what the scanned device says about itself (UX section 2.1),
    // `null` when its payload carried none.
    | { kind: "confirm"; scannedBytes: Uint8Array; card: StoredDeviceCard | null }
    | { kind: "processing" }
    // No "done" state: a linked device goes straight back to the list
    // (docs/ux/second-device.md section 2.1, "When it is done").
    | { kind: "error"; message: () => string };
  const [state, setState] = createSignal<State>({ kind: "idle" });
  // UX 17.4: `Link device` needs the password or a passkey proven now. The
  // block sits in the confirm step; a failed proof leaves the step open
  // with the scanned code kept.
  const [proving, setProving] = createSignal(false);
  const gate = createProofGate({
    auth,
    copy: PROOF_COPY.addDeviceScan,
    passkeyFirst: true,
    busy: proving,
    sessionToken: () =>
      state().kind === "confirm" ? (auth.identitySecrets()?.sessionToken ?? null) : null,
    usernameKnown: () => props.username.trim().length > 0,
  });
  async function onLink(scannedBytes: Uint8Array): Promise<void> {
    setProving(true);
    try {
      // The proof first; nothing of the hand-over runs before it passes.
      if ((await gate.ensure()) === null) return;
    } finally {
      setProving(false);
    }
    await handleDecoded(scannedBytes);
  }
  const [videoRef, setVideoRef] = createSignal<HTMLVideoElement | null>(null);
  let stream: MediaStream | null = null;
  let rafHandle: number | null = null;
  /** One per `start`, advanced by `reset` and by the cleanup. The permission
   *  prompt has no time limit: the person can leave the panel (or press
   *  Cancel) while it is open, and a camera granted after that must be
   *  switched off at once, not shown to a screen that is gone. */
  let attempt = 0;

  function stopCamera(): void {
    if (rafHandle !== null) {
      cancelAnimationFrame(rafHandle);
      rafHandle = null;
    }
    if (stream !== null) {
      stream.getTracks().forEach((t) => t.stop());
      stream = null;
    }
    const v = videoRef();
    if (v !== null) {
      v.srcObject = null;
    }
  }

  onCleanup(() => {
    attempt += 1;
    stopCamera();
  });

  async function handleDecoded(scannedBytes: Uint8Array): Promise<void> {
    setState({ kind: "processing" });
    stopCamera();
    try {
      const deviceKey = await getDeviceKey(props.accountIdB64);
      if (deviceKey === null) {
        setState({ kind: "error", message: noDeviceKey });
        return;
      }
      // ADR-0018 factor (a), recovery payload v3: hand the new device a
      // session grant and the recovery phrase this device holds (as its
      // entropy). `runScanFlow` treats it strictly best-effort (a failure
      // there never breaks the pairing) and consumes the entropy. A device
      // that does not hold the phrase sends no recovery row, and the list
      // says so with the keys-not-sent line.
      const secrets = auth.identitySecrets();
      const recovery =
        secrets !== null
          ? await recoveryHalfFor({
              accountIdB64: props.accountIdB64,
              deviceKey,
              deviceAuthorizeStart: (): Promise<string> => {
                const grant = auth.freshProof();
                if (grant === null) throw new FreshAuthRequiredError();
                return new AuthClient().deviceAuthorizeStart(secrets.sessionToken, grant);
              },
            })
          : undefined;
      const scanned = await runScanFlow({
        scannedBytes,
        // ADR-0056: this account's own handle; a code made for another
        // account's name is refused with the wrong-account copy.
        loginHandle: await ownPairingHandle(props.username),
        accountIdBytes: props.accountIdBytes,
        accountIdB64: props.accountIdB64,
        deviceKey,
        ownKeysB64: ownKeysB64Of(chats.identity(), [
          chats.conversationAccountIdentity()?.signaturePublicKey,
        ]),
        ...(recovery !== undefined ? { recovery } : {}),
      });
      // ADR-0050 section 2.8 — admit the new device to every chat. Not
      // awaited: it waits for the device to land and publish its KeyPackage,
      // which is minutes, and the pairing itself is done.
      void receive.admitDevice(scanned.newDeviceKey).catch((err: unknown) => {
        // eslint-disable-next-line no-console
        console.warn("ADR-0050 admit device: fan-out failed", err);
      });
      // UX 17.5: this device let the new one in; no notice about it here.
      noteDeviceLetIn(props.accountIdB64, scanned.newDeviceKey);
      // Back to the list; the new row names the device from its card.
      props.onLinked(scanned.recoveryPublished);
    } catch (err) {
      setState({ kind: "error", message: failureText(err, "settings.devices.error.scan") });
    }
  }

  /** The card a scanned payload carries, read against this account's own
   *  handle; `null` on any failure (the hand-over reports a payload it
   *  refuses, as before). */
  async function scannedCard(bytes: Uint8Array): Promise<StoredDeviceCard | null> {
    try {
      return (await parsePairingQrPayload(bytes, await ownPairingHandle(props.username))).deviceCard;
    } catch {
      return null;
    }
  }

  /** Park a decoded code for confirmation, naming the device when its
   *  payload says what it is (UX section 2.1). */
  async function toConfirm(bytes: Uint8Array, mine: number): Promise<void> {
    const card = await scannedCard(bytes);
    if (mine !== attempt) return;
    setState({ kind: "confirm", scannedBytes: bytes, card });
  }

  async function start(): Promise<void> {
    setState({ kind: "opening" });
    const mine = ++attempt;
    let granted: MediaStream;
    try {
      granted = await navigator.mediaDevices.getUserMedia({
        video: { facingMode: "environment" },
        audio: false,
      });
    } catch (err) {
      if (mine !== attempt) return;
      setState({
        kind: "error",
        message: cameraFailure(err),
      });
      return;
    }
    if (mine !== attempt) {
      // Left, or cancelled, during the prompt: the camera goes off here,
      // since nothing else holds this stream.
      granted.getTracks().forEach((track) => track.stop());
      return;
    }
    stream = granted;
    const video = videoRef();
    if (video === null) {
      stopCamera();
      setState({ kind: "error", message: () => t("devices.scan.error.camera_failed") });
      return;
    }
    video.srcObject = stream;
    await video.play();
    // `stopCamera` already ran if the attempt was abandoned during `play`.
    if (mine !== attempt) return;
    setState({ kind: "scanning" });

    const canvas = document.createElement("canvas");
    const ctx = canvas.getContext("2d", { willReadFrequently: true });
    if (ctx === null) {
      setState({ kind: "error", message: () => t("devices.scan.error.camera_failed") });
      return;
    }
    const loop = (): void => {
      if (state().kind !== "scanning") return;
      if (video.readyState !== video.HAVE_ENOUGH_DATA) {
        rafHandle = requestAnimationFrame(loop);
        return;
      }
      canvas.width = video.videoWidth;
      canvas.height = video.videoHeight;
      ctx.drawImage(video, 0, 0, canvas.width, canvas.height);
      const image = ctx.getImageData(0, 0, canvas.width, canvas.height);
      const detected = jsQR(image.data, image.width, image.height);
      if (detected !== null) {
        const bytes = base64UrlDecodeNoPad(detected.data);
        if (bytes !== null) {
          // Park for explicit confirmation (lakko-security #1)
          // rather than running the transfer on a bare decode.
          stopCamera();
          void toConfirm(bytes, mine);
          return;
        }
        // Decoded text wasn't our base64url payload; keep
        // scanning — the user might have pointed the camera
        // at a different QR.
      }
      rafHandle = requestAnimationFrame(loop);
    };
    rafHandle = requestAnimationFrame(loop);
  }

  function reset(): void {
    attempt += 1;
    stopCamera();
    gate.clear();
    setState({ kind: "idle" });
  }

  return (
    <div class="lk-stack" style={{ gap: "10px" }}>
      <button type="button" class="ghost small" style={{ "align-self": "flex-start" }} onClick={props.onBack}>
        <Icon name="chevron-back" size={20} />
        {t("devices.add.title")}
      </button>
      <h2>{t("devices.add.side.scan")}</h2>
      <p class="lk-card-desc">{t("devices.scan.intro")}</p>
      <Switch>
        <Match when={state().kind === "idle"}>
          <div class="lk-actions">
            <button class="primary" type="button" onClick={() => void start()}>
              {t("devices.scan.open_camera")}
            </button>
          </div>
        </Match>
        <Match when={state().kind === "opening"}>
          <p class="lk-muted">{t("settings.devices.scan.opening")}</p>
        </Match>
        <Match when={state().kind === "scanning"}>
          <div class="lk-center">
            <video class="lk-camera" ref={(el) => {
              setVideoRef(el);
              paintVideoBehind(el);
            }} playsinline muted />
            <button type="button" onClick={reset}>
              {t("common.cancel")}
            </button>
          </div>
        </Match>
        <Match when={state().kind === "confirm"}>
          {(_) => {
            const s = state();
            const scanned = s.kind === "confirm" ? s.scannedBytes : null;
            const card = (): ReturnType<typeof pairingCardView> =>
              pairingCardView(s.kind === "confirm" ? s.card : null, deviceRowWords());
            return (
              <div>
                <p>
                  <strong>{pairingConfirmTitle(card().name)}</strong>
                </p>
                <Show when={card().detail !== ""}>
                  <p class="lk-muted">{card().detail}</p>
                </Show>
                <Show when={card().place !== ""}>
                  <p class="lk-muted">{card().place}</p>
                </Show>
                <p>{t("devices.scan.confirm.body")}</p>
                <ProofBlock gate={gate} />
                <div class="lk-actions">
                  <button
                    class="primary"
                    type="button"
                    disabled={!gate.view().ready}
                    onClick={() => {
                      if (scanned !== null) void onLink(scanned);
                    }}
                  >
                    {t("devices.scan.confirm.submit")}
                  </button>
                  <button type="button" onClick={reset}>
                    {t("common.cancel")}
                  </button>
                </div>
              </div>
            );
          }}
        </Match>
        <Match when={state().kind === "processing"}>
          <p class="lk-muted">{t("device_link.request.adding")}</p>
        </Match>
        <Match when={state().kind === "error"}>
          {(_) => {
            const s = state();
            const message = s.kind === "error" ? s.message() : "";
            return (
              <div>
                <p class="form-error">{message}</p>
                <button type="button" onClick={reset}>
                  {t("common.try_again")}
                </button>
              </div>
            );
          }}
        </Match>
      </Switch>
    </div>
  );
}

// ---- base64url helpers (no padding) -----------------------------

function base64UrlEncodeNoPad(bytes: Uint8Array): string {
  let binary = "";
  for (let i = 0; i < bytes.length; i += 1) {
    binary += String.fromCharCode(bytes[i] as number);
  }
  return btoa(binary)
    .replace(/\+/g, "-")
    .replace(/\//g, "_")
    .replace(/=+$/, "");
}

function base64UrlDecodeNoPad(s: string): Uint8Array | null {
  const padded = s + "===".slice((s.length + 3) % 4);
  const std = padded.replace(/-/g, "+").replace(/_/g, "/");
  try {
    const binary = atob(std);
    const out = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i += 1) {
      out[i] = binary.charCodeAt(i);
    }
    return out;
  } catch {
    return null;
  }
}
