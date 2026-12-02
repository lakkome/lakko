// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * Settings > Privacy > Export my data (`docs/ux/settings.md` section 9):
 * choose the parts, see the size made on this device, save the archive with
 * the platform's save dialog, then a progress bar with Cancel, and the done
 * or error state. The archive is written by `export-runner.ts`; this file
 * gathers what the device holds and draws the page.
 */

import { createMemo, createResource, createSignal, For, Match, onCleanup, Show, Switch, type JSX } from "solid-js";
import { useBeforeLeave } from "@solidjs/router";

import { useAuth } from "../../auth/AuthContext";
import { getDeviceKey } from "../../auth/key-store";
import { useWebauthnClient } from "../../auth/use-webauthn-client";
import { base64Decode } from "../../auth/account-id";
import { useCallLog } from "../../calls/CallLogContext";
import { callRowLabel } from "../../calls/call-log";
import { channelTitle } from "../../channels/channel-row";
import { formatAttachmentSize } from "../../chat/attachments";
import { attachmentRefFromPersisted } from "../../chat/persisted-attachment";
import { useChats, type ActiveGroup } from "../../chat/ChatContext";
import { conversationKindOf } from "../../chat/conversation-kind";
import { conversationTitle } from "../../chat/conversation-title";
import { useGroupNames } from "../../chat/GroupNameContext";
import { groupTitle } from "../../chat/group-title";
import { membershipFromPersisted, membershipSentences } from "../../chat/membership-rows";
import { loadMessageLog, type PersistedAttachment, type PersistedMessage } from "../../chat/message-log-store";
import { ownPersonKeyB64, personKeysOf } from "../../chat/person-key";
import { useLineage } from "../../chat/use-lineage";
import { bytesToHex } from "../../chat/folders/folder-model";
import { loadAccepted, peerContactByMemberPubkeys, type AcceptedContact } from "../../contacts/local-store";
import { useDeviceGroupSync } from "../../devices/sync/DeviceGroupSyncContext";
import { loadChannelPostLog } from "../../feed/channel-post-log-store";
import { t } from "../../l10n";
import { memberNameOf, realNameOf } from "../../profile/member-label";
import { avatarCacheBytes } from "../../profile/avatar-runtime";
import { useProfiles } from "../../profile/ProfileContext";
import { visibilitySetting } from "../../reach/visibility-store";
import { channelsState } from "../../state/channels-state";
import { StorageClient } from "../../storage/client";
import { appVersion } from "../../ui/app-version";
import { requestConfirm } from "../../ui/confirm-dialog";
import { Icon } from "../../ui/icons";
import { Spinner } from "../../ui/Spinner";
import { loadWasm } from "../../wasm";
import { viewOf } from "../who-can-find-me";
import {
  anyChosen,
  DEFAULT_EXPORT_CHOICES,
  EXPORT_PARTS,
  exportFileName,
  flagLists,
  mergeSegmentMessages,
  type ExportChoices,
  type ExportContactJson,
  type ExportSettingsJson,
  type ExportPart,
} from "./export-model";
import {
  estimateSizes,
  ExportCancelled,
  runExport,
  type ExportConversationSource,
  type ExportProgress,
  type ExportSources,
} from "./export-runner";
import { ExportTooLargeForBrowser, openExportSink, type ExportSink } from "./export-sink";

type Phase =
  | { readonly kind: "choose" }
  | { readonly kind: "running"; readonly progress: ExportProgress }
  | { readonly kind: "done"; readonly name: string; readonly bytes: number }
  | { readonly kind: "error"; readonly tooLarge?: true };

const PART_KEYS: Readonly<Record<ExportPart, string>> = {
  profile: "export.part.profile",
  contacts: "export.part.contacts",
  chats: "export.part.chats",
  media: "export.part.media",
  settings: "export.part.settings",
};

export function ExportPage(): JSX.Element {
  const auth = useAuth();
  const chats = useChats();
  const lineage = useLineage();
  const profiles = useProfiles();
  const groupNames = useGroupNames();
  const sync = useDeviceGroupSync();
  const callLog = useCallLog();
  const { client } = useWebauthnClient();

  const [choices, setChoices] = createSignal<ExportChoices>(DEFAULT_EXPORT_CHOICES);
  const [phase, setPhase] = createSignal<Phase>({ kind: "choose" });
  let controller: AbortController | null = null;
  let sink: ExportSink | null = null;

  const account = (): { id: string; username: string } | null => {
    const s = auth.state();
    return s.kind === "session" ? { id: s.account.accountId, username: s.account.username } : null;
  };
  const ownKey = (): string | null => ownPersonKeyB64(chats.identity());
  const nameOfKey = (k: string | null): string =>
    k === null ? t("chat.members.unnamed") : memberNameOf(profiles.resolve(k), "an export author");
  const ownName = (): string => {
    const own = profiles.ownProfile().displayName;
    if (own !== null && own.trim().length > 0) return own;
    const u = account()?.username ?? "";
    return u.length > 0 ? `@${u}` : t("settings.me.guest");
  };

  function titleOf(g: ActiveGroup, kind: "chat" | "group", accepted: readonly AcceptedContact[]): string {
    const own = ownKey();
    const members = personKeysOf(g.group);
    return conversationTitle({
      kind,
      memberKeysB64: members,
      ownKeyB64: own,
      fallbackLabel: g.label,
      sharedName: groupNames.nameOf(g.groupIdB64),
      contactNameById: accepted.find((c) => c.groupIdB64 === g.groupIdB64)?.displayName,
      contactNameByMember: peerContactByMemberPubkeys(members, own, [...accepted])?.displayName,
      nameOf: (k) => memberNameOf(profiles.resolve(k), "an export title"),
      groupTitle,
    });
  }

  /** What this device holds, read once when the page opens. */
  // Read again when the conversations or channels this device holds arrive
  // (the page may open before they are loaded).
  const sourceKey = (): { acct: { id: string; username: string }; n: number; ch: number; ready: boolean } | null => {
    const acct = account();
    if (acct === null) return null;
    return { acct, n: lineage.conversations().length, ch: channelsState.channels().length, ready: sync.ready() };
  };
  const [sources] = createResource(sourceKey, async ({ acct }): Promise<ExportSources | null> => {
    const deviceKey = await getDeviceKey(acct.id);
    if (deviceKey === null) return null;
    const log = await loadMessageLog(acct.id, deviceKey);
    const posts = await loadChannelPostLog(acct.id, deviceKey).catch(() => null);
    const accepted = loadAccepted();
    const conversations: ExportConversationSource[] = [];
    /** Every group hex a conversation above took its messages from. */
    const inConversations = new Set<string>();
    for (const c of lineage.conversations()) {
      const kind = conversationKindOf(c.head.group);
      const title = titleOf(c.head, kind, accepted);
      // One conversation, however many segments this device keeps it in
      // (the lineage the chat list draws one row from): one entry, the
      // segments' messages merged, named by its current group.
      const segments = [...c.history, c.head];
      const messages = mergeSegmentMessages(
        segments.map((seg) => {
          const hex = bytesToHex(seg.group.groupId);
          inConversations.add(hex);
          return { messages: log?.groups[hex]?.messages ?? [] };
        }),
      );
      const calls: { id: string; startedAtMs: number; line: string }[] = [];
      for (const seg of segments) {
        for (const call of callLog.of(seg.groupIdB64)) {
          calls.push({ id: `call-${call.id}`, startedAtMs: call.startedAtMs, line: callRowLabel(call) });
        }
      }
      conversations.push({
        id: bytesToHex(c.head.group.groupId),
        kind: kind === "chat" ? "one_to_one" : "group",
        title,
        messages,
        calls,
      });
    }
    // A message log whose group this device no longer holds (it left, or the
    // group's state is gone): its rows are still this device's, so they get
    // an entry of their own, named generically.
    for (const [hex, slot] of Object.entries(log?.groups ?? {})) {
      if (inConversations.has(hex) || slot.messages.length === 0) continue;
      conversations.push({
        id: hex,
        kind: "group",
        title: t("chat.group.fallback_name"),
        messages: [...slot.messages],
        calls: [],
      });
    }
    const meta = channelsState.metaByChannel();
    for (const ch of channelsState.channels()) {
      const title = channelTitle(meta.get(ch.id)?.name, ch.localName, ch.localHandle);
      const slot = posts?.channels[ch.id];
      const messages: PersistedMessage[] = (slot?.posts ?? []).map((p) => ({
        messageId: String(p.cursor),
        direction: "incoming",
        text: p.text,
        attachments: (p.media ?? []).flatMap((m) => (m.ref === undefined ? [] : [m.ref])),
        createdAt: new Date(p.serverTsMs).toISOString(),
        authorKeyB64: null,
      }));
      conversations.push({ id: ch.id, kind: "channel", title, messages, calls: [] });
    }

    const contacts: ExportContactJson[] = accepted.map((c) => {
      const resolved = profiles.resolve(c.signaturePubkeyB64);
      return {
        name: c.displayName.trim().length > 0 ? c.displayName : resolved.name,
        username: resolved.username === null ? null : resolved.username.replace(/^@/, ""),
        account_key: c.signaturePubkeyB64,
      };
    });

    const vis = visibilitySetting();
    const view = vis === null ? null : viewOf(vis);
    const settings: ExportSettingsJson = {
      folders: sync.folders().map((f) => ({
        name: f.name,
        conversations: f.included.map((r) => bytesToHex(r.id)),
        pinned: f.pinned.map((r) => bytesToHex(r.id)),
      })),
      ...flagLists(sync.flags()),
      blocked: sync.blockedAccounts().map((b) => ({
        account_key: b.keyB64,
        blocked_at: new Date(b.blockedAtMs).toISOString(),
      })),
      who_can_find_me: view === null ? null : { mode: view.mode, contacts_of_contacts: view.contactsOfContacts },
    };

    const avatar = profiles.ownProfile().avatar;
    const storage = new StorageClient();
    /** One encrypted blob: its plaintext, or gone when the storage service
     *  no longer holds it (the chat view's read, with the read pass). */
    const openBlob = async (blobId: Uint8Array, key: Uint8Array, nonce: Uint8Array): Promise<Uint8Array | "gone"> => {
      const wasm = await loadWasm();
      const ct = await storage.getBlob(blobId);
      if (ct === null) return "gone";
      return wasm.decryptAttachment(ct, key, nonce);
    };
    const download = async (a: PersistedAttachment): Promise<Uint8Array | "gone"> => {
      const { ref } = attachmentRefFromPersisted(a);
      return openBlob(ref.blobId, ref.key, ref.nonce);
    };
    return {
      // A development build names no version.
      appVersion: appVersion() ?? "development",
      accountDetails: async () => {
        const c = client();
        if (c === null) throw new Error("no session");
        return c.exportAccount();
      },
      profile: {
        displayName: profiles.ownProfile().displayName,
        username: acct.username.length > 0 ? acct.username : null,
        photo:
          avatar === null
            ? null
            : async () => {
                const held = avatarCacheBytes(avatar.still.blobIdB64);
                if (held !== null) return held;
                // The photo's references are standard base64 (`avatar-model.ts`).
                const got = await openBlob(
                  base64Decode(avatar.still.blobIdB64),
                  base64Decode(avatar.still.keyB64),
                  base64Decode(avatar.still.nonceB64),
                ).catch(() => "gone" as const);
                return got === "gone" ? null : got;
              },
      },
      contacts,
      settings,
      conversations,
      nameOf: nameOfKey,
      ownName: ownName(),
      membershipLine: (m) => {
        const change = membershipFromPersisted(m.membership);
        if (change === undefined) return null;
        const lines = membershipSentences(
          change,
          (key, name) => t(key, { name }),
          (k) => realNameOf(profiles.resolve(k)),
        );
        return lines.length > 0 ? lines.join(" ") : null;
      },
      download,
    };
  });

  const [wasm] = createResource(() => loadWasm());
  const sizes = createMemo(() => {
    const s = sources();
    if (s === undefined || s === null) return null;
    const avatar = profiles.ownProfile().avatar;
    return estimateSizes(s, avatar === null ? 0 : avatar.still.size, wasm() ?? undefined);
  });
  const total = (): number | null => {
    const z = sizes();
    if (z === null) return null;
    const c = choices();
    return EXPORT_PARTS.reduce((n, p) => n + (c[p] && (p !== "media" || c.chats) ? z[p] : 0), 0);
  };

  function toggle(p: ExportPart): void {
    setChoices({ ...choices(), [p]: !choices()[p] });
  }

  async function start(): Promise<void> {
    const s = sources();
    const acct = account();
    if (s === undefined || s === null || acct === null || !anyChosen(choices())) return;
    const now = new Date();
    const name = exportFileName(acct.username, now);
    let opened: ExportSink | null;
    const withMedia = choices().media && choices().chats;
    try {
      opened = await openExportSink(name, withMedia);
    } catch (err) {
      setPhase(err instanceof ExportTooLargeForBrowser ? { kind: "error", tooLarge: true } : { kind: "error" });
      return;
    }
    if (opened === null) return;
    sink = opened;
    controller = new AbortController();
    setPhase({ kind: "running", progress: { step: "preparing" } });
    try {
      const core = await loadWasm();
      const bytes = await runExport({
        core,
        sources: s,
        // Files are the attachments of the chats: none without them.
        choices: { ...choices(), media: choices().media && choices().chats },
        sink: opened,
        signal: controller.signal,
        now,
        onProgress: (progress) => setPhase({ kind: "running", progress }),
      });
      await opened.close();
      setPhase({ kind: "done", name, bytes });
    } catch (err) {
      await opened.abort();
      if (err instanceof ExportCancelled) {
        setPhase({ kind: "choose" });
      } else {
        console.warn("[export] failed", err instanceof Error ? err.name : "unknown");
        setPhase({ kind: "error" });
      }
    } finally {
      sink = null;
      controller = null;
    }
  }

  function cancel(): void {
    controller?.abort();
  }
  onCleanup(() => {
    controller?.abort();
    void sink?.abort();
  });

  useBeforeLeave((e) => {
    if (e.defaultPrevented || phase().kind !== "running") return;
    e.preventDefault();
    void (async () => {
      const stop = await requestConfirm({
        title: t("export.leave.title"),
        body: null,
        confirmLabel: t("export.leave.stop"),
        cancelLabel: t("export.leave.keep"),
        tone: "danger",
      });
      if (!stop) return;
      cancel();
      e.retry(true);
    })();
  });

  const progressText = (p: ExportProgress): string => {
    if (p.step === "preparing") return t("export.progress.preparing");
    if (p.step === "chats") return t("export.progress.chats", { done: Math.min(p.done + 1, p.total), total: p.total });
    return t("export.progress.files", { done: Math.min(p.done + 1, p.total), total: p.total });
  };
  const progressValue = (p: ExportProgress): number | undefined =>
    p.step === "preparing" || p.total === 0 ? undefined : Math.max(p.done / p.total, 0.0001);

  return (
    <>
      <div class="lk-page-head">
        <h1>{t("export.title")}</h1>
        <p>{t("export.lede")}</p>
      </div>
      <Switch>
        <Match when={phase().kind === "choose"}>
          <section class="lk-card lk-export-parts">
            <For each={EXPORT_PARTS}>
              {(p) => (
                <label class="lk-card-row lk-export-part">
                  <input
                    type="checkbox"
                    checked={choices()[p]}
                    disabled={p === "media" && !choices().chats}
                    onChange={() => toggle(p)}
                  />
                  <span class="lk-card-row-body">
                    <span class="lk-card-row-title">{t(PART_KEYS[p])}</span>
                    <span class="lk-card-row-sub">{t(`${PART_KEYS[p]}.sub`)}</span>
                  </span>
                  <span class="lk-export-size">
                    <Show when={sizes()} fallback={<Spinner size={16} />}>
                      {(z) => t("export.size_about", { size: formatAttachmentSize(z()[p]) })}
                    </Show>
                  </span>
                </label>
              )}
            </For>
          </section>
          <p class="lk-card-note">{t("export.always_server")}</p>
          <button
            type="button"
            class="primary lk-export-button"
            disabled={!anyChosen(choices()) || sources() === undefined || sources() === null}
            onClick={() => void start()}
          >
            {total() === null
              ? t("export.button")
              : t("export.button_total", { size: formatAttachmentSize(total() ?? 0) })}
          </button>
        </Match>
        <Match when={phase().kind === "running" ? (phase() as Extract<Phase, { kind: "running" }>) : null}>
          {(running) => (
            <section class="lk-card lk-export-progress" aria-live="polite">
              {/* No value while the step is unknown: an indeterminate bar. */}
              <Show
                when={progressValue(running().progress)}
                keyed
                fallback={<progress max={1} aria-label={progressText(running().progress)} />}
              >
                {(v) => <progress max={1} value={v} aria-label={progressText(running().progress)} />}
              </Show>
              <p>{progressText(running().progress)}</p>
              <div class="lk-actions">
                <button type="button" onClick={cancel}>
                  {t("common.cancel")}
                </button>
              </div>
            </section>
          )}
        </Match>
        <Match when={phase().kind === "done" ? (phase() as Extract<Phase, { kind: "done" }>) : null}>
          {(done) => (
            <section class="lk-card lk-export-result" role="status">
              <span class="lk-card-row-icon">
                <Icon name="checkmark" size={20} />
              </span>
              <h2>{t("export.done.title")}</h2>
              <p>{t("export.done.file", { name: done().name, size: formatAttachmentSize(done().bytes) })}</p>
              <div class="lk-actions">
                <button type="button" class="primary" onClick={() => setPhase({ kind: "choose" })}>
                  {t("common.done")}
                </button>
              </div>
            </section>
          )}
        </Match>
        <Match when={phase().kind === "error"}>
          <section class="lk-card lk-export-result" role="alert">
            <h2>{t("export.error.title")}</h2>
            {/* A browser that can only hold the archive in memory and an
                export with files: trying again changes nothing, so the
                person goes back to the choices. */}
            <Show
              when={(phase() as Extract<Phase, { kind: "error" }>).tooLarge === true}
              fallback={
                <>
                  <p>{t("export.error.body")}</p>
                  <div class="lk-actions">
                    <button type="button" class="primary" onClick={() => void start()}>
                      {t("common.retry")}
                    </button>
                  </div>
                </>
              }
            >
              <p>{t("export.error.browser_too_large")}</p>
              <div class="lk-actions">
                <button type="button" class="primary" onClick={() => setPhase({ kind: "choose" })}>
                  {t("common.back")}
                </button>
              </div>
            </Show>
          </section>
        </Match>
      </Switch>
    </>
  );
}

