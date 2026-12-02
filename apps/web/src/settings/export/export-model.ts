// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * Export my data (`docs/ux/settings.md` section 9): what each file of the
 * archive holds, built from what this device keeps. Pure: no store, no wasm,
 * no network, so the field names and the rules (a deleted message is left
 * out, a file the server deleted is listed as gone) are tested directly.
 *
 * The JSON field names are the same on web, iOS and Android, and are what
 * `lakko-export`'s `render_chat_html` parses.
 */

import { historyRowId } from "../../chat/lineage";
import type { PersistedAttachment, PersistedMessage } from "../../chat/message-log-store";

/** The parts a person can tick (section 9.1), in the screen's order. */
export interface ExportChoices {
  readonly profile: boolean;
  readonly contacts: boolean;
  readonly chats: boolean;
  readonly media: boolean;
  readonly settings: boolean;
}

export const DEFAULT_EXPORT_CHOICES: ExportChoices = {
  profile: true,
  contacts: true,
  chats: true,
  media: false,
  settings: true,
};

export const EXPORT_PARTS = ["profile", "contacts", "chats", "media", "settings"] as const;
export type ExportPart = (typeof EXPORT_PARTS)[number];

/** Whether anything is ticked (the Export button is disabled otherwise). */
export function anyChosen(c: ExportChoices): boolean {
  return EXPORT_PARTS.some((p) => c[p]);
}

/** `yyyy-mm-dd` of `date` in UTC. */
export function exportDate(date: Date): string {
  return date.toISOString().slice(0, 10);
}

/**
 * The suggested file name, `lakko-export-<username>-<yyyy-mm-dd>.zip`,
 * ASCII only. A username is `[a-z0-9_]` already; anything else is dropped,
 * and an account with no username gets `lakko-export-<yyyy-mm-dd>.zip`.
 */
export function exportFileName(username: string, date: Date): string {
  const user = username.toLowerCase().replace(/[^a-z0-9_]/g, "");
  return user.length > 0 ? `lakko-export-${user}-${exportDate(date)}.zip` : `lakko-export-${exportDate(date)}.zip`;
}

/** One attachment as the conversation JSON lists it. */
export interface ExportAttachment {
  readonly file?: string;
  readonly mime: string;
  readonly size: number;
  readonly gone?: true;
}

/** One message as the conversation JSON lists it. */
export interface ExportMessage {
  readonly id: string;
  readonly sent_at: string;
  readonly author: string;
  readonly author_is_me: boolean;
  readonly text: string;
  readonly reply_to?: string;
  readonly forwarded_from?: string;
  readonly edited: boolean;
  readonly reactions: Readonly<Record<string, number>>;
  readonly attachments: readonly ExportAttachment[];
  /** Set on a service row (a join, a call), shown as its `line`. */
  readonly kind?: string;
  readonly line?: string;
}

export type ExportConversationKind = "one_to_one" | "group" | "channel";

/** One conversation file (`chats/<n>-<title>.json`). */
export interface ExportConversation {
  readonly title: string;
  readonly kind: ExportConversationKind;
  readonly messages: readonly ExportMessage[];
}

/** What becomes of one attachment: its file name in `media/<n>/`, gone, or
 *  neither (photos, videos and files not ticked). */
export type AttachmentOutcome = { readonly file: string } | { readonly gone: true } | null;

/** A size as stored (a decimal string), or 0. */
export function sizeOf(a: Pick<PersistedAttachment, "sizeStr">): number {
  const n = Number(a.sizeStr);
  return Number.isFinite(n) && n >= 0 ? n : 0;
}

/** `createdAt` as ISO 8601 UTC, or the raw value when it does not parse. */
export function isoUtc(createdAt: string): string {
  const ms = Date.parse(createdAt);
  return Number.isFinite(ms) ? new Date(ms).toISOString() : createdAt;
}

/** The context a message needs to be written. */
export interface MessageContext {
  /** The author's name for a person key (standard base64), `null` when
   *  unknown. */
  readonly nameOf: (personKeyB64: string | null) => string;
  /** This device's own name. */
  readonly ownName: string;
  /** What became of the `index`-th attachment of the message. */
  readonly attachment: (message: PersistedMessage, index: number) => AttachmentOutcome;
  /** The lines of a membership row (`{name} joined`), empty when it names
   *  nobody. */
  readonly membershipLine: (message: PersistedMessage) => string | null;
}

/** The reactions of a message as emoji to count. */
export function reactionCounts(m: PersistedMessage): Record<string, number> {
  const out: Record<string, number> = {};
  for (const r of m.reactions ?? []) out[r.emoji] = (out[r.emoji] ?? 0) + 1;
  return out;
}

/** One stored message as the export writes it, or `null` when it is left
 *  out: a deleted message, and a system row that has nothing to say. */
export function exportMessageOf(m: PersistedMessage, ctx: MessageContext): ExportMessage | null {
  if (m.deleted === true) return null;
  const base = {
    id: m.messageId,
    sent_at: isoUtc(m.createdAt),
    edited: m.edited === true,
    reactions: reactionCounts(m),
  };
  if (m.direction === "system") {
    const line = ctx.membershipLine(m) ?? (m.text.trim().length > 0 ? m.text : null);
    if (line === null) return null;
    return {
      ...base,
      author: "",
      author_is_me: false,
      text: "",
      attachments: [],
      kind: m.membership !== undefined ? "membership" : "system",
      line,
    };
  }
  const mine = m.direction === "outgoing";
  const attachments = m.attachments.map((a, i): ExportAttachment => {
    const outcome = ctx.attachment(m, i);
    const mime = a.mime ?? "application/octet-stream";
    const size = sizeOf(a);
    if (outcome === null) return { mime, size };
    if ("gone" in outcome) return { mime, size, gone: true };
    return { file: outcome.file, mime, size };
  });
  return {
    ...base,
    author: mine ? ctx.ownName : ctx.nameOf(m.authorKeyB64 ?? null),
    author_is_me: mine,
    text: m.text,
    ...(m.reply !== undefined ? { reply_to: m.reply.target } : {}),
    ...(m.forward?.author !== undefined ? { forwarded_from: m.forward.author } : {}),
    attachments,
  };
}

/** A call row of the call log, as a service message. */
export function exportCallMessage(id: string, startedAtMs: number, line: string): ExportMessage {
  return {
    id,
    sent_at: new Date(startedAtMs).toISOString(),
    author: "",
    author_is_me: false,
    text: "",
    edited: false,
    reactions: {},
    attachments: [],
    kind: "call",
    line,
  };
}

/** Messages in the order they were sent (stable for equal times). */
export function inSentOrder(messages: readonly ExportMessage[]): ExportMessage[] {
  return messages
    .map((m, i) => ({ m, i, t: Date.parse(m.sent_at) }))
    .sort((a, b) => (Number.isFinite(a.t) && Number.isFinite(b.t) && a.t !== b.t ? a.t - b.t : a.i - b.i))
    .map((x) => x.m);
}

/** One entry of `chats/index.json` (`{ "chats": [...] }`). `id` is the
 *  conversation id (or channel id) in hex; `json` and `html` are paths from
 *  the archive's root. */
export interface ExportIndexEntry {
  readonly n: number;
  readonly id: string;
  readonly kind: ExportConversationKind;
  readonly title: string;
  readonly json: string;
  readonly html: string;
}

/** `profile.json`. */
export interface ExportProfileJson {
  readonly name: string;
  readonly username: string | null;
  readonly photo: "profile/photo.jpg" | null;
}

/** One entry of `contacts.json` (`{ "contacts": [...] }`). */
export interface ExportContactJson {
  readonly name: string;
  readonly username: string | null;
  readonly account_key: string;
}

/** `settings.json`. Conversation ids are hex. */
export interface ExportSettingsJson {
  readonly folders: readonly {
    readonly name: string;
    readonly conversations: readonly string[];
    readonly pinned: readonly string[];
  }[];
  readonly pinned: readonly string[];
  readonly muted: readonly string[];
  readonly archived: readonly string[];
  readonly blocked: readonly { readonly account_key: string; readonly blocked_at: string }[];
  readonly who_can_find_me: { readonly mode: "nobody" | "some" | "everyone"; readonly contacts_of_contacts: boolean } | null;
}

/** The flags of each conversation (hex id) as the three id lists. */
export function flagLists(
  flags: Readonly<Record<string, { readonly pinned: boolean; readonly muted: boolean; readonly archived: boolean }>>,
): Pick<ExportSettingsJson, "pinned" | "muted" | "archived"> {
  const ids = Object.keys(flags).sort();
  return {
    pinned: ids.filter((id) => flags[id]?.pinned === true),
    muted: ids.filter((id) => flags[id]?.muted === true),
    archived: ids.filter((id) => flags[id]?.archived === true),
  };
}

/**
 * A unique file name within one `media/<n>/` folder for attachment `k`
 * (0-based) of a message: `<k+1>-<safe name>`, the name made safe by
 * `safe`, or `file` plus an extension from the MIME type when the
 * attachment had none.
 */
export function mediaFileName(
  k: number,
  name: string | null,
  mime: string | null,
  safe: (title: string) => string,
): string {
  const trimmed = (name ?? "").trim();
  const stem = trimmed.length > 0 ? safe(trimmed) : `file${extensionOf(mime)}`;
  return `${k + 1}-${stem}`;
}

const EXTENSIONS: Readonly<Record<string, string>> = {
  "image/jpeg": ".jpg",
  "image/png": ".png",
  "image/gif": ".gif",
  "image/webp": ".webp",
  "video/mp4": ".mp4",
  "audio/mp4": ".m4a",
  "audio/mpeg": ".mp3",
  "application/pdf": ".pdf",
};

function extensionOf(mime: string | null): string {
  if (mime === null) return "";
  return EXTENSIONS[mime.split(";")[0]?.trim().toLowerCase() ?? ""] ?? "";
}

/** One segment of a conversation (ADR-0073 successor groups): the messages
 *  this device holds in it. */
export interface ConversationSegment {
  readonly messages: readonly PersistedMessage[];
}

/**
 * The messages of a conversation kept in several segments, as ONE list
 * (`docs/ux/settings.md` 9.3, the same rule on iOS and Android).
 * `segments` run oldest first, the head last. A message of an older segment
 * takes the on-screen history id of `lineage.ts` (`historyRowId`, negative,
 * unique per segment and message), and so does a reply inside it; the head
 * keeps its own ids. The list is in segment order, so {@link inSentOrder}
 * (stable) puts the older segment first on a time tie.
 */
export function mergeSegmentMessages(segments: readonly ConversationSegment[]): PersistedMessage[] {
  const out: PersistedMessage[] = [];
  segments.forEach((seg, i) => {
    const distance = segments.length - 1 - i;
    for (const m of seg.messages) {
      if (distance === 0) {
        out.push(m);
        continue;
      }
      const shift = (id: string): string => {
        const n = Number(id);
        return Number.isSafeInteger(n) && n > 0 ? String(historyRowId(n, distance)) : id;
      };
      out.push({
        ...m,
        messageId: shift(m.messageId),
        ...(m.reply !== undefined ? { reply: { ...m.reply, target: shift(m.reply.target) } } : {}),
      });
    }
  });
  return out;
}
