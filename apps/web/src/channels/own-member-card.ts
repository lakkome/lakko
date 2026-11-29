// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * ADR-0060 section 3 - keep this device's member card current while a
 * channel view is open.
 *
 * Re-runs when the channel's epoch, its seed, the own profile or the "who
 * can find me" setting changes; `ensureOwnMemberCard` decides whether an
 * upload is actually due (a new epoch, or different content). A card the
 * channel refuses because it does not know the key re-registers the key once
 * and tries again.
 */
import { createEffect, on, onCleanup } from "solid-js";

import { base64Decode } from "../auth/account-id";
import { useAuth } from "../auth/AuthContext";
import { useChats } from "../chat/ChatContext";
import { useProfiles } from "../profile/ProfileContext";
import { visibilitySetting } from "../reach/visibility-store";
import { reachVersionsTick } from "../reach/reach-service";
import { subscribe } from "./api";
import { bytesToHex, type ChannelSubscriberKeys } from "./composer";
import { ensureOwnMemberCard } from "./member-cards";
import { channelsState } from "../state/channels-state";
import { channelReadStateOf } from "./channel-access";

export interface OwnCardSource {
  readonly channelIdHex: () => string;
  /** The registered subscriber key pair, or `undefined` while there is none. */
  readonly keys: () => ChannelSubscriberKeys | undefined;
  /** The channel's current epoch, `undefined` until fetched. */
  readonly epoch: () => number | undefined;
  /** The seed of `epoch()`, `undefined` when this device does not hold it. */
  readonly seed: () => Uint8Array | undefined;
  /** `false` while the view is not in a state to upload (still subscribing). */
  readonly enabled: () => boolean;
  /** Whether a card refused as `unknown-subscriber` registers the key and
   *  tries again (`ownCardPlan`); default `true`. */
  readonly reRegister?: () => boolean;
}

function accountIdBytes(b64: string): Uint8Array | null {
  try {
    const bytes = base64Decode(b64);
    return bytes.length === 16 ? bytes : null;
  } catch {
    return null;
  }
}

export function useOwnMemberCard(source: OwnCardSource): void {
  const auth = useAuth();
  const chats = useChats();
  const profiles = useProfiles();
  let alive = true;
  onCleanup(() => {
    alive = false;
  });

  createEffect(
    on(
      () =>
        [
          source.enabled(),
          source.channelIdHex(),
          source.keys(),
          source.epoch(),
          source.seed(),
          profiles.ownProfile(),
          profiles.ownUsername(),
          visibilitySetting(),
          reachVersionsTick(),
        ] as const,
      ([enabled, channelIdHex, keys, epoch, seed, own, username]) => {
        if (!enabled || keys === undefined || epoch === undefined || seed === undefined) return;
        const s = auth.state();
        const accountId = s.kind === "session" ? accountIdBytes(s.account.accountId) : null;
        const input = {
          channelIdHex,
          keys,
          epoch,
          seed,
          displayName: own.displayName,
          username,
          updatedAtMs: own.updatedAtMs,
          accountId,
          usernameCertificate: profiles.ownUsernameCertificate(),
          avatar: own.avatar,
          // ADR-0101 section 8 — the account identity signs the card's profile.
          accountIdentity: () => chats.accountIdentity(),
        };
        void (async (): Promise<void> => {
          const outcome = await ensureOwnMemberCard(input);
          if (outcome !== "not-registered" || !alive) return;
          if (source.reRegister !== undefined && !source.reRegister()) return;
          try {
            await subscribe(channelIdHex, bytesToHex(keys.public));
          } catch {
            return;
          }
          if (alive) await ensureOwnMemberCard(input);
        })();
      },
    ),
  );
}

/**
 * The channels whose member card this device keeps current from the session
 * (2026-11-29, ADR-0101 section 7): every channel this device READS with its
 * own subscriber key (not one it publishes to: its card goes under the
 * register key from the channel's screen, `ownCardPlan`), at the newest epoch
 * whose seed it holds. Pure.
 *
 * Before, a card was uploaded only while the channel's screen was open, so a
 * subscribe that never reached the screen (a channel return after a reset, a
 * link subscribe, the account's other devices) left no card under the
 * account's current key; at the account's next reset its owner had no card
 * under the newest retired key to send a return from (walk of 2026-11-29,
 * second sealed reset).
 */
export function readerCardTargets(input: {
  readonly subscriberKeys: ReadonlyMap<string, ChannelSubscriberKeys>;
  readonly seeds: ReadonlyMap<string, ReadonlyMap<number, Uint8Array>>;
  readonly publishing: ReadonlySet<string>;
  readonly reading: (idHex: string) => boolean;
}): Array<{ readonly idHex: string; readonly keys: ChannelSubscriberKeys; readonly epoch: number; readonly seed: Uint8Array }> {
  const out: Array<{ idHex: string; keys: ChannelSubscriberKeys; epoch: number; seed: Uint8Array }> = [];
  for (const [idHex, keys] of input.subscriberKeys) {
    if (input.publishing.has(idHex) || !input.reading(idHex)) continue;
    const held = input.seeds.get(idHex);
    if (held === undefined || held.size === 0) continue;
    const epoch = Math.max(...held.keys());
    const seed = held.get(epoch);
    if (seed === undefined) continue;
    out.push({ idHex, keys, epoch, seed });
  }
  return out.sort((a, b) => (a.idHex < b.idHex ? -1 : a.idHex > b.idHex ? 1 : 0));
}

/** How long the runtime waits for changes to settle before a pass (chosen). */
const READER_CARD_SETTLE_MS = 2_000;

/**
 * Keep this device's member card current for every channel it reads,
 * whatever screen is showing (2026-11-29). Mounted with the session;
 * `ensureOwnMemberCard` decides whether an upload is due, so a pass that
 * changes nothing sends nothing. Renders nothing.
 */
export function OwnMemberCardsRuntime(): null {
  const auth = useAuth();
  const chats = useChats();
  const profiles = useProfiles();
  let timer: ReturnType<typeof setTimeout> | undefined;
  onCleanup(() => {
    if (timer !== undefined) clearTimeout(timer);
  });
  const pass = (): void => {
    timer = undefined;
    const s = auth.state();
    if (s.kind !== "session" || chats.accountIdentity() === null) return;
    const own = profiles.ownProfile();
    const accountId = accountIdBytes(s.account.accountId);
    const targets = readerCardTargets({
      subscriberKeys: channelsState.subscriberKeysByChannel(),
      seeds: channelsState.subscribedSeedsByChannel(),
      publishing: new Set(channelsState.keysByChannel().keys()),
      reading: (idHex) => channelReadStateOf(idHex) === "reading",
    });
    for (const t of targets) {
      void ensureOwnMemberCard({
        channelIdHex: t.idHex,
        keys: t.keys,
        epoch: t.epoch,
        seed: t.seed,
        displayName: own.displayName,
        username: profiles.ownUsername(),
        updatedAtMs: own.updatedAtMs,
        accountId,
        usernameCertificate: profiles.ownUsernameCertificate(),
        avatar: own.avatar,
        accountIdentity: () => chats.accountIdentity(),
      });
    }
  };
  createEffect(
    on(
      () =>
        [
          channelsState.subscriberKeysByChannel(),
          channelsState.subscribedSeedsByChannel(),
          channelsState.keysByChannel(),
          channelsState.epochByChannel(),
          profiles.ownProfile(),
          profiles.ownUsername(),
          visibilitySetting(),
          reachVersionsTick(),
          auth.state(),
        ] as const,
      () => {
        if (timer !== undefined) clearTimeout(timer);
        timer = setTimeout(pass, READER_CARD_SETTLE_MS);
      },
    ),
  );
  return null;
}
