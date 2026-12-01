// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * What a call invitation card shows after its call (`docs/ux/call-links.md`
 * section 3.1, ADR-0032 amendment 2026-12-01).
 *
 * Three states from two times the device already holds: the card message's
 * DS time and the DS time of the earliest `call ended` message for the same
 * link in the same chat (`chat/call-ended-store.ts`). The decision is the
 * core's (`lakko_ui_rules::call_link_card`), passed in as `rule` so the three
 * clients cannot disagree and this module stays testable without wasm.
 *
 * Also the two other pieces of the device that ends a link call: whether its
 * leaving tells the chats (`postsCallEnded`), and which chats hold a card of
 * the call's link (`chatsWithCallCard`).
 */
import { CallLinkCard } from "../../wasm/lakko_ffi_wasm";

import { callInviteOf } from "./call-invite-link";

/** What the card draws. `endedAt` is the earliest `call ended` message's
 *  DS time, already formatted for the second line. */
export type CallLinkCardView =
  | { readonly state: "live" }
  | { readonly state: "ended"; readonly endedAt: string }
  | { readonly state: "expired" };

/** The core's rule, `callLinkCard(cardSentAtMs, earliestEndAtMs, nowMs)`. */
export type CallLinkCardRule = (
  cardSentAtMs: number,
  earliestEndAtMs: number | undefined,
  nowMs: number,
) => CallLinkCard;

function millis(iso: string | undefined): number | null {
  if (iso === undefined) return null;
  const t = Date.parse(iso);
  return Number.isNaN(t) ? null : t;
}

/**
 * When the call ended, as the card and the standalone row print it: the time
 * alone when it is today in local time, else a short date and the time
 * ("28 Nov, 14:32"), with the year once it differs from this year. "" for an
 * unparseable stamp.
 */
export function callEndedTime(iso: string, now: Date = new Date(), locale?: string): string {
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return "";
  const sameDay =
    d.getFullYear() === now.getFullYear() && d.getMonth() === now.getMonth() && d.getDate() === now.getDate();
  if (sameDay) {
    return new Intl.DateTimeFormat(locale, { hour: "2-digit", minute: "2-digit" }).format(d);
  }
  return new Intl.DateTimeFormat(locale, {
    day: "numeric",
    month: "short",
    ...(d.getFullYear() === now.getFullYear() ? {} : { year: "numeric" }),
    hour: "2-digit",
    minute: "2-digit",
  }).format(d);
}

/**
 * The card's state. `cardCreatedAt` is the card message's DS time; an own
 * message the DS has not acknowledged yet has none and counts as sent now.
 * `endedAt` is the earliest `call ended` message's DS time for this link in
 * this chat, or `undefined`. A `rule` that throws leaves the card live: the
 * link page still tells the truth when Join is pressed.
 */
export function callLinkCardView(input: {
  readonly cardCreatedAt: string | undefined;
  readonly endedAt: string | undefined;
  readonly nowMs: number;
  readonly rule: CallLinkCardRule;
  readonly locale?: string;
}): CallLinkCardView {
  const sent = millis(input.cardCreatedAt) ?? input.nowMs;
  const end = millis(input.endedAt) ?? undefined;
  let state: CallLinkCard;
  try {
    state = input.rule(Math.max(0, sent), end === undefined ? undefined : Math.max(0, end), input.nowMs);
  } catch {
    return { state: "live" };
  }
  if (state === CallLinkCard.Ended && input.endedAt !== undefined) {
    return {
      state: "ended",
      endedAt: callEndedTime(input.endedAt, new Date(input.nowMs), input.locale),
    };
  }
  if (state === CallLinkCard.Expired) return { state: "expired" };
  return { state: "live" };
}

/**
 * Whether this device's leaving a link call tells the chats that the call
 * ended (section 3.1, "Who tells the chat"): the starter's `End call for
 * everyone` always does; a leave does only when this device was in the call
 * and nobody else is in it as this device sees the room. A call that ended
 * on its own (the connection dropped) tells nobody.
 */
export function postsCallEnded(input: {
  /** This device got past the join step of this call. */
  readonly wasLive: boolean;
  readonly how: "left" | "ended-for-everyone";
  /** Other people in the room as this device sees it when it leaves. */
  readonly othersInRoom: number;
}): boolean {
  if (!input.wasLive) return false;
  if (input.how === "ended-for-everyone") return true;
  return input.othersInRoom === 0;
}

/** One stored message, as much of it as the scan reads. */
export interface ScannedMessage {
  readonly text: string;
}

/**
 * The chats (by key) whose held messages include a call invitation card of
 * one of `slugs`. A chat is listed once whatever the number of cards.
 */
export function chatsWithCallCard(
  chats: Readonly<Record<string, { readonly messages: readonly ScannedMessage[] }>>,
  slugs: ReadonlySet<string>,
  ownOrigin: string,
): string[] {
  if (slugs.size === 0) return [];
  const out: string[] = [];
  for (const [key, chat] of Object.entries(chats)) {
    if (chat.messages.some((m) => {
      const invite = callInviteOf(m.text, ownOrigin);
      return invite !== null && slugs.has(invite.slug);
    })) {
      out.push(key);
    }
  }
  return out;
}

/** The slugs of the cards a chat shows, for the standalone-row rule. */
export function cardSlugsOf(texts: Iterable<string>, ownOrigin: string): Set<string> {
  const out = new Set<string>();
  for (const text of texts) {
    const invite = callInviteOf(text, ownOrigin);
    if (invite !== null) out.add(invite.slug);
  }
  return out;
}
