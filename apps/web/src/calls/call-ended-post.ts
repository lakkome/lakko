// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * The device that ends a link call tells the chats (`docs/ux/call-links.md`
 * section 3.1, "Who tells the chat"; ADR-0032 amendment 2026-12-01).
 *
 * When this device leaves a link call last, or its starter ends it for
 * everyone (`postsCallEnded` in `call-link-card.ts` decides), one `call
 * ended` message goes into every chat this device holds in which a message
 * is a card of this call's link, and nowhere else. The message carries the
 * link's short id, never its secret. The device files its own message in
 * `chat/call-ended-store.ts` at once, since its own echo never comes back.
 *
 * At most one message per (call, chat, link) from this device in a session;
 * a second leave of the same call, or a leave after `End call for everyone`,
 * sends nothing more. A failure to send into one chat is logged and the
 * other chats still get theirs; nobody is told, since the card then falls
 * back to the link's lifetime.
 */
import { chatsWithCallCard, type ScannedMessage } from "./call-link-card";

/** One conversation this device holds, as the poster needs it. */
export interface PostTarget<G> {
  readonly groupIdB64: string;
  /** Lowercase hex of the group id: the message log's key. */
  readonly groupIdHex: string;
  readonly group: G;
}

export interface CallEndedPostDeps<G> {
  /** Lowercase hex of the call id, for the once-only bookkeeping. */
  readonly callIdHex: string;
  /** The link ids (8-character ledger ids) this device knows the call by:
   *  the link it joined through, the link it minted. */
  readonly slugs: ReadonlySet<string>;
  /** This deployment's origin: only its links are cards. */
  readonly origin: string;
  /** The conversations this device holds. */
  readonly targets: () => readonly PostTarget<G>[];
  /** The held messages per conversation, keyed by group id hex. */
  readonly loadMessages: () => Promise<Readonly<Record<string, { readonly messages: readonly ScannedMessage[] }>>>;
  /** `composeCallEndedEnvelope(slug)`; throws on a malformed id. */
  readonly compose: (slug: string) => Uint8Array;
  /** Send into one conversation; resolves with the DS row it became. */
  readonly publish: (group: G, bytes: Uint8Array) => Promise<{ messageId: number; createdAt: string }>;
  /** File this device's own message (`recordCallEnd`). */
  readonly record: (groupIdB64: string, slug: string, end: { messageId: number; createdAt: string }) => Promise<void>;
  /** The once-only set; the module's own by default. */
  readonly sent?: Set<string>;
}

const sentThisSession = new Set<string>();

/** Tests only: forget what this session sent. */
export function resetCallEndedPostsForTest(): void {
  sentThisSession.clear();
}

/**
 * Send the `call ended` messages. Resolves with how many were sent. Never
 * throws.
 */
export async function postCallEnded<G>(deps: CallEndedPostDeps<G>): Promise<number> {
  if (deps.slugs.size === 0) return 0;
  const sent = deps.sent ?? sentThisSession;
  let held: Readonly<Record<string, { readonly messages: readonly ScannedMessage[] }>>;
  try {
    held = await deps.loadMessages();
  } catch (err) {
    console.warn("[call-ended] messages not read", err instanceof Error ? err.name : "unknown");
    return 0;
  }
  const byHex = new Map(deps.targets().map((t) => [t.groupIdHex, t]));
  let count = 0;
  for (const slug of deps.slugs) {
    for (const hex of chatsWithCallCard(held, new Set([slug]), deps.origin)) {
      const target = byHex.get(hex);
      // A chat in the log this device is no longer in gets nothing.
      if (target === undefined) continue;
      const key = `${deps.callIdHex}|${hex}|${slug}`;
      if (sent.has(key)) continue;
      sent.add(key);
      try {
        const bytes = deps.compose(slug);
        const row = await deps.publish(target.group, bytes);
        await deps.record(target.groupIdB64, slug, row);
        count += 1;
      } catch (err) {
        console.warn("[call-ended] not sent into one chat", err instanceof Error ? err.name : "unknown");
      }
    }
  }
  return count;
}
