// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * IndexedDB-backed encrypted store for plaintext chat
 * messages (Phase 2a3f1-web).
 *
 * Mirror of:
 *
 *   * `apps/ios/Lakko/Chat/MessageLogStore.swift`
 *   * `apps/android/.../chat/MessageLogStore.kt`
 *
 * Persists the per-account `{ groupIdHex → (cursor, messages) }`
 * map the UI currently keeps in component-local state. Before
 * this layer the timeline vanished on every page reload —
 * MLS state survived via the snapshot store but its forward-
 * secret chain keys could not re-decrypt the already-consumed
 * wire bytes.
 *
 * ## Schema
 *
 * One sealed record per CONVERSATION (`docs/ux/storage.md` section 8,
 * ADR-0064 amendment of 2026-12-03), so a change to one conversation reads
 * and writes that conversation's record only:
 *
 * ```text
 *   db   "lakko-message-log"  v2
 *   ├── store "conversations"  keyPath: ["accountId", "groupIdHex"]
 *   │     row { accountId, groupIdHex, ciphertext }  // sealed ConversationRecord
 *   ├── store "summaries"      keyPath: ["accountId", "groupIdHex"]
 *   │     row { accountId, groupIdHex, ciphertext }  // sealed chat-list summary
 *   ├── store "meta"           keyPath: "accountId"
 *   │     row { accountId, ciphertext }              // sealed held sends + outbox
 *   └── store "logs"           keyPath: "accountId"  (v1; read once, then emptied)
 *         row { accountId, ciphertext }              // the old single row
 * ```
 *
 * Every ciphertext is `[12-byte IV | AES-GCM ct+tag]` under the device key.
 * A conversation's record and its summary are written in one transaction.
 * The v1 single row (every conversation in one blob, rewritten whole on
 * every change) is converted once, on the first open of the log with this
 * code, and deleted only after the new records read back
 * ({@link convertLegacyLog}).
 *
 * The whole-log functions ({@link loadMessageLog}, {@link updateMessageLog})
 * assemble the old payload shape from the records so every reader keeps
 * working; a writer of one conversation uses {@link updateGroupInMessageLog},
 * the chat list {@link loadMessageLogSummaries}.
 *
 * The payload is [`MessageLogPayload`] (assembled). Payload
 * `version` 2 adds `PersistedMessage.authorKeyB64`; a v1 row is
 * still read (there is no migration and none is needed — the absent
 * field fails the author gate closed exactly as a reloaded row
 * always did), so the transcript survives rather than being wiped
 * for a field whose absence is already safe.
 * Wrapped under the device root key (the non-extractable
 * AES-256-GCM `CryptoKey` from 1.16c3c2) — same posture as
 * the MLS snapshot blob.
 */

import type { DeviceCipher } from "../auth/device-cipher";
import { accountStoresWritable } from "../auth/account-store-gate";
import { publishMessageLogChanged } from "./message-log-events";
import type { PersistedMembership } from "./membership-rows";
import { summarySlotOf } from "./message-log-summary";

const DB_NAME = "lakko-message-log";
const DB_VERSION = 2;
const IV_LEN = 12;

// ----- JSON payload (mirror of iOS / Android shapes) -------------

/**
 * Payload schema version this client WRITES.
 *
 * v2 adds [`PersistedMessage.authorKeyB64`]. A v1 payload is still
 * read: its rows simply carry no author identity, which fails the
 * ADR-0023 edit/delete gate closed — the same thing every reloaded
 * row did before the field existed. There is no migration and none
 * is owed; discarding the transcript would cost history to fix
 * nothing.
 *
 * v3 adds [`PersistedMessage.edited`] / [`deleted`] / [`reactions`],
 * which is what makes an edit or a delete outlive the tab. Before
 * it, the op was folded into a session-scoped overlay in `Chat.tsx`
 * and nowhere else: a reload dropped the overlay, the journal cursor
 * had long since passed the op rows, and MLS forward secrecy means
 * they can never be decrypted again — so a deleted message came back
 * and stayed back, for good. An older payload reads with all three
 * absent, which is exactly the row as it was written.
 *
 * v4 adds [`PersistedMessage.reply`] (ADR-0052). A row without it reads as
 * a plain message, which is exactly what it was.
 *
 * v5 adds [`PersistedMessage.forward`] (ADR-0052 decision 2). A row without
 * it reads as a message that was not forwarded, which is exactly what it was.
 *
 * [`PersistedMessage.unsupportedVersion`] (ADR-0061 section 6) is optional
 * without a version bump: a row without it is an ordinary message, and an
 * older build reading a row with it shows the empty text it stores.
 */
export const MESSAGE_LOG_VERSION = 5;

export interface PersistedAttachment {
  /** Base64-encoded 32-byte SHA-256 blob id. */
  readonly blobIdB64: string;
  /** Base64-encoded 32-byte CEK. */
  readonly keyB64: string;
  /** Base64-encoded 12-byte AEAD nonce. */
  readonly nonceB64: string;
  readonly mime: string | null;
  /** Stored as a string because JS can't round-trip `u64` >2^53
   *  through `JSON.parse`. Always present (no `null`); empty
   *  attachments aren't a thing. */
  readonly sizeStr: string;
  readonly name: string | null;
  /**
   * ADR-0047 media metadata, copied from the received envelope. Every field
   * is optional so a row written before they existed reads unchanged (a
   * file chip); `persisted-attachment.ts` re-checks each bound on read.
   */
  readonly kind?: string | null;
  readonly durationMs?: number | null;
  /** Base64url of at most 128 waveform bytes. */
  readonly waveformB64?: string | null;
  readonly width?: number | null;
  readonly height?: number | null;
  readonly thumb?: PersistedThumb | null;
  /** ADR-0092 section 2 — an audio file's tags. */
  readonly title?: string | null;
  readonly artist?: string | null;
  /** ADR-0047 section 6 — base64url of the micro thumbnail carried inside
   *  the message (a JPEG of at most 4096 bytes), on the first photo or video
   *  only. What the Chats row and a notification draw without a fetch. */
  readonly inlineThumbB64?: string | null;
  /**
   * UX spec §8 — "played" is LOCAL state: this device has started playing
   * the message. Never sent, never part of a history bundle. Absent means
   * unplayed.
   */
  readonly played?: boolean;
}

/** ADR-0047 — a persisted poster-frame reference. */
export interface PersistedThumb {
  readonly blobIdB64: string;
  readonly keyB64: string;
  readonly nonceB64: string;
  readonly mime: string | null;
  readonly sizeStr: string;
  readonly width: number | null;
  readonly height: number | null;
}

export interface PersistedMessage {
  /** Stable across snapshots. Stored as a string for the same
   *  reason as `sizeStr`. */
  readonly messageId: string;
  readonly direction: "outgoing" | "incoming" | "system";
  readonly text: string;
  readonly attachments: readonly PersistedAttachment[];
  readonly createdAt: string;
  /**
   * ADR-0023 — the author's IDENTITY: their Ed25519 signature public
   * key, base64, resolved from the MLS sender leaf at receipt (see
   * `author-identity.ts`). `null` when the client could not resolve
   * it, and **absent entirely on a v1 row written before this field
   * existed** — both read back as "unknown author", which fails the
   * edit/delete gate closed. That is the same posture every reloaded
   * message had before this field existed; it never misattributes.
   *
   * Persisting it is what makes edit / delete survive a reload at
   * all: the leaf could not be persisted, because a leaf stored now
   * names a different member after the next commit. A signature key
   * does not move, so there is nothing left to defer. No secret is
   * added to the blob — the key is public, and already sits in the
   * MLS snapshot store beside it.
   */
  readonly authorKeyB64?: string | null;
  /**
   * ADR-0023 — this message was edited. `text` above is the EDITED
   * text, not the original, which matches iOS and Android and means
   * a reader that knows nothing of this flag still shows the right
   * words; the flag only adds the "(edited)" marker.
   *
   * Absent on a row written before v3, which reads as `false`.
   */
  readonly edited?: boolean;
  /**
   * ADR-0082 section 5 — the DS `messageId` of the latest edit or delete op
   * applied to this message, stringified like `messageId`. What a cached
   * translation or transcript is keyed on, so an edit (even back to the
   * same words) invalidates it. Absent when no such op carried an id.
   */
  readonly lastOpId?: string;
  /**
   * ADR-0023 — this message was deleted; the bubble is the tombstone.
   *
   * Such a row carries an EMPTY `text` and no `attachments`, which
   * is a deliberate divergence from iOS and Android: they keep both.
   * Nothing renders either one once the flag is set, so keeping them
   * would write the plaintext of a message the user deleted - and
   * the content keys of its attachments - to disk permanently, in
   * exchange for nothing. The natives should follow.
   */
  readonly deleted?: boolean;
  /**
   * ADR-0023 — the folded reactions, as `(reactor, emoji)` pairs.
   * The same flat shape iOS and Android store. Sorted on write so a
   * re-persist of unchanged state produces identical bytes.
   */
  readonly reactions?: readonly PersistedReaction[];
  /**
   * ADR-0052 — this message replies to another. The snapshot is stored as
   * received / as sent and never re-derived from the target: the bubble
   * draws it the same whether or not the original is still held here.
   * Absent on a plain message and on a row written before v4.
   */
  readonly reply?: PersistedReply;
  /**
   * ADR-0052 decision 2 — this message was forwarded. The name and the origin
   * are stored as received / as sent: the name is the forwarder's label and
   * is never looked up, the origin is what a tap on the line jumps to.
   * Absent on a message that was not forwarded and on a row written before v5.
   */
  readonly forward?: PersistedForward;
  /**
   * ADR-0073 R.7 / ADR-0101 walk 2026-11-26 (D3) - this received message is
   * a RE-SEND: the sender put it again into a successor conversation after a
   * key reset, and it names where it was first sent. Kept so a copy of the
   * original that arrives later in the returned history is not shown a
   * second time. Absent on any other row.
   */
  readonly resendOf?: { readonly groupIdB64: string; readonly messageId: string };
  /**
   * ADR-0061 section 6 — the message came from a newer Lakko in a wire
   * version this build cannot read; the value is that version. `text` is
   * empty and there are no attachments; the bubble and the chat list preview
   * draw `chat.message.unsupported`, in the language current when drawn.
   */
  readonly unsupportedVersion?: number;
  /**
   * ADR-0087 section 14 — the channel invitation card the message's envelope
   * carried (standard base64), as received / as sent. The bubble and the
   * Chats row open it on this device, so a used-up, revoked or expired link
   * still reads as the invitation it was and never as the `/g/` link with
   * its secret. Optional without a version bump: a row without it is drawn
   * from its text, whose secret is never shown.
   */
  readonly channelInviteB64?: string;
  /**
   * ADR-0092 — a poll, checklist, location, contact card or article, the
   * `MessageContent` object exactly as the envelope carried it (plain JSON;
   * for an edited checklist or article, the latest replacement). Optional
   * without a version bump: a row without it is an ordinary message.
   */
  readonly content?: unknown;
  /** ADR-0092 section 3.11 — the folded state a history bundle carried for
   *  a poll or checklist (`ContentState`), as the sending device saw it. */
  readonly contentState?: unknown;
  /**
   * `docs/ux/second-device.md` section 4 — on a system (commit) row only: the
   * person keys a received batch added to and removed from a group, recorded
   * on the batch's last commit row. Names are never stored; the row resolves
   * them when drawn. Optional without a version bump: a row without it (every
   * row written before this field) is a commit row that is not drawn.
   */
  readonly membership?: PersistedMembership;
  /**
   * ADR-0099 section 1 - on an incoming row only: what a report needs of the
   * message, captured at receipt (the attestation verdict, the raw attested
   * plaintext, the sender leaf key and its device binding). Optional without
   * a version bump: a row without it is a message whose evidence is gone,
   * which a report leaves out. Never written on a deleted row.
   */
  readonly evidence?: PersistedEvidence;
}

/** ADR-0099 section 1 - the report evidence of one received message. */
export interface PersistedEvidence {
  readonly attestation: "verified" | "failed" | "absent";
  readonly plaintextB64: string;
  readonly leafKeyB64: string;
  readonly bindingB64: string | null;
}

/** ADR-0052 decision 2 — a persisted forward attribution. */
export interface PersistedForward {
  readonly author?: string;
  readonly origin?: {
    /** The origin conversation's group id, standard base64. */
    readonly groupIdB64: string;
    /** The original's DS `messageId`, stringified like `messageId` above. */
    readonly messageId: string;
  };
}

/** ADR-0052 — a persisted reply reference. */
export interface PersistedReply {
  /** The target's DS `messageId`, stringified like `messageId` above. */
  readonly target: string;
  readonly author?: string;
  readonly excerpt?: string;
}

/** ADR-0023 — one reaction, keyed on the reactor's IDENTITY. */
export interface PersistedReaction {
  /**
   * The reactor's Ed25519 signature key, base64, resolved from the
   * MLS sender leaf at receipt. Never a leaf index: OpenMLS hands a
   * vacated leaf to the next member added, so a leaf-keyed reaction
   * lets a newcomer toggle a departed member's reaction off and
   * merge their own into that member's count (C-68).
   *
   * May be the own-reaction sentinel, for a reaction this device
   * made before it could resolve its own key.
   */
  readonly reactorKeyB64: string;
  readonly emoji: string;
  /**
   * The journal position (DS message id, decimal) of the add that gave it,
   * so a later op re-folds against the same order on every device. Absent on
   * a row written before the fold (UX reactions-and-emoji section 10): read
   * as 0.
   */
  readonly at?: string;
}

export interface PersistedGroup {
  /** DS journal cursor (stringified i64). */
  readonly cursor: string;
  readonly messages: readonly PersistedMessage[];
  /**
   * The newest DS id this device's chat view has displayed (stringified). The
   * chat list counts incoming rows above it — and above the cross-device read
   * cursor, when that has arrived — as unread. Absent for a chat never opened
   * on this device, whose every incoming row is unread. See
   * `background-log.ts`.
   */
  readonly lastViewedMessageId?: string;
  /**
   * ADR-0063 section 5 - incoming messages above `lastViewedMessageId` the
   * feed kept on screen long enough to count as seen (stringified ids). Folded
   * into `lastViewedMessageId` once contiguous, so it only ever holds the
   * gaps. See `feed/feed-seen.ts`.
   */
  readonly feedSeen?: readonly string[];
  /**
   * docs/ux/second-device.md section 2, "History is not news": the highest DS
   * id that came with a pairing history bundle (stringified), the higher of
   * every bundle filed. A row at or below it is never unread on this device,
   * whatever the read positions say. Local: it moves no read position of the
   * account and sends no read receipt, and it is not `lastViewedMessageId`,
   * which says what the person saw. See `background-log.ts`.
   */
  readonly syncedThroughMessageId?: string;
}

/** Wire shape of the encrypted blob, post-decrypt + JSON-parse. */
export interface MessageLogPayload {
  readonly version: number;
  readonly groups: { readonly [groupIdHex: string]: PersistedGroup };
  /**
   * ADR-0073 R.7 case 1 — messages composed for a one-to-one whose successor
   * did not exist yet (`held-send.ts`), kept here so a reload does not lose
   * them: this is the one store that already holds message plaintext under
   * the device key. Written only through {@link setHeldInMessageLog}; every
   * other writer leaves it alone and {@link updateMessageLog} carries it
   * across their writes. Absent = none held.
   */
  readonly held?: readonly PersistedHeldSend[];
  /**
   * `docs/ux/connection-state.md` section 7.3 — the account's outbox on this
   * device: every unsent message (waiting or `Not sent`), so a reload, a
   * restart or leaving the conversation does not lose it. Written only
   * through {@link setOutboxInMessageLog} (`unsent-outbox.ts` owns the
   * shape); every other writer carries it across untouched, as `held`.
   * A media message's prepared file is NOT here: it is a record of its own
   * in `unsent-files.ts`. Absent = nothing unsent.
   */
  readonly outbox?: readonly unknown[];
}

/** One held message, as stored. Never sent anywhere in this form. */
export interface PersistedHeldSend {
  /** Hex of the conversation id (the lineage root) it was composed for. */
  readonly conversationHex: string;
  /** When it was first held, UNIX milliseconds. */
  readonly heldAtMs: number;
  readonly text: string;
  readonly attachments: readonly PersistedAttachment[];
  readonly reply?: PersistedReply;
  /** The group (standard base64) the reply's target id belongs to: the
   *  group it was composed in. */
  readonly replyGroupIdB64?: string;
  readonly forward?: PersistedForward;
  /** ADR-0092 — a held content message's `MessageContent`, verbatim; absent
   *  (rows written before the field) for an ordinary message. */
  readonly content?: unknown;
}

/**
 * What a write of the log keeps of the held list and of the outbox: the
 * writer's own, when it names one (the field present, even empty); what is on
 * disk otherwise. Pure.
 */
export function carryHeld(
  current: MessageLogPayload | null,
  next: MessageLogPayload,
): MessageLogPayload {
  return carryList(current, carryList(current, next, "held"), "outbox");
}

/** {@link carryHeld} for one of the two side lists. Pure. */
function carryList(
  current: MessageLogPayload | null,
  next: MessageLogPayload,
  field: "held" | "outbox",
): MessageLogPayload {
  if (Object.prototype.hasOwnProperty.call(next, field)) {
    const own = next[field];
    if (own !== undefined && own.length > 0) return next;
    const rest: { -readonly [K in keyof MessageLogPayload]?: MessageLogPayload[K] } = { ...next };
    delete rest[field];
    return rest as MessageLogPayload;
  }
  const kept = current?.[field];
  return kept === undefined || kept.length === 0 ? next : { ...next, [field]: kept };
}

// ----- IDB plumbing ----------------------------------------------

/**
 * Schema v1's store: ONE sealed row per account holding every conversation
 * (`keyPath: "accountId"`). Read only by the one-time conversion
 * ({@link convertLegacyLog}), which deletes the row once every conversation
 * in it reads back from {@link CONVERSATIONS}. Never written.
 */
const LEGACY_STORE = "logs";
/** One sealed {@link ConversationRecord} per `[accountId, groupIdHex]`. */
const CONVERSATIONS = "conversations";
/** One sealed summary slot per `[accountId, groupIdHex]`, written in the same
 *  transaction as the conversation (`message-log-summary.ts`). */
const SUMMARIES = "summaries";
/** One sealed {@link MetaRecord} per account: the account-wide lists. */
const META = "meta";
/** Every store a write may touch, in one transaction. */
const WRITE_STORES = [CONVERSATIONS, SUMMARIES, META, LEGACY_STORE];

interface LegacyRow {
  accountId: string;
  ciphertext: Uint8Array;
}

interface ConversationRow {
  accountId: string;
  groupIdHex: string;
  ciphertext: Uint8Array;
}

interface MetaRow {
  accountId: string;
  ciphertext: Uint8Array;
}

/**
 * The sealed plaintext of one conversation's record (`docs/ux/storage.md`
 * section 8). `group` is the slot every reader already knows.
 *
 * Shaped for the slices that come next (storage.md section 8, ADR-0064
 * amendment of 2026-12-03): the saved-history watermark, the counters that
 * survive letting rows go and the ops recorded for rows already let go are
 * further optional fields HERE, beside `group`, so they ride the
 * conversation's own record and never the account-wide one. A reader that
 * does not know them keeps them across its write: every write starts from
 * the record it read ({@link updateGroupInMessageLog}).
 */
export interface ConversationRecord {
  readonly version: number;
  readonly group: PersistedGroup;
}

/** The sealed plaintext of one conversation's summary row. */
interface SummaryRecord {
  readonly version: number;
  readonly slot: PersistedGroup;
}

/** The sealed plaintext of the account's meta row: the side lists. */
interface MetaRecord {
  readonly version: number;
  readonly held?: readonly PersistedHeldSend[];
  readonly outbox?: readonly unknown[];
}

function openDb(): Promise<IDBDatabase> {
  return new Promise((resolve, reject) => {
    if (typeof indexedDB === "undefined") {
      reject(new Error("IndexedDB unavailable in this environment"));
      return;
    }
    const req = indexedDB.open(DB_NAME, DB_VERSION);
    req.onupgradeneeded = (): void => {
      const db = req.result;
      // v1 -> v2 leaves the legacy rows where they are: the conversion reads
      // them under the device key, which an upgrade callback cannot wait for.
      if (!db.objectStoreNames.contains(LEGACY_STORE)) {
        db.createObjectStore(LEGACY_STORE, { keyPath: "accountId" });
      }
      if (!db.objectStoreNames.contains(CONVERSATIONS)) {
        db.createObjectStore(CONVERSATIONS, { keyPath: ["accountId", "groupIdHex"] });
      }
      if (!db.objectStoreNames.contains(SUMMARIES)) {
        db.createObjectStore(SUMMARIES, { keyPath: ["accountId", "groupIdHex"] });
      }
      if (!db.objectStoreNames.contains(META)) {
        db.createObjectStore(META, { keyPath: "accountId" });
      }
    };
    req.onsuccess = (): void => resolve(req.result);
    req.onerror = (): void =>
      reject(req.error ?? new Error("indexedDB.open failed"));
  });
}

function awaitTx<T>(tx: IDBTransaction, value: T): Promise<T> {
  return new Promise((resolve, reject) => {
    tx.oncomplete = (): void => resolve(value);
    tx.onabort = (): void => reject(tx.error ?? new Error("idb tx aborted"));
    tx.onerror = (): void => reject(tx.error ?? new Error("idb tx errored"));
  });
}

function request<T>(req: IDBRequest): Promise<T> {
  return new Promise((resolve, reject) => {
    req.onsuccess = (): void => resolve(req.result as T);
    req.onerror = (): void => reject(req.error ?? new Error("idb request failed"));
  });
}

async function withDb<T>(f: (db: IDBDatabase) => Promise<T>): Promise<T> {
  const db = await openDb();
  try {
    return await f(db);
  } finally {
    db.close();
  }
}

async function encryptBlob(
  deviceKey: DeviceCipher,
  plaintext: Uint8Array,
): Promise<Uint8Array> {
  const iv = crypto.getRandomValues(new Uint8Array(IV_LEN));
  const ct = new Uint8Array(
    await deviceKey.encrypt(iv, plaintext),
  );
  const out = new Uint8Array(IV_LEN + ct.length);
  out.set(iv, 0);
  out.set(ct, IV_LEN);
  return out;
}

async function decryptBlob(
  deviceKey: DeviceCipher,
  blob: Uint8Array,
): Promise<Uint8Array> {
  if (blob.length < IV_LEN + 16) {
    throw new Error("encrypted message log is too short to be valid");
  }
  const iv = blob.slice(0, IV_LEN);
  const ct = blob.slice(IV_LEN);
  const pt = new Uint8Array(
    await deviceKey.decrypt(iv, ct),
  );
  return pt;
}

function sealJson(deviceKey: DeviceCipher, value: unknown): Promise<Uint8Array> {
  return encryptBlob(deviceKey, new TextEncoder().encode(JSON.stringify(value)));
}

/** The JSON a sealed row holds, or `null` when it does not open or parse (a
 *  rotated device key, a damaged row): such a row reads as absent. */
async function openJson<T>(deviceKey: DeviceCipher, blob: Uint8Array): Promise<T | null> {
  let plaintext: Uint8Array;
  try {
    plaintext = await decryptBlob(deviceKey, blob);
  } catch {
    return null;
  }
  try {
    return JSON.parse(new TextDecoder().decode(plaintext)) as T;
  } catch {
    return null;
  }
}

/** The group ids `accountIdB64` has rows for in `store` (conversations or
 *  summaries). A key range where the platform has one; otherwise (the host
 *  tests) every key, filtered. */
async function groupHexesOf(db: IDBDatabase, store: string, accountIdB64: string): Promise<string[]> {
  const tx = db.transaction(store, "readonly");
  const os = tx.objectStore(store);
  const range =
    typeof IDBKeyRange === "undefined" ? undefined : IDBKeyRange.bound([accountIdB64], [accountIdB64, []]);
  const keys = await request<IDBValidKey[]>(range === undefined ? os.getAllKeys() : os.getAllKeys(range));
  await awaitTx(tx, undefined);
  const out: string[] = [];
  for (const k of keys) {
    if (Array.isArray(k) && k[0] === accountIdB64 && typeof k[1] === "string") out.push(k[1]);
  }
  return out;
}

/** The rows `keys` name in `store`, in order; absent rows are `undefined`.
 *  Every get is issued in one transaction before any is awaited. */
async function getRows<T>(db: IDBDatabase, store: string, keys: readonly IDBValidKey[]): Promise<(T | undefined)[]> {
  if (keys.length === 0) return [];
  const tx = db.transaction(store, "readonly");
  const os = tx.objectStore(store);
  const all = Promise.all(keys.map((k) => request<T | undefined>(os.get(k))));
  await awaitTx(tx, undefined);
  return all;
}

/** A conversation as read: its record and the JSON of its group, which a
 *  whole-log write compares against to rewrite only what changed. */
interface ReadConversation {
  readonly record: ConversationRecord;
  readonly groupJson: string;
}

function isPersistedGroup(v: unknown): v is PersistedGroup {
  if (v === null || typeof v !== "object") return false;
  const g = v as { messages?: unknown; cursor?: unknown };
  return Array.isArray(g.messages) && typeof g.cursor === "string";
}

async function readConversations(
  db: IDBDatabase,
  deviceKey: DeviceCipher,
  accountIdB64: string,
  hexes: readonly string[],
): Promise<Map<string, ReadConversation>> {
  const rows = await getRows<ConversationRow>(
    db,
    CONVERSATIONS,
    hexes.map((h) => [accountIdB64, h]),
  );
  const out = new Map<string, ReadConversation>();
  await Promise.all(
    rows.map(async (row, i) => {
      if (row === undefined) return;
      const record = await openJson<ConversationRecord>(deviceKey, row.ciphertext);
      if (record === null || !isPersistedGroup(record.group)) return;
      out.set(hexes[i] as string, { record, groupJson: JSON.stringify(record.group) });
    }),
  );
  return out;
}

async function readMeta(
  db: IDBDatabase,
  deviceKey: DeviceCipher,
  accountIdB64: string,
): Promise<{ readonly record: MetaRecord; readonly json: string } | null> {
  const [row] = await getRows<MetaRow>(db, META, [accountIdB64]);
  if (row === undefined) return null;
  const record = await openJson<MetaRecord>(deviceKey, row.ciphertext);
  if (record === null || typeof record !== "object") return null;
  return { record, json: JSON.stringify(record) };
}

/** Every conversation of the account, plus its meta row. */
async function readWholeLog(
  db: IDBDatabase,
  deviceKey: DeviceCipher,
  accountIdB64: string,
): Promise<{
  readonly conversations: Map<string, ReadConversation>;
  readonly meta: { readonly record: MetaRecord; readonly json: string } | null;
}> {
  const hexes = await groupHexesOf(db, CONVERSATIONS, accountIdB64);
  const [conversations, meta] = await Promise.all([
    readConversations(db, deviceKey, accountIdB64, hexes),
    readMeta(db, deviceKey, accountIdB64),
  ]);
  return { conversations, meta };
}

/** The payload the old single row held, assembled from the rows. `null` when
 *  the account has nothing stored. */
function assemble(whole: Awaited<ReturnType<typeof readWholeLog>>): MessageLogPayload | null {
  if (whole.meta === null && whole.conversations.size === 0) return null;
  const groups: { [k: string]: PersistedGroup } = {};
  for (const [hex, c] of whole.conversations) groups[hex] = c.record.group;
  const meta = whole.meta?.record;
  return {
    version: meta?.version ?? MESSAGE_LOG_VERSION,
    groups,
    ...(meta?.held === undefined || meta.held.length === 0 ? {} : { held: meta.held }),
    ...(meta?.outbox === undefined || meta.outbox.length === 0 ? {} : { outbox: meta.outbox }),
  };
}

function metaOf(payload: MessageLogPayload): MetaRecord {
  return {
    version: payload.version,
    ...(payload.held === undefined || payload.held.length === 0 ? {} : { held: payload.held }),
    ...(payload.outbox === undefined || payload.outbox.length === 0 ? {} : { outbox: payload.outbox }),
  };
}

/** One write of the log: conversations to put, conversations to drop, the
 *  meta row to put (absent: untouched), and whether the legacy row goes. */
interface WritePlan {
  readonly puts: ReadonlyMap<string, PersistedGroup>;
  readonly deletes: ReadonlySet<string>;
  readonly meta?: MetaRecord;
  readonly deleteLegacy?: boolean;
}

/**
 * Seal and write `plan` in ONE transaction. A conversation and its summary
 * always land together. A put for a slot blocked in this page
 * ({@link blockGroupInMessageLog}) becomes a delete, as the old whole-row
 * write left the slot out. Resolves `false` when nothing was written (a
 * sealed account, an empty plan).
 */
async function applyPlan(
  accountIdB64: string,
  deviceKey: DeviceCipher,
  plan: WritePlan,
): Promise<boolean> {
  // A wiped account takes no late write (ADR-0077), and its device key may
  // already be gone (the desktop host releases it at the wipe), so ask
  // before the key is used, and again before the write lands.
  if (!accountStoresWritable(accountIdB64)) return false;
  const deletes = new Set(plan.deletes);
  const sealed: { hex: string; conversation: Uint8Array; summary: Uint8Array }[] = [];
  for (const [hex, group] of plan.puts) {
    if (blockedSlots.has(blockKey(accountIdB64, hex))) {
      deletes.add(hex);
      continue;
    }
    const record: ConversationRecord = { version: MESSAGE_LOG_VERSION, group };
    const summary: SummaryRecord = { version: MESSAGE_LOG_VERSION, slot: summarySlotOf(group) };
    const [conversation, summaryCt] = await Promise.all([
      sealJson(deviceKey, record),
      sealJson(deviceKey, summary),
    ]);
    sealed.push({ hex, conversation, summary: summaryCt });
  }
  const metaCt = plan.meta === undefined ? null : await sealJson(deviceKey, plan.meta);
  if (sealed.length === 0 && deletes.size === 0 && metaCt === null && plan.deleteLegacy !== true) {
    return false;
  }
  const db = await openDb();
  try {
    if (!accountStoresWritable(accountIdB64)) return false;
    const tx = db.transaction(WRITE_STORES, "readwrite");
    const conversations = tx.objectStore(CONVERSATIONS);
    const summaries = tx.objectStore(SUMMARIES);
    for (const s of sealed) {
      const conversationRow: ConversationRow = { accountId: accountIdB64, groupIdHex: s.hex, ciphertext: s.conversation };
      const summaryRow: ConversationRow = { accountId: accountIdB64, groupIdHex: s.hex, ciphertext: s.summary };
      conversations.put(conversationRow);
      summaries.put(summaryRow);
    }
    for (const hex of deletes) {
      conversations.delete([accountIdB64, hex]);
      summaries.delete([accountIdB64, hex]);
    }
    if (metaCt !== null) {
      const metaRow: MetaRow = { accountId: accountIdB64, ciphertext: metaCt };
      tx.objectStore(META).put(metaRow);
    }
    if (plan.deleteLegacy === true) tx.objectStore(LEGACY_STORE).delete(accountIdB64);
    await awaitTx(tx, undefined);
  } finally {
    db.close();
  }
  // G-8: notify any unread badge (in this or another tab/route) that the log
  // changed, so it can reload instead of waiting for its next mount.
  publishMessageLogChanged(accountIdB64);
  return true;
}

// ----- One-time conversion from the v1 single row ------------------

/** Accounts whose v1 row this page has dealt with (converted, absent, or not
 *  readable under this device key). */
const converted = new Set<string>();

/**
 * One conversation of the v1 row, put over what a record of the same group
 * already holds. A record can be there only when a conversion was cut off
 * between its write and the read-back, or when it ran in another tab at the
 * same moment: every message of either is kept (the record's copy of a
 * shared id wins: it is the one a later write produced), and each position
 * is the higher of the two. Pure.
 */
export function mergeLegacyGroup(existing: PersistedGroup, legacy: PersistedGroup): PersistedGroup {
  const have = new Set(existing.messages.map((m) => m.messageId));
  const added = legacy.messages.filter((m) => !have.has(m.messageId));
  const big = (s: string | undefined): bigint | null => {
    if (s === undefined) return null;
    try {
      return BigInt(s);
    } catch {
      return null;
    }
  };
  const higher = (a: string | undefined, b: string | undefined): string | undefined => {
    const x = big(a);
    const y = big(b);
    if (x === null) return y === null ? a ?? b : b;
    if (y === null) return a;
    return y > x ? b : a;
  };
  const byId = (a: PersistedMessage, b: PersistedMessage): number => {
    const x = big(a.messageId);
    const y = big(b.messageId);
    if (x === null || y === null) return 0;
    return x < y ? -1 : x > y ? 1 : 0;
  };
  const lastViewed = higher(existing.lastViewedMessageId, legacy.lastViewedMessageId);
  const syncedThrough = higher(existing.syncedThroughMessageId, legacy.syncedThroughMessageId);
  const feedSeen = [...new Set([...(existing.feedSeen ?? []), ...(legacy.feedSeen ?? [])])];
  return {
    ...existing,
    cursor: higher(existing.cursor, legacy.cursor) ?? existing.cursor,
    messages: added.length === 0 ? existing.messages : [...existing.messages, ...added].sort(byId),
    ...(lastViewed === undefined ? {} : { lastViewedMessageId: lastViewed }),
    ...(syncedThrough === undefined ? {} : { syncedThroughMessageId: syncedThrough }),
    ...(feedSeen.length === 0 ? {} : { feedSeen }),
  };
}

/** Whether `stored` holds every message of `legacy` and a cursor at least
 *  as far: the read-back the conversion requires before the v1 row goes. */
function holdsAllOf(stored: PersistedGroup, legacy: PersistedGroup): boolean {
  const have = new Set(stored.messages.map((m) => m.messageId));
  if (!legacy.messages.every((m) => have.has(m.messageId))) return false;
  try {
    return BigInt(stored.cursor) >= BigInt(legacy.cursor);
  } catch {
    return stored.cursor === legacy.cursor;
  }
}

function bytesEqual(a: Uint8Array, b: Uint8Array): boolean {
  if (a.length !== b.length) return false;
  for (let i = 0; i < a.length; i += 1) if (a[i] !== b[i]) return false;
  return true;
}

/**
 * The one-time conversion of the v1 single row into per-conversation records
 * (maintainer, 2026-12-03: the history must not be lost).
 *
 * 1. Read and open the v1 row. None: nothing to do. Not openable under this
 *    device key: it is left where it is (it could not be read before this
 *    change either) and the account starts from the new stores.
 * 2. Write every conversation of it as its own record, merged over a record
 *    already there ({@link mergeLegacyGroup}), with the held sends and the
 *    outbox in the meta row, in one transaction.
 * 3. Read every record back and check it holds every message of the v1 row
 *    and its cursor ({@link holdsAllOf}). A failure throws and keeps the v1
 *    row; the next open of the log runs the conversion again.
 * 4. Delete the v1 row, only if it is still the bytes that were converted.
 *
 * Cut off anywhere, it loses nothing (the v1 row goes last) and duplicates
 * nothing (a rerun merges by message id). Every read and write of the log in
 * this page waits for it ({@link ensureConverted}).
 */
async function convertLegacyLog(
  accountIdB64: string,
  deviceKey: DeviceCipher,
): Promise<"none" | "converted" | "unreadable"> {
  const legacy = await withDb(async (db) => (await getRows<LegacyRow>(db, LEGACY_STORE, [accountIdB64]))[0]);
  if (legacy === undefined) return "none";
  const payload = await openJson<MessageLogPayload>(deviceKey, legacy.ciphertext);
  if (payload === null || typeof payload !== "object" || payload.groups === null || typeof payload.groups !== "object") {
    // eslint-disable-next-line no-console
    console.warn("[message-log] the old message log does not open on this device; left in place");
    return "unreadable";
  }
  const legacyGroups = new Map<string, PersistedGroup>();
  for (const [hex, g] of Object.entries(payload.groups)) {
    if (isPersistedGroup(g)) legacyGroups.set(hex, g);
  }
  const hexes = [...legacyGroups.keys()];
  const { existing, meta } = await withDb(async (db) => ({
    existing: await readConversations(db, deviceKey, accountIdB64, hexes),
    meta: await readMeta(db, deviceKey, accountIdB64),
  }));
  const puts = new Map<string, PersistedGroup>();
  for (const [hex, g] of legacyGroups) {
    const e = existing.get(hex);
    const merged = e === undefined ? g : mergeLegacyGroup(e.record.group, g);
    if (e === undefined || JSON.stringify(merged) !== e.groupJson) puts.set(hex, merged);
  }
  // The side lists: a meta row that names one already (written after a cut-off
  // conversion) keeps it.
  const pick = <K extends "held" | "outbox">(field: K): MetaRecord[K] =>
    meta !== null && Object.prototype.hasOwnProperty.call(meta.record, field) ? meta.record[field] : payload[field];
  const held = pick("held");
  const outbox = pick("outbox");
  const nextMeta = metaOf({
    version: MESSAGE_LOG_VERSION,
    groups: {},
    ...(held === undefined ? {} : { held }),
    ...(outbox === undefined ? {} : { outbox }),
  });
  const metaChanged = meta === null || JSON.stringify(nextMeta) !== meta.json;
  await applyPlan(accountIdB64, deviceKey, {
    puts,
    deletes: new Set(),
    ...(metaChanged ? { meta: nextMeta } : {}),
  });

  // Read back before the old row goes.
  const back = await withDb((db) => readConversations(db, deviceKey, accountIdB64, hexes));
  for (const [hex, g] of legacyGroups) {
    if (blockedSlots.has(blockKey(accountIdB64, hex))) continue;
    const stored = back.get(hex);
    if (stored === undefined || !holdsAllOf(stored.record.group, g)) {
      throw new Error("message log conversion did not read back");
    }
  }
  if (!accountStoresWritable(accountIdB64)) return "converted";
  await withDb(async (db) => {
    if (!accountStoresWritable(accountIdB64)) return;
    const tx = db.transaction(LEGACY_STORE, "readwrite");
    const os = tx.objectStore(LEGACY_STORE);
    const get = os.get(accountIdB64);
    get.onsuccess = (): void => {
      const row = get.result as LegacyRow | undefined;
      if (row !== undefined && bytesEqual(row.ciphertext, legacy.ciphertext)) os.delete(accountIdB64);
    };
    await awaitTx(tx, undefined);
  });
  return "converted";
}

/** The conversion, inside the account's write chain (callers are in it). */
async function convertNow(accountIdB64: string, deviceKey: DeviceCipher): Promise<void> {
  if (converted.has(accountIdB64)) return;
  // Nothing of a wiped account is converted, read or written (ADR-0077).
  if (!accountStoresWritable(accountIdB64)) return;
  await convertLegacyLog(accountIdB64, deviceKey);
  converted.add(accountIdB64);
}

/** Wait for the conversion before a read outside the write chain. */
function ensureConverted(accountIdB64: string, deviceKey: DeviceCipher): Promise<void> {
  if (converted.has(accountIdB64)) return Promise.resolve();
  return serialized(accountIdB64, () => convertNow(accountIdB64, deviceKey));
}

// ----- Public CRUD ----------------------------------------------

/**
 * Persist (or replace) the whole message log for an account: every
 * conversation in `payload` is written, every other conversation of the
 * account is dropped, and the side lists are exactly the payload's.
 *
 * Best-effort: an IDB / WebCrypto failure surfaces as a
 * rejected promise; callers (the chat surface) log + swallow.
 * The in-memory state stays good and the next mutation
 * retries the write.
 */
export function saveMessageLog(
  accountIdB64: string,
  deviceKey: DeviceCipher,
  payload: MessageLogPayload,
): Promise<void> {
  return writeWholeLog(accountIdB64, deviceKey, () => payload);
}

/**
 * Read + decrypt the whole message log for `accountIdB64`, assembled from
 * its per-conversation records into the payload shape the old single row
 * had. Reads EVERY conversation: a reader that needs one conversation reads
 * {@link loadGroupFromMessageLog}, the chat list reads
 * {@link loadMessageLogSummaries}.
 *
 * Returns `null` when nothing is stored for this account. A record that does
 * not open (device key rotated since it was written, damaged) reads as
 * absent; the caller re-bootstraps that conversation from the DS cursor.
 */
export async function loadMessageLog(
  accountIdB64: string,
  deviceKey: DeviceCipher,
): Promise<MessageLogPayload | null> {
  await ensureConverted(accountIdB64, deviceKey);
  return withDb(async (db) => assemble(await readWholeLog(db, deviceKey, accountIdB64)));
}

/**
 * One conversation's slot, or `null` when this device stores none for it.
 * Reads that conversation's record only.
 */
export async function loadGroupFromMessageLog(
  accountIdB64: string,
  deviceKey: DeviceCipher,
  groupIdHex: string,
): Promise<PersistedGroup | null> {
  await ensureConverted(accountIdB64, deviceKey);
  const read = await withDb((db) => readConversations(db, deviceKey, accountIdB64, [groupIdHex]));
  return read.get(groupIdHex)?.record.group ?? null;
}

/**
 * Several conversations' slots, in the payload shape (a group with no record
 * is absent from `groups`; the side lists are not read). Reads those records
 * only.
 */
export async function loadGroupsFromMessageLog(
  accountIdB64: string,
  deviceKey: DeviceCipher,
  groupIdHexes: readonly string[],
): Promise<MessageLogPayload> {
  await ensureConverted(accountIdB64, deviceKey);
  const unique = [...new Set(groupIdHexes)];
  const read = await withDb((db) => readConversations(db, deviceKey, accountIdB64, unique));
  const groups: { [k: string]: PersistedGroup } = {};
  for (const [hex, c] of read) groups[hex] = c.record.group;
  return { version: MESSAGE_LOG_VERSION, groups };
}

/**
 * The chat list's view of every conversation: per group its summary slot
 * (`message-log-summary.ts`): the cursor and read positions, the preview row
 * and the rows that may be unread, never the history. Empty when nothing is
 * stored. A summary that does not open reads as absent.
 */
export async function loadMessageLogSummaries(
  accountIdB64: string,
  deviceKey: DeviceCipher,
): Promise<{ readonly [groupIdHex: string]: PersistedGroup }> {
  await ensureConverted(accountIdB64, deviceKey);
  return withDb(async (db) => {
    const hexes = await groupHexesOf(db, SUMMARIES, accountIdB64);
    const rows = await getRows<ConversationRow>(db, SUMMARIES, hexes.map((h) => [accountIdB64, h]));
    const out: { [k: string]: PersistedGroup } = {};
    await Promise.all(
      rows.map(async (row, i) => {
        if (row === undefined) return;
        const record = await openJson<SummaryRecord>(deviceKey, row.ciphertext);
        if (record !== null && isPersistedGroup(record.slot)) out[hexes[i] as string] = record.slot;
      }),
    );
    return out;
  });
}

/** The account-wide side lists (held sends, outbox); reads the meta row only.
 *  `null` when none is stored. */
export async function loadMessageLogSide(
  accountIdB64: string,
  deviceKey: DeviceCipher,
): Promise<{ readonly held: readonly PersistedHeldSend[]; readonly outbox: readonly unknown[] } | null> {
  await ensureConverted(accountIdB64, deviceKey);
  const meta = await withDb((db) => readMeta(db, deviceKey, accountIdB64));
  if (meta === null) return null;
  return { held: meta.record.held ?? [], outbox: meta.record.outbox ?? [] };
}

/**
 * ADR-0087 section 9 — groups whose history is gone from this device, in this
 * page. A chat view that was open keeps its rows in memory and writes them on
 * its way out, and a poll that was in flight files what it decrypted: either
 * would put a wiped conversation back. Every write goes through
 * {@link applyPlan}, so that is where the slot is left out. Lifted when
 * the person is added again ({@link allowGroupInMessageLog}), whose new rows
 * belong here. In memory: after a reload no such writer exists.
 */
const blockedSlots = new Set<string>();

function blockKey(accountIdB64: string, groupIdHex: string): string {
  return `${accountIdB64}|${groupIdHex}`;
}

/** Refuse this group's rows from now on (the end of a membership). */
export function blockGroupInMessageLog(accountIdB64: string, groupIdHex: string): void {
  blockedSlots.add(blockKey(accountIdB64, groupIdHex));
}

/** Take this group's rows again (a Welcome brought the group back). */
export function allowGroupInMessageLog(accountIdB64: string, groupIdHex: string): void {
  blockedSlots.delete(blockKey(accountIdB64, groupIdHex));
}

/** The payload as it may be written: no blocked slot. Pure over the block
 *  set; the same object when nothing is blocked. */
export function withoutBlockedSlots(
  accountIdB64: string,
  payload: MessageLogPayload,
): MessageLogPayload {
  if (blockedSlots.size === 0) return payload;
  const blocked = Object.keys(payload.groups).filter((hex) =>
    blockedSlots.has(blockKey(accountIdB64, hex)),
  );
  if (blocked.length === 0) return payload;
  const groups: { [k: string]: PersistedGroup } = {};
  for (const [k, v] of Object.entries(payload.groups)) {
    if (!blocked.includes(k)) groups[k] = v;
  }
  return carryHeld(payload, { version: payload.version, groups });
}

/** Per-account tail of the in-page write chain — see {@link updateMessageLog}. */
const writeChains = new Map<string, Promise<unknown>>();

/** Run `op` after every earlier op of this account's chain in this page. */
function serialized(accountIdB64: string, op: () => Promise<void>): Promise<void> {
  const prev = writeChains.get(accountIdB64) ?? Promise.resolve();
  const run = prev.then(op);
  const tail = run.catch(() => undefined);
  writeChains.set(accountIdB64, tail);
  void tail.then(() => {
    if (writeChains.get(accountIdB64) === tail) writeChains.delete(accountIdB64);
  });
  return run;
}

/** The whole-log write behind {@link saveMessageLog} and
 *  {@link updateMessageLog}: rewrite only the conversations whose slot
 *  changed, drop the ones `next` leaves out, rewrite the meta row only when
 *  the side lists or the version changed. */
function writeWholeLog(
  accountIdB64: string,
  deviceKey: DeviceCipher,
  build: (current: MessageLogPayload | null) => MessageLogPayload | null,
): Promise<void> {
  return serialized(accountIdB64, async () => {
    // Nothing to read or write for a wiped account (ADR-0077).
    if (!accountStoresWritable(accountIdB64)) return;
    await convertNow(accountIdB64, deviceKey);
    const whole = await withDb((db) => readWholeLog(db, deviceKey, accountIdB64));
    const built = build(assemble(whole));
    if (built === null) return;
    const next = withoutBlockedSlots(accountIdB64, built);
    const puts = new Map<string, PersistedGroup>();
    for (const [hex, group] of Object.entries(next.groups)) {
      if (whole.conversations.get(hex)?.groupJson !== JSON.stringify(group)) puts.set(hex, group);
    }
    const deletes = new Set<string>();
    for (const hex of whole.conversations.keys()) {
      if (!Object.prototype.hasOwnProperty.call(next.groups, hex)) deletes.add(hex);
    }
    const meta = metaOf(next);
    const metaChanged = whole.meta === null || whole.meta.json !== JSON.stringify(meta);
    await applyPlan(accountIdB64, deviceKey, { puts, deletes, ...(metaChanged ? { meta } : {}) });
  });
}

/**
 * Read-modify-write the WHOLE message log for `accountIdB64`, serialized
 * against every other write of the log for the same account in this page.
 *
 * `mutate` receives the assembled payload (or `null`) and returns the
 * payload to write, or `null` to write nothing. Only the conversations whose
 * slot changed are rewritten, but every conversation is READ: a writer that
 * changes one conversation uses {@link updateGroupInMessageLog}, which reads
 * and writes that conversation's record only.
 *
 * Why serialized: two paths write the log, the open chat view and the
 * background receive for the chats that are not open. Unserialized, a write
 * that read a conversation before another path's write of it landed would
 * put the older copy back and erase the new rows — rows MLS forward secrecy
 * can never decrypt again.
 *
 * Not serialized across tabs: two tabs on one account each hold their own MLS
 * provider and already diverge, which is a larger problem than this lock.
 */
export function updateMessageLog(
  accountIdB64: string,
  deviceKey: DeviceCipher,
  mutate: (current: MessageLogPayload | null) => MessageLogPayload | null,
): Promise<void> {
  return writeWholeLog(accountIdB64, deviceKey, (current) => {
    const next = mutate(current);
    // The held sends ride every writer's rewrite of the payload untouched.
    return next === null ? null : carryHeld(current, next);
  });
}

/**
 * Read-modify-write ONE conversation: `mutate` receives its slot (or
 * `undefined` when none is stored) and returns the slot to write, or `null`
 * to write nothing. Reads and writes that conversation's record and summary
 * only; serialized with every other write of the account's log in this page.
 */
export function updateGroupInMessageLog(
  accountIdB64: string,
  deviceKey: DeviceCipher,
  groupIdHex: string,
  mutate: (slot: PersistedGroup | undefined) => PersistedGroup | null,
): Promise<void> {
  return serialized(accountIdB64, async () => {
    if (!accountStoresWritable(accountIdB64)) return;
    await convertNow(accountIdB64, deviceKey);
    const read = await withDb((db) => readConversations(db, deviceKey, accountIdB64, [groupIdHex]));
    const current = read.get(groupIdHex);
    const next = mutate(current?.record.group);
    if (next === null) return;
    if (current !== undefined && current.groupJson === JSON.stringify(next)) return;
    await applyPlan(accountIdB64, deviceKey, { puts: new Map([[groupIdHex, next]]), deletes: new Set() });
  });
}

/**
 * Erase the message log for `accountIdB64`: every conversation record, every
 * summary, the meta row and a v1 row not converted yet. No-op when absent.
 * Called from `forgetDevice`. Needs no device key. The device root key
 * itself lives in a different IDB store and gets wiped by the auth layer.
 */
export async function deleteMessageLog(accountIdB64: string): Promise<void> {
  converted.delete(accountIdB64);
  const db = await openDb();
  try {
    const tx = db.transaction(WRITE_STORES, "readwrite");
    tx.objectStore(LEGACY_STORE).delete(accountIdB64);
    tx.objectStore(META).delete(accountIdB64);
    for (const name of [CONVERSATIONS, SUMMARIES]) {
      const os = tx.objectStore(name);
      const range =
        typeof IDBKeyRange === "undefined" ? undefined : IDBKeyRange.bound([accountIdB64], [accountIdB64, []]);
      const keys = range === undefined ? os.getAllKeys() : os.getAllKeys(range);
      keys.onsuccess = (): void => {
        for (const k of keys.result) {
          if (Array.isArray(k) && k[0] === accountIdB64) os.delete(k);
        }
      };
    }
    await awaitTx(tx, undefined);
  } finally {
    db.close();
  }
}

/**
 * ADR-0045 UX §6.2.4 — the pure half of a per-group history delete, over the
 * assembled payload. Returns `null` when the group was **absent**, so the
 * caller can skip a write that would publish a `message-log-changed` event
 * for nothing. Never mutates its input.
 */
export function withoutGroup(
  payload: MessageLogPayload,
  groupIdHex: string,
): MessageLogPayload | null {
  if (!Object.prototype.hasOwnProperty.call(payload.groups, groupIdHex)) {
    return null;
  }
  const groups: { [k: string]: PersistedGroup } = {};
  for (const [k, v] of Object.entries(payload.groups)) {
    if (k !== groupIdHex) groups[k] = v;
  }
  return carryHeld(payload, { version: payload.version, groups });
}

/** Read-modify-write the meta row alone (the side lists). */
function updateMeta(
  accountIdB64: string,
  deviceKey: DeviceCipher,
  mutate: (current: MetaRecord | null) => MetaRecord | null,
): Promise<void> {
  return serialized(accountIdB64, async () => {
    if (!accountStoresWritable(accountIdB64)) return;
    await convertNow(accountIdB64, deviceKey);
    const current = await withDb((db) => readMeta(db, deviceKey, accountIdB64));
    const next = mutate(current?.record ?? null);
    if (next === null) return;
    await applyPlan(accountIdB64, deviceKey, { puts: new Map(), deletes: new Set(), meta: next });
  });
}

/**
 * Replace the held sends kept in the log (ADR-0073 R.7 case 1). Serialized
 * with every other write of the log; touches the meta row only.
 */
export function setHeldInMessageLog(
  accountIdB64: string,
  deviceKey: DeviceCipher,
  held: readonly PersistedHeldSend[],
): Promise<void> {
  return updateMeta(accountIdB64, deviceKey, (current) => {
    const before = current?.held ?? [];
    if (before.length === 0 && held.length === 0) return null;
    return metaOf({
      version: current?.version ?? MESSAGE_LOG_VERSION,
      groups: {},
      held,
      ...(current?.outbox === undefined ? {} : { outbox: current.outbox }),
    });
  });
}

/**
 * Replace the outbox kept in the log (`docs/ux/connection-state.md` section
 * 7.3). Serialized with every other write of the log; touches the meta row
 * only. The rows are `unsent-outbox.ts`'s stored form.
 */
export function setOutboxInMessageLog(
  accountIdB64: string,
  deviceKey: DeviceCipher,
  outbox: readonly unknown[],
): Promise<void> {
  return updateMeta(accountIdB64, deviceKey, (current) => {
    const before = current?.outbox ?? [];
    if (before.length === 0 && outbox.length === 0) return null;
    return metaOf({
      version: current?.version ?? MESSAGE_LOG_VERSION,
      groups: {},
      ...(current?.held === undefined ? {} : { held: current.held }),
      outbox,
    });
  });
}

/**
 * ADR-0045 UX §6.2.4 — drop one group's transcript from this device: its
 * record and its summary, nothing else read.
 *
 * Resolves `false` when there was nothing to drop, so the caller can tell
 * "deleted" from "there was nothing there" without a second read.
 *
 * The MLS group goes separately, through `Group.deleteLocally`
 * (`chat/membership-wipe.ts`).
 */
export async function deleteGroupFromMessageLog(
  accountIdB64: string,
  deviceKey: DeviceCipher,
  groupIdHex: string,
): Promise<boolean> {
  // Through the write chain: a write of this group queued before this one
  // lands first and is then dropped with it.
  let dropped = false;
  await serialized(accountIdB64, async () => {
    if (!accountStoresWritable(accountIdB64)) return;
    await convertNow(accountIdB64, deviceKey);
    const [row] = await withDb((db) =>
      getRows<ConversationRow>(db, CONVERSATIONS, [[accountIdB64, groupIdHex]]),
    );
    if (row === undefined) return;
    dropped = await applyPlan(accountIdB64, deviceKey, { puts: new Map(), deletes: new Set([groupIdHex]) });
  });
  return dropped;
}

/** Test-only: forget which accounts this page converted. */
export function resetMessageLogConversionForTests(): void {
  converted.clear();
}
