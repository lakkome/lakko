// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * Which timeline rows draw something, decided BEFORE the layout.
 *
 * The date separators and sender runs (`timeline-layout.ts`) are computed
 * over the list the timeline walks, and a separator is drawn above the first
 * row of a day. A row that then renders nothing still counted, so a day
 * whose only rows drew nothing got a date with nothing under it (seen on
 * 2026-12-01: a group's membership rows whose people have no name on this
 * device). The rule here is the same one the bubble draws by, so the layout
 * and the renderer cannot disagree: a row is in the list only when it draws.
 *
 * Also the standalone `Call ended at` rows (`docs/ux/call-links.md` section
 * 3.1): the earliest `call ended` message of a link is drawn on its own only
 * when the chat shows no card of that link.
 *
 * Pure: no wasm, no Solid, no storage.
 */
import { insertByMessageId } from "./gap-line";
import { isCommitEvent, membershipSentences } from "./membership-rows";
import type { TimelineRow } from "./timeline-row";
import type { CallEnds } from "./call-ended-store";

/**
 * Whether `row` draws anything. `nameOf` is the name resolver the membership
 * row uses (a real name, or `null` while the person has none on this device).
 *
 * An outgoing row and an incoming message always draw. A commit row draws
 * when it names at least one person who has a name; any other system row
 * draws its sentence. A standalone `call ended` row draws (it is only in the
 * list when the view put it there). Every other incoming kind is consumed by
 * the receive loop and draws nothing.
 */
export function rowDraws(row: TimelineRow, nameOf: (personKeyB64: string) => string | null): boolean {
  if (row.kind === "outgoing") return true;
  const ev = row.event;
  switch (ev.kind) {
    case "application":
    case "callEnded":
      return true;
    case "system": {
      if (!isCommitEvent(ev)) return true;
      const change = ev.membership;
      if (change === undefined) return false;
      return membershipSentences(change, (_key, name) => name, nameOf).length > 0;
    }
    default:
      return false;
  }
}

/** The rows that draw, in order; the same array when every row draws. */
export function withDrawnRows(
  rows: readonly TimelineRow[],
  nameOf: (personKeyB64: string) => string | null,
): readonly TimelineRow[] {
  const out = rows.filter((r) => rowDraws(r, nameOf));
  return out.length === rows.length ? rows : out;
}

/** The text a row shows as written (an outgoing row's or an incoming
 *  message's), or `null` for any other row. */
export function rowText(row: TimelineRow): string | null {
  if (row.kind === "outgoing") return row.plaintext;
  return row.event.kind === "application" ? row.event.text : null;
}

function dsId(row: TimelineRow): number | undefined {
  if (row.kind === "outgoing") return row.ack === "sent" ? row.messageId : undefined;
  return row.event.messageId;
}

/**
 * `rows` with one standalone `Call ended at` row for each link of `ends`
 * whose card the rows do not show (`cardSlugs`), at the place of that
 * link's earliest `call ended` message (by DS id). The same array when there
 * is none.
 */
export function withStandaloneCallEnds(
  rows: readonly TimelineRow[],
  ends: CallEnds | undefined,
  cardSlugs: ReadonlySet<string>,
  /** Rows made on an earlier call, reused so the same row stays the same
   *  object (the timeline reconciles by identity). */
  made?: Map<string, TimelineRow>,
): readonly TimelineRow[] {
  if (ends === undefined) return rows;
  const standalone: TimelineRow[] = [];
  for (const [linkId, end] of Object.entries(ends)) {
    if (cardSlugs.has(linkId)) continue;
    const key = `${linkId}:${end.messageId}:${end.createdAt}`;
    let row = made?.get(key);
    if (row === undefined) {
      row = {
        kind: "incoming",
        event: {
          kind: "callEnded",
          messageId: end.messageId,
          linkId,
          senderKey: undefined,
          createdAt: end.createdAt,
        },
      };
      made?.set(key, row);
    }
    standalone.push(row);
  }
  if (standalone.length === 0) return rows;
  return insertByMessageId(rows, standalone, dsId);
}
