// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * Writes the export archive (`docs/ux/settings.md` section 9.3) through the
 * core's streaming ZIP writer (`ExportArchive`) into an {@link ExportSink}.
 * Every byte the writer returns and every chunk of every entry goes to the
 * sink in order; an attachment is decrypted one at a time and written in
 * chunks, so the archive is never held whole in memory.
 *
 * The data comes in through {@link ExportSources}, which the page builds
 * from this device's stores; this module knows no store.
 */

import type { ExportArchive, ExportParts } from "../../../wasm/lakko_ffi_wasm";
import type { PersistedAttachment, PersistedMessage } from "../../chat/message-log-store";
import type { ExportSink } from "./export-sink";
import {
  exportCallMessage,
  exportMessageOf,
  inSentOrder,
  mediaFileName,
  type AttachmentOutcome,
  type ExportChoices,
  type ExportConversation,
  type ExportConversationKind,
  type ExportContactJson,
  type ExportIndexEntry,
  type ExportMessage,
  type ExportProfileJson,
  type ExportSettingsJson,
  type MessageContext,
} from "./export-model";

/** The core calls the runner needs, structurally. */
export interface ExportCore {
  readonly ExportArchive: new () => ExportArchive;
  readonly ExportParts: new (p: boolean, c: boolean, ch: boolean, m: boolean, s: boolean) => ExportParts;
  exportSafeFileName(title: string, maxChars: number): string;
  exportChatEntryStem(index1based: number, title: string): string;
  exportRenderChatHtml(chatJson: string, index1based: number, mediaPresent: boolean): string;
  exportReadme(dateIso: string, appVersion: string, parts: ExportParts): string;
}

/** One conversation of the device, as the runner reads it. */
export interface ExportConversationSource {
  /** The conversation id in hex (the lineage root of a chat or group, the
   *  channel id of a channel). */
  readonly id: string;
  readonly kind: ExportConversationKind;
  readonly title: string;
  readonly messages: readonly PersistedMessage[];
  /** Call rows of the call log, already worded. */
  readonly calls: readonly { readonly id: string; readonly startedAtMs: number; readonly line: string }[];
}

export interface ExportSources {
  readonly appVersion: string;
  /** `GET /account/export`, the server's account details. */
  readonly accountDetails: () => Promise<unknown>;
  readonly profile: {
    readonly displayName: string | null;
    readonly username: string | null;
    /** The photo's plaintext, `null` when there is none or it cannot be
     *  read. */
    readonly photo: (() => Promise<Uint8Array | null>) | null;
  };
  readonly contacts: readonly ExportContactJson[];
  readonly settings: ExportSettingsJson;
  readonly conversations: readonly ExportConversationSource[];
  readonly nameOf: MessageContext["nameOf"];
  readonly ownName: string;
  readonly membershipLine: MessageContext["membershipLine"];
  /** Download and open one attachment: its plaintext, or `"gone"` when the
   *  storage service no longer holds it. Throws on any other failure. */
  readonly download: (a: PersistedAttachment) => Promise<Uint8Array | "gone">;
}

export type ExportProgress =
  | { readonly step: "preparing" }
  | { readonly step: "chats"; readonly done: number; readonly total: number }
  | { readonly step: "files"; readonly done: number; readonly total: number };

export class ExportCancelled extends Error {
  override name = "ExportCancelled";
}

/** Chunk size written per sink call (chosen). */
const CHUNK = 256 * 1024;

const json = (v: unknown): Uint8Array => new TextEncoder().encode(`${JSON.stringify(v, null, 2)}\n`);

/** The messages of a conversation as written, attachments resolved by
 *  `attachment`. */
export function conversationJson(
  source: ExportConversationSource,
  ctx: Omit<MessageContext, "attachment">,
  attachment: MessageContext["attachment"],
): ExportConversation {
  const messages: ExportMessage[] = [];
  for (const m of source.messages) {
    const out = exportMessageOf(m, { ...ctx, attachment });
    if (out !== null) messages.push(out);
  }
  for (const c of source.calls) messages.push(exportCallMessage(c.id, c.startedAtMs, c.line));
  return { title: source.title, kind: source.kind, messages: inSentOrder(messages) };
}

/** Size estimates per part, in bytes (section 9.1), made on this device. */
export function estimateSizes(
  sources: Pick<ExportSources, "contacts" | "settings" | "conversations" | "profile" | "nameOf" | "ownName" | "membershipLine">,
  photoSize: number,
  /** The core's HTML renderer, when loaded: the page is measured, else it
   *  is taken as the JSON's size. */
  core?: Pick<ExportCore, "exportRenderChatHtml">,
): Readonly<Record<"profile" | "contacts" | "chats" | "media" | "settings", number>> {
  let chats = 0;
  let media = 0;
  sources.conversations.forEach((c, i) => {
    const text = JSON.stringify(conversationJson(c, sources, () => null), null, 2);
    let html = text.length;
    if (core !== undefined) {
      try {
        html = core.exportRenderChatHtml(text, i + 1, false).length;
      } catch {
        /* refused (too large): the JSON's size stands in */
      }
    }
    chats += text.length + html;
    for (const m of c.messages) {
      if (m.deleted === true) continue;
      for (const a of m.attachments) media += Number(a.sizeStr) || 0;
    }
  });
  return {
    profile: JSON.stringify({ name: sources.profile.displayName, username: sources.profile.username }).length + photoSize,
    contacts: JSON.stringify({ contacts: sources.contacts }).length,
    chats,
    media,
    settings: JSON.stringify(sources.settings).length,
  };
}

/** Run the export. Resolves with the archive's size in bytes. Throws
 *  {@link ExportCancelled} when `signal` fires; the caller aborts the sink. */
export async function runExport(input: {
  readonly core: ExportCore;
  readonly sources: ExportSources;
  readonly choices: ExportChoices;
  readonly sink: ExportSink;
  readonly signal: AbortSignal;
  readonly now: Date;
  readonly onProgress: (p: ExportProgress) => void;
}): Promise<number> {
  const { core, sources, choices, sink, signal, now, onProgress } = input;
  const check = (): void => {
    if (signal.aborted) throw new ExportCancelled();
  };
  const nowMs = now.getTime();
  onProgress({ step: "preparing" });
  const archive = new core.ExportArchive();
  let written = 0;
  const put = async (bytes: Uint8Array): Promise<void> => {
    check();
    written += bytes.length;
    await sink.write(bytes);
  };
  const entry = async (path: string, data: Uint8Array): Promise<void> => {
    await put(archive.beginEntry(path, nowMs));
    for (let at = 0; at < data.length; at += CHUNK) {
      const chunk = data.subarray(at, Math.min(at + CHUNK, data.length));
      archive.update(chunk);
      await put(chunk);
    }
    await put(archive.endEntry());
  };
  try {
    const parts = new core.ExportParts(choices.profile, choices.contacts, choices.chats, choices.media, choices.settings);
    const readme = core.exportReadme(now.toISOString(), sources.appVersion, parts);
    parts.free();
    await entry("README.txt", new TextEncoder().encode(readme));
    check();
    await entry("account.json", json(await sources.accountDetails()));

    if (choices.profile) {
      const photo = sources.profile.photo === null ? null : await sources.profile.photo();
      const profile: ExportProfileJson = {
        name: sources.profile.displayName ?? "",
        username: sources.profile.username,
        photo: photo === null ? null : "profile/photo.jpg",
      };
      await entry("profile.json", json(profile));
      if (photo !== null) await entry("profile/photo.jpg", photo);
    }
    if (choices.contacts) await entry("contacts.json", json({ contacts: sources.contacts }));
    if (choices.settings) await entry("settings.json", json(sources.settings));

    if (choices.chats) {
      const convs = sources.conversations;
      const totalFiles = choices.media
        ? convs.reduce(
            (n, c) => n + c.messages.reduce((k, m) => k + (m.deleted === true ? 0 : m.attachments.length), 0),
            0,
          )
        : 0;
      let filesDone = 0;
      const index: ExportIndexEntry[] = [];
      for (let i = 0; i < convs.length; i += 1) {
        const c = convs[i]!;
        const n = i + 1;
        const outcomes = new Map<PersistedMessage, AttachmentOutcome[]>();
        let mediaPresent = false;
        if (choices.media) {
          for (const m of c.messages) {
            if (m.deleted === true || m.attachments.length === 0) continue;
            const list: AttachmentOutcome[] = [];
            for (let k = 0; k < m.attachments.length; k += 1) {
              const a = m.attachments[k]!;
              onProgress({ step: "files", done: filesDone, total: totalFiles });
              check();
              const got = await sources.download(a);
              if (got === "gone") {
                list.push({ gone: true });
              } else {
                const file = `${m.messageId}-${mediaFileName(k, a.name, a.mime, (s) => core.exportSafeFileName(s, 60))}`;
                await entry(`media/${n}/${file}`, got);
                list.push({ file });
                mediaPresent = true;
              }
              filesDone += 1;
            }
            outcomes.set(m, list);
          }
        }
        onProgress({ step: "chats", done: i, total: convs.length });
        check();
        const conv = conversationJson(c, sources, (m, k) => outcomes.get(m)?.[k] ?? null);
        const stem = core.exportChatEntryStem(n, c.title);
        const text = JSON.stringify(conv, null, 2);
        await entry(`chats/${stem}.json`, new TextEncoder().encode(`${text}\n`));
        await entry(`chats/${stem}.html`, new TextEncoder().encode(core.exportRenderChatHtml(text, n, mediaPresent)));
        index.push({ n, id: c.id, kind: c.kind, title: c.title, json: `chats/${stem}.json`, html: `chats/${stem}.html` });
      }
      onProgress({ step: "chats", done: convs.length, total: convs.length });
      await entry("chats/index.json", json({ chats: index }));
    }
    await put(archive.finish());
    return written;
  } finally {
    archive.free();
  }
}
