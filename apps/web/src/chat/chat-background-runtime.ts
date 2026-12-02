// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * The signed-in account's chat background (`docs/ux/settings.md` 7.2), as
 * signals every conversation view and Settings > Appearance read: the
 * choice, the photo's object URL, and the style for the current theme.
 */
import { createEffect, createRoot, createSignal, type Accessor, type JSX } from "solid-js";

import { useAuth } from "../auth/AuthContext";
import { getDeviceKey } from "../auth/key-store";
import { useTheme } from "../ui/theme";
import { chatBackgroundStyle, type ChatBackgroundId } from "./chat-background";
import {
  loadChatBackgroundChoice,
  loadChatBackgroundPhoto,
  prepareChatBackgroundPhoto,
  removeChatBackgroundPhoto,
  saveChatBackgroundChoice,
  saveChatBackgroundPhoto,
} from "./chat-background-store";

const [systemDark, setSystemDark] = createSignal(false);
if (typeof window !== "undefined" && typeof window.matchMedia === "function") {
  const mq = window.matchMedia("(prefers-color-scheme: dark)");
  setSystemDark(mq.matches);
  mq.addEventListener?.("change", (e) => setSystemDark(e.matches));
}

/** Whether the app draws dark now (System resolves to the OS setting). */
export function resolvedDark(): boolean {
  const theme = useTheme();
  return theme === "dark" || (theme === "system" && systemDark());
}

const [boundAccount, setBoundAccount] = createSignal<string | null>(null);
const [choice, setChoiceSignal] = createSignal<ChatBackgroundId>("none");
const [photoUrl, setPhotoUrl] = createSignal<string | null>(null);

function replacePhotoUrl(bytes: Uint8Array | null): void {
  const old = photoUrl();
  if (old !== null) URL.revokeObjectURL(old);
  setPhotoUrl(bytes === null ? null : URL.createObjectURL(new Blob([bytes.slice()], { type: "image/jpeg" })));
}

async function bind(accountId: string | null): Promise<void> {
  if (accountId === boundAccount()) return;
  setBoundAccount(accountId);
  replacePhotoUrl(null);
  if (accountId === null) {
    setChoiceSignal("none");
    return;
  }
  const stored = loadChatBackgroundChoice(accountId);
  setChoiceSignal(stored);
  if (stored !== "photo") return;
  const key = await getDeviceKey(accountId);
  const bytes = key === null ? null : await loadChatBackgroundPhoto(accountId, key).catch(() => null);
  if (boundAccount() !== accountId) return;
  if (bytes === null) setChoiceSignal("none");
  else replacePhotoUrl(bytes);
}

let watching = false;

export interface ChatBackgroundApi {
  readonly choice: Accessor<ChatBackgroundId>;
  readonly photoUrl: Accessor<string | null>;
  /** The style behind the message area, in the theme drawn now. */
  readonly style: Accessor<JSX.CSSProperties>;
  /** Select a background; `photo` only while a photo is stored. */
  choose(id: ChatBackgroundId): void;
  /** Scale, seal and store a picked photo, then select it. Rejects on a
   *  file that cannot be read or stored. */
  choosePhoto(file: Blob): Promise<void>;
  /** Remove the photo; the background goes back to None. */
  removePhoto(): Promise<void>;
}

export function useChatBackground(): ChatBackgroundApi {
  const auth = useAuth();
  if (!watching) {
    watching = true;
    createRoot(() => {
      createEffect(() => {
        const s = auth.state();
        void bind(s.kind === "session" ? s.account.accountId : null);
      });
    });
  }
  return {
    choice,
    photoUrl,
    style: () => chatBackgroundStyle(choice(), resolvedDark(), photoUrl()),
    choose(id) {
      const acct = boundAccount();
      if (acct === null || (id === "photo" && photoUrl() === null)) return;
      saveChatBackgroundChoice(acct, id);
      setChoiceSignal(id);
    },
    async choosePhoto(file) {
      const acct = boundAccount();
      if (acct === null) throw new Error("signed out");
      const key = await getDeviceKey(acct);
      if (key === null) throw new Error("no device key");
      const picture = await prepareChatBackgroundPhoto(file);
      await saveChatBackgroundPhoto(acct, key, picture);
      if (boundAccount() !== acct) return;
      replacePhotoUrl(picture);
      saveChatBackgroundChoice(acct, "photo");
      setChoiceSignal("photo");
    },
    async removePhoto() {
      const acct = boundAccount();
      if (acct === null) return;
      await removeChatBackgroundPhoto(acct);
      replacePhotoUrl(null);
      saveChatBackgroundChoice(acct, "none");
      setChoiceSignal("none");
    },
  };
}
