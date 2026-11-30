// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * "Protect your account" (docs/ux/identity-recovery.md section 19.1a, as
 * amended 2026-11-26), as wiring: which rows are drawn, what each opens,
 * that `Continue` is the only way off the step and stays disabled until one
 * of the three is done, and the authenticator-only warning. The recovery
 * phrase is not on the step (maintainer, 2026-11-29), nor is "Your chats
 * depend on your password". The surfaces the rows open are stood in for;
 * their own behaviour is tested where it lives.
 */
import { beforeEach, describe, expect, it, vi } from "vitest";

const auth = {
  state: vi.fn(() => ({ kind: "session" as const, account: { accountId: "acct", username: "alice" } })),
  identitySecrets: vi.fn(() => null),
  finishProtectStep: vi.fn(),
};
vi.mock("../AuthContext", () => ({ useAuth: () => auth }));
vi.mock("../../ui/AuthLayout", () => ({
  AuthLayout: (props: { children: unknown }) => props.children,
}));
vi.mock("./RecoveryEmailForm", () => ({
  RecoveryEmailForm: (props: { onDone: () => void }) => (
    <button data-testid="email-form" onClick={() => props.onDone()} />
  ),
}));
vi.mock("../RecoveryFactors", () => ({
  TotpSetup: (props: { onDone: () => void }) => (
    <button data-testid="totp-setup" onClick={() => props.onDone()} />
  ),
}));
// This browser can use passkeys (the row's absence where it cannot is the
// pure rule's test, `protect-step.test.ts`).
vi.mock("../webauthn-client", () => ({
  WebauthnClient: { isWebauthnAvailable: () => true },
}));
// Which app this build is: the desktop app shows no passkey row.
const platform = { desktop: false };
vi.mock("../../platform", () => ({ isDesktop: () => platform.desktop }));
vi.mock("../SignupPhrasePrompt", () => ({
  PasskeyOffer: (props: { onAdded?: () => void; onDone: () => void; onCancelled?: () => void }) => (
    <>
      <button
        data-testid="passkey-offer"
        onClick={() => {
          props.onAdded?.();
          props.onDone();
        }}
      />
      <button data-testid="passkey-cancel" onClick={() => props.onCancelled?.()} />
    </>
  ),
}));

import { all, installLocalStorage, one, present, renderUi, settle } from "../../test/ui";
import { dropAccountMemory } from "../account-memory";
import { adoptOwnSealFacts } from "../seal/own-seals";
import { markProtectStepOwed, passwordOnlyDialogSeen } from "./account-protection";
import { notePasskeyCount } from "./factors";
import { plainStore } from "./local";
import { notePasskeyAdded } from "./password-only-state";
import { passwordOnlyNoticeApplies, passwordOnlyShownIn } from "./password-only";
import { adoptProtectionStatus, dropProtectionStatus } from "./protection-state";
import ProtectAccountPrompt from "./ProtectAccountPrompt";

const status = (over: Partial<Parameters<typeof adoptProtectionStatus>[1]> = {}) => ({
  available: true,
  enabled: false,
  totp: false,
  ...over,
});
/** What the server says the account has. */
function known(over: Partial<Parameters<typeof adoptProtectionStatus>[1]> = {}, passkeys = 0): void {
  adoptProtectionStatus("acct", status(over));
  notePasskeyCount("acct", passkeys);
}
/** Render the step and let the browser's passkey answer arrive. */
async function show(): Promise<void> {
  renderUi(() => <ProtectAccountPrompt />);
  await settle();
}
const rows = (): string[] => all(".lk-method-row-title").map((el) => el.textContent ?? "");
const button = (label: string): HTMLButtonElement | undefined =>
  all<HTMLButtonElement>("button").find((b) => b.textContent === label);
const rowButtons = (): HTMLButtonElement[] => all<HTMLButtonElement>("button.lk-method-row");
const notes = (): string[] => all(".lk-warning-note").map((el) => el.textContent ?? "");

beforeEach(() => {
  installLocalStorage();
  platform.desktop = false;
  delete (globalThis as { PublicKeyCredential?: unknown }).PublicKeyCredential;
  auth.finishProtectStep.mockClear();
  dropProtectionStatus();
  dropAccountMemory(["acct"]);
  adoptOwnSealFacts("acct", null);
});

describe("the rows", () => {
  it("offers an authenticator app, a passkey and the email, in one list, and no recovery phrase", async () => {
    known();
    await show();
    expect(rows()).toEqual(["Use an authenticator app", "Screen lock", "Add an email"]);
    expect(all(".lk-method-list")).toHaveLength(1);
    // Maintainer, 2026-11-29: the step is about the second way in only.
    const text = document.body.textContent ?? "";
    expect(text.includes("recovery phrase")).toBe(false);
    expect(text.includes("Recommended")).toBe(false);
    expect(text.includes("Optional")).toBe(false);
  });

  it("names the passkey row by what the browser says: Your phone where it cannot make one itself", async () => {
    (globalThis as { PublicKeyCredential?: unknown }).PublicKeyCredential = {
      isUserVerifyingPlatformAuthenticatorAvailable: () => Promise.resolve(false),
    };
    known();
    await show();
    expect(rows()).toEqual(["Use an authenticator app", "Your phone", "Add an email"]);
    expect(document.body.textContent).toContain("Scan a code with your phone and keep the key there.");
  });

  it("shows Screen lock where the browser makes the passkey itself, never a sensor name", async () => {
    (globalThis as { PublicKeyCredential?: unknown }).PublicKeyCredential = {
      isUserVerifyingPlatformAuthenticatorAvailable: () => Promise.resolve(true),
    };
    known();
    await show();
    expect(rows()).toEqual(["Use an authenticator app", "Screen lock", "Add an email"]);
    expect(document.body.textContent).toContain("Get back in the same way you unlock this device.");
  });

  it("shows no passkey row in the desktop app, where WebAuthn cannot reach the relying party", async () => {
    platform.desktop = true;
    known();
    await show();
    expect(rows()).toEqual(["Use an authenticator app", "Add an email"]);
  });

  it("has no email row when mail is not set up on this server", async () => {
    known({ available: false });
    await show();
    expect(rows()).toEqual(["Use an authenticator app", "Screen lock"]);
  });

  it("is headed 'Protect your account' after sign-up and by the landing title otherwise", async () => {
    known();
    markProtectStepOwed(plainStore(), "acct");
    await show();
    expect(one("h1").textContent).toBe("Protect your account");
  });

  it("at a landing (no sign-up marker) the heading asks for a second way in", async () => {
    known();
    await show();
    expect(one("h1").textContent).toBe("Add a second way to get back in");
  });

  it("opens the surface of the row that was picked", async () => {
    known();
    await show();
    rowButtons()[0]?.click();
    expect(present('[data-testid="totp-setup"]')).toBe(true);
    expect(one("h1").textContent).toBe("Use an authenticator app");
  });
});

describe("Continue", () => {
  it("is the only way off the step: there is no Not now", async () => {
    known();
    await show();
    expect(button("Not now")).toBeUndefined();
    expect(button("Continue")).toBeDefined();
  });

  it("is disabled, with the line saying why, until one of the three is done", async () => {
    known();
    await show();
    const go = button("Continue") as HTMLButtonElement;
    expect(go.disabled).toBe(true);
    const help = document.getElementById(go.getAttribute("aria-describedby") ?? "");
    expect(help?.textContent).toBe("Choose one to continue.");
    go.click();
    expect(auth.finishProtectStep).not.toHaveBeenCalled();
  });

  it("a saved phrase alone does not enable it", async () => {
    known();
    adoptOwnSealFacts("acct", { password: true, phrase: true, passkeyTagsHex: [], seq: "2" });
    await show();
    expect(rows()).toEqual(["Use an authenticator app", "Screen lock", "Add an email"]);
    expect((button("Continue") as HTMLButtonElement).disabled).toBe(true);
  });

  it("stays disabled while what the account has is not known", async () => {
    await show();
    expect((button("Continue") as HTMLButtonElement).disabled).toBe(true);
  });

  it("a confirmed email returns to the step, marks its row Done and enables Continue", async () => {
    known();
    await show();
    rowButtons()[2]?.click();
    // The form confirmed the address (the server now reports the email).
    adoptProtectionStatus("acct", status({ enabled: true }));
    one<HTMLButtonElement>('[data-testid="email-form"]').click();
    expect(auth.finishProtectStep).not.toHaveBeenCalled();
    expect(rows()[2]).toBe("Add an email Done");
    const go = button("Continue") as HTMLButtonElement;
    expect(go.disabled).toBe(false);
    expect(go.hasAttribute("aria-describedby")).toBe(false);
    go.click();
    expect(auth.finishProtectStep).toHaveBeenCalledTimes(1);
  });

  it("a row marked Done cannot be opened again from the step", async () => {
    known({ enabled: true });
    await show();
    // Email is done: two buttons are left (authenticator, passkey).
    expect(rowButtons().length).toBe(2);
    expect(rowButtons()[0]?.textContent).toContain("Use an authenticator app");
    expect(rowButtons()[1]?.textContent).toContain("Screen lock");
  });

  it("a created passkey returns to the step with its row marked Done", async () => {
    known();
    await show();
    rowButtons()[1]?.click();
    notePasskeyCount("acct", 1);
    one<HTMLButtonElement>('[data-testid="passkey-offer"]').click();
    expect(rows()[1]).toBe("Screen lock Done");
    expect((button("Continue") as HTMLButtonElement).disabled).toBe(false);
    expect(auth.finishProtectStep).not.toHaveBeenCalled();
  });

  it("a closed passkey sheet returns to the step with one plain line and nothing done", async () => {
    known();
    await show();
    rowButtons()[1]?.click();
    one<HTMLButtonElement>('[data-testid="passkey-cancel"]').click();
    expect(all("p").some((p) => p.textContent === "No passkey was added.")).toBe(true);
    expect((button("Continue") as HTMLButtonElement).disabled).toBe(true);
  });

  it("pressing it leaves the 'Your chats depend on your password' dialog due on this device", async () => {
    known({ enabled: true });
    const passwordOnly = { password: true, phrase: false, passkeyTagsHex: [], seq: "1" } as const;
    adoptOwnSealFacts("acct", passwordOnly);
    await show();
    button("Continue")?.click();
    expect(auth.finishProtectStep).toHaveBeenCalledTimes(1);
    // Maintainer, 2026-11-29: the step offers no phrase, so the dialog that
    // does opens after it by its normal rule.
    const seen = passwordOnlyDialogSeen(plainStore(), "acct");
    expect(seen).toBe(false);
    expect(
      passwordOnlyShownIn("dialog", {
        applies: passwordOnlyNoticeApplies({ email: true, totp: false, passkeys: 0, mailAvailable: true }, passwordOnly),
        dialogSeen: seen,
        guardStepUp: false,
      }),
    ).toBe(true);
  });
});

describe("the authenticator as the only way", () => {
  it("shows the warning and still lets the person continue", async () => {
    known({ totp: true });
    await show();
    expect(notes()).toEqual([
      "If you lose your authenticator app, you will not be able to get this account back. Add an email or a passkey as well.",
    ]);
    expect((button("Continue") as HTMLButtonElement).disabled).toBe(false);
  });

  it("has no warning once an email is there too", async () => {
    known({ totp: true, enabled: true });
    await show();
    expect(notes()).toEqual([]);
  });
});

describe("'Your chats depend on your password' is not on the step", () => {
  const passwordOnly = { password: true, phrase: false, passkeyTagsHex: [], seq: "1" } as const;

  it("is not shown even once a factor is done and only the password keeps the chats", async () => {
    known({ enabled: true });
    adoptOwnSealFacts("acct", passwordOnly);
    await show();
    expect(notes()).toEqual([]);
    expect(button("Save a recovery phrase")).toBeUndefined();
  });

  it("nor after a passkey that does not keep the chats", async () => {
    known({}, 1);
    adoptOwnSealFacts("acct", passwordOnly);
    notePasskeyAdded("acct", false);
    await show();
    expect(notes()).toEqual([]);
  });
});
