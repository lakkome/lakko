// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

/**
 * `/settings/:section?` (docs/ux/settings.md): Profile · Privacy · Security ·
 * Devices · Notifications · Chat folders · Appearance · Language · Media ·
 * About. A section list on the left, the section on the right; a narrow
 * screen shows one of the two. `/settings` lands on Profile. Pages opened
 * from a section (`settings/sections.ts`, `PAGE_SECTION`) show a back
 * control naming that section above their title at every width.
 */
import { TEXT_SIZE_LABEL_KEY, TEXT_SIZES, setTextSize, useTextSize } from "../ui/text-size";
import { chooseQuickReaction, quickReactionOf } from "../chat/quick-reaction-register";
import { EmojiPicker } from "../media/EmojiPicker";
import { createSignal, For, onMount, Show, type JSX } from "solid-js";
import { A, useParams } from "@solidjs/router";

import { useAuth } from "../auth/AuthContext";
import PasskeysSection from "../auth/PasskeysSection";
import { DeleteAccountCard, LogOutButton } from "../auth/AccountSections";
import { NewPasswordForm } from "../auth/NewPasswordForm";
import { PasswordChangeGate } from "../auth/PasswordChangeGate";
import { autoplayVideoNotes, setAutoplayVideoNotes } from "../media/media-prefs";
import { useProfiles } from "../profile/ProfileContext";
import { appLicense, appVersion } from "../ui/app-version";
import { Avatar } from "../ui/Avatar";
import { BetaNoticeRow } from "../ui/BetaNotice";
import { LegalAnchor } from "../legal/LegalLink";
import { Icon, type IconName } from "../ui/icons";
import { setTheme, useTheme, type Theme } from "../ui/theme";
import { currentLanguage, supportedLanguages, t } from "../l10n";
import { LanguagePicker } from "../l10n/LanguagePicker";
import { WhoCanFindMeContactsList, WhoCanFindMeList, WhoCanFindMeSection } from "../settings/WhoCanFindMe";
import { setShowCityToOwnDevices, showCityToOwnDevices } from "../devices/device-card-runtime";
import { ProtectionCard } from "../auth/protect/ProtectionCard";
import { refreshProtection } from "../auth/protect/protection-state";
import Profile from "./Profile";
import DevicesSection from "./Devices";
import { ExportPage } from "../settings/export/ExportPage";
import {
  isPageUnderSection,
  sectionOf,
  settingsPageOf,
  type SettingsPage,
  type SettingsSection,
} from "../settings/sections";
import { OWN_AVATAR_KEY } from "../profile/avatar-runtime";
import { ChatFoldersSection } from "../chat/folders/ChatFoldersSection";
import { TranslationSettingsSection } from "../translation/TranslationSettings";
import { paths } from "./paths";
import { BUILT_IN_BACKGROUNDS, chatBackgroundStyle, type ChatBackgroundId } from "../chat/chat-background";
import { resolvedDark, useChatBackground } from "../chat/chat-background-runtime";
import { displayLocale } from "../l10n/display-locale";
import { SupportersPage, SupportersRow } from "../supporters/Supporters";
import { pinnedReleaseKey } from "../update/release-check";
import { isDesktop } from "../platform";
import {
  AntiCensorshipCard,
  BrowserNotificationsSection,
  DesktopNotificationsSection,
  KeyboardShortcutsCard,
} from "../settings/DesktopSettings";
import { sectionsForBuild, showsShortcutList } from "../settings/desktop-only";
import { DevicesAttention, devicesNeedAttention } from "../devices/DeviceAddedNotice";
import { BlockedPeopleList, PrivacyModerationRows, YourReportsList } from "../moderation/PrivacyModeration";

type Section = SettingsSection;
type Page = SettingsPage;

// The order of `docs/ux/settings.md` section 1 (`settings/sections.ts`).
const ALL_SECTIONS: ReadonlyArray<{ id: Section; labelKey: string; icon: IconName }> = [
  { id: "profile", labelKey: "settings.section.profile", icon: "person-square" },
  { id: "privacy", labelKey: "settings.section.privacy", icon: "eye" },
  { id: "security", labelKey: "settings.section.security", icon: "shield" },
  { id: "devices", labelKey: "settings.section.devices", icon: "devices" },
  // docs/ux/desktop.md section 3.1; the browser build's has the reactions
  // switch alone (docs/ux/reactions-and-emoji.md section 12).
  { id: "notifications", labelKey: "settings.section.notifications", icon: "bell" },
  { id: "folders", labelKey: "settings.section.folders", icon: "folder" },
  { id: "appearance", labelKey: "settings.section.appearance", icon: "appearance" },
  { id: "language", labelKey: "settings.language.title", icon: "globe" },
  { id: "media", labelKey: "settings.section.media", icon: "video" },
  { id: "about", labelKey: "settings.section.about", icon: "info-circle" },
];

/** The sections this build has. */
const SECTIONS = sectionsForBuild(ALL_SECTIONS, isDesktop());

/** A section's name in the current language. */
function sectionLabel(id: Section): string {
  const key = ALL_SECTIONS.find((s) => s.id === id)?.labelKey;
  return key === undefined ? "" : t(key);
}

/** The interface language in its own name: the Language row's trailing text. */
function currentLanguageOwnName(): string {
  return supportedLanguages().find((l) => l.code === currentLanguage())?.ownName ?? "";
}

function pageOf(s: string | undefined): Page | null {
  return settingsPageOf(
    s,
    SECTIONS.map((x) => x.id),
    // docs/ux/supporters.md section 2: none without a pinned release key (no
    // list can be verified).
    (page) => page !== "supporters" || pinnedReleaseKey() !== null,
  );
}

export default function Settings(): JSX.Element {
  const params = useParams<{ section?: string }>();
  const auth = useAuth();
  const profiles = useProfiles();
  // ADR-0075 (alignment M): whenever Settings opens, how the account is
  // protected is read again, which keeps this device's "phrase-protected"
  // flag in step with a phrase saved on another device.
  onMount(() => {
    const s = auth.state();
    const token = auth.identitySecrets()?.sessionToken ?? null;
    if (s.kind === "session" && token !== null) void refreshProtection(s.account.accountId, token);
  });

  // `/settings` (no section) shows the list alone on a narrow screen and
  // Profile beside it on a wide one.
  const page = (): Page | null => pageOf(params.section);
  const shown = (): Page => page() ?? "profile";
  // The list highlights the section a page belongs to.
  const highlighted = (): Section => sectionOf(shown());

  const username = (): string => {
    const s = auth.state();
    return s.kind === "session" ? s.account.username : "";
  };
  const displayName = (): string => profiles.ownProfile().displayName ?? "";

  return (
    <div class="lk-settings" data-open={page() === null ? "false" : "true"}>
      <nav class="lk-settings-nav" aria-label={t("nav.settings")}>
        <h1>{t("nav.settings")}</h1>
        <div class="lk-settings-me">
          <Avatar
            label={displayName().length > 0 ? displayName() : username()}
            id={username()}
            size="md"
            personKey={OWN_AVATAR_KEY}
          />
          <div>
            <div class="lk-settings-me-name">
              {displayName().length > 0 ? displayName() : username().length > 0 ? `@${username()}` : t("settings.me.guest")}
            </div>
            <Show when={displayName().length > 0 && username().length > 0}>
              <div class="lk-settings-me-user">@{username()}</div>
            </Show>
          </div>
        </div>
        {SECTIONS.map((s) => (
          <A
            href={paths.settingsSection(s.id)}
            classList={{ active: highlighted() === s.id && page() !== null }}
            activeClass=""
            inactiveClass=""
            // UX 17.5: the Devices entry carries the badge while a device
            // that joined the account has not been looked at.
            aria-label={
              s.id === "devices" && devicesNeedAttention()
                ? t("settings.devices.attention_a11y")
                : undefined
            }
          >
            <Icon name={s.icon} size={20} />
            <span>{t(s.labelKey)}</span>
            <Show when={s.id === "devices"}>
              <DevicesAttention />
            </Show>
            <Show when={s.id === "language"}>
              <span class="lk-settings-nav-trail">
                <bdi lang={currentLanguage()}>{currentLanguageOwnName()}</bdi>
              </span>
            </Show>
          </A>
        ))}
      </nav>
      <div class="lk-settings-body">
        <div class="lk-page lk-stack">
          {/* docs/ux/settings.md section 7: a page under a section names that
              section above its title at every width; a section itself goes
              back to the list on a narrow screen. */}
          <Show
            when={(() => {
              const p = shown();
              return isPageUnderSection(p) ? sectionOf(p) : null;
            })()}
            fallback={
              <A href={paths.settings} class="ghost small lk-narrow-only" style={{ "align-self": "flex-start" }}>
                <Icon name="chevron-back" size={20} />
                {t("nav.settings")}
              </A>
            }
          >
            {(section) => (
              <A
                href={paths.settingsSection(section())}
                class="ghost small lk-settings-back"
                style={{ "align-self": "flex-start" }}
                aria-label={t("settings.back_to_section", { section: sectionLabel(section()) })}
              >
                <Icon name="chevron-back" size={20} />
                {sectionLabel(section())}
              </A>
            )}
          </Show>
          <Show when={shown() === "profile"}>
            <Profile
              after={(guard) => (
                <>
                  <LogOutButton guard={guard} />
                  <DeleteAccountCard guard={guard} />
                </>
              )}
            />
          </Show>
          <Show when={shown() === "privacy"}>
            <WhoCanFindMeSection />
            <ShowCitySection />
            <PrivacyModerationRows />
            <YourDataCard />
          </Show>
          <Show when={shown() === "export"}>
            <ExportPage />
          </Show>
          <Show when={shown() === "devices"}>
            <DevicesSection />
          </Show>
          <Show when={shown() === "privacy-blocked"}>
            <BlockedPeopleList />
          </Show>
          <Show when={shown() === "privacy-reports"}>
            <YourReportsList />
          </Show>
          <Show when={shown() === "privacy-groups"}>
            <WhoCanFindMeList />
          </Show>
          <Show when={shown() === "privacy-contacts"}>
            <WhoCanFindMeContactsList />
          </Show>
          <Show when={shown() === "security"}>
            <SecuritySection />
          </Show>
          <Show when={shown() === "notifications"}>
            <Show when={isDesktop()} fallback={<BrowserNotificationsSection />}>
              <DesktopNotificationsSection />
            </Show>
          </Show>
          <Show when={shown() === "folders"}>
            <ChatFoldersSection />
          </Show>
          <Show when={shown() === "appearance"}>
            <AppearanceSection />
          </Show>
          <Show when={shown() === "language"}>
            <LanguageSection />
          </Show>
          <Show when={shown() === "translation"}>
            <TranslationSettingsSection />
          </Show>
          <Show when={shown() === "text-size"}>
            <TextSizeSection />
          </Show>
          <Show when={shown() === "media"}>
            <MediaSection />
          </Show>
          <Show when={shown() === "about"}>
            <AboutSection />
          </Show>
          <Show when={shown() === "supporters"}>
            <SupportersPage />
          </Show>
        </div>
      </div>
    </div>
  );
}

/**
 * Settings > Security > Password (docs/ux/identity-recovery.md 7.1): the
 * same form the step after a forgot-password route shows. The device proves
 * it holds the account's keys, so only the new password is typed.
 */
function PasswordCard(): JSX.Element {
  const auth = useAuth();
  const [open, setOpen] = createSignal(false);
  const [saved, setSaved] = createSignal(false);
  return (
    <Show when={auth.canReplacePassword()}>
      <section class="lk-card">
        <h2>{t("settings.password.title")}</h2>
        <p class="lk-card-desc">{t("settings.password.lede")}</p>
        <Show
          when={open()}
          fallback={
            <>
              <Show when={saved()}>
                <p class="form-info" role="status">
                  {t("recovery.new_password.saved")}
                </p>
              </Show>
              <button
                type="button"
                onClick={() => {
                  setSaved(false);
                  setOpen(true);
                }}
              >
                {t("settings.password.change")}
              </button>
            </>
          }
        >
          {/* UX 17.8: the form opens only after the current password, a
              passkey, or three words of the recovery phrase. */}
          <PasswordChangeGate onSkip={() => setOpen(false)} skipLabel={t("common.cancel")}>
            <NewPasswordForm
              onSaved={() => {
                setSaved(true);
                setOpen(false);
              }}
              onSkip={() => setOpen(false)}
              skipLabel={t("common.cancel")}
            />
          </PasswordChangeGate>
        </Show>
      </section>
    </Show>
  );
}

function SecuritySection(): JSX.Element {
  return (
    <>
      <div class="lk-page-head">
        <h1>{t("settings.section.security")}</h1>
        <p>{t("settings.security.lede")}</p>
      </div>
      {/* docs/ux/settings.md section 5: Protect your account, Password,
          Passkeys, Recovery. */}
      <ProtectionCard />
      <PasswordCard />
      <PasskeysSection />
      <Show when={isDesktop()}>
        <AntiCensorshipCard />
      </Show>
    </>
  );
}

/** Settings > Privacy, last: Your data (`docs/ux/settings.md` section 4). */
function YourDataCard(): JSX.Element {
  return (
    <section class="lk-card">
      <h2>{t("settings.data.title")}</h2>
      <div class="lk-card-row">
        <span class="lk-card-row-icon">
          <Icon name="database" size={20} />
        </span>
        <div class="lk-card-row-body">
          <span class="lk-card-row-title">{t("settings.data.export")}</span>
          <span class="lk-card-row-sub">{t("settings.data.row_sub")}</span>
        </div>
        <A href={paths.settingsSection("export")} class="lk-card-row-action">
          {t("common.open")}
        </A>
      </div>
    </section>
  );
}

function AppearanceSection(): JSX.Element {
  const options: ReadonlyArray<{ value: Theme; labelKey: string; icon: IconName }> = [
    { value: "system", labelKey: "settings.appearance.theme.system", icon: "display" },
    { value: "light", labelKey: "settings.appearance.theme.light", icon: "sun" },
    { value: "dark", labelKey: "settings.appearance.theme.dark", icon: "moon" },
  ];
  const background = useChatBackground();
  return (
    <>
      <div class="lk-page-head">
        <h1>{t("settings.section.appearance")}</h1>
        <p>{t("settings.appearance.lede")}</p>
      </div>
      {/* docs/ux/settings.md 7.1: a live chat in the chosen theme, text
          size and background, drawn with the timeline's own bubble markup
          and styles. The whole page follows the theme, so System is what it
          resolves to now. */}
      <section class="lk-card lk-appearance-preview" aria-hidden="true">
        <div class="lk-appearance-preview-chat" style={background.style()}>
          <ul class="lk-text-size-preview-list">
            <li class="lk-bubble-row incoming run-start run-end">
              <div class="lk-bubble incoming run-start run-end">
                <div class="lk-sender">{t("settings.appearance.preview.author")}</div>
                <div class="lk-bubble-text" dir="auto">{t("settings.appearance.preview.incoming")}</div>
                <div class="lk-bubble-meta">
                  <span>{previewTime(-3)}</span>
                </div>
              </div>
            </li>
            <li class="lk-bubble-row outgoing run-start run-end">
              <div class="lk-bubble outgoing run-start run-end">
                <div class="lk-bubble-text" dir="auto">{t("settings.appearance.preview.outgoing")}</div>
                <div class="lk-bubble-meta">
                  <span>{previewTime(-1)}</span>
                </div>
              </div>
            </li>
          </ul>
        </div>
      </section>
      <section class="lk-card">
        <h2>{t("settings.appearance.theme")}</h2>
        {/* docs/ux/settings.md section 7.1: three cards, each a miniature
            chat drawn in its own theme's tokens. */}
        <div class="lk-theme-cards" role="radiogroup" aria-label={t("settings.appearance.theme")}>
          {options.map((o) => (
            <label class="lk-theme-card" classList={{ selected: useTheme() === o.value }}>
              <input
                type="radio"
                name="theme"
                value={o.value}
                checked={useTheme() === o.value}
                onChange={() => setTheme(o.value)}
              />
              <span class="lk-theme-preview" aria-hidden="true">
                <Show when={o.value === "system"} fallback={<ThemeMiniChat scheme={o.value === "dark" ? "dark" : "light"} />}>
                  <ThemeMiniChat scheme="light" />
                  <ThemeMiniChat scheme="dark" />
                </Show>
              </span>
              <span class="lk-theme-card-label">
                <Icon name={o.icon} size={16} />
                {t(o.labelKey)}
              </span>
              <Show when={useTheme() === o.value}>
                <span class="lk-theme-check" aria-hidden="true">
                  <Icon name="checkmark" size={14} />
                </span>
              </Show>
            </label>
          ))}
        </div>
      </section>
      <ChatBackgroundCard />
      {/* docs/ux/text-size.md - below Theme, the current step trailing. */}
      <section class="lk-card">
        <div class="lk-card-row">
          <span class="lk-card-row-icon">
            <Icon name="text-size" size={20} />
          </span>
          <div class="lk-card-row-body">
            <span class="lk-card-row-title">{t("settings.text_size.title")}</span>
          </div>
          <A href={paths.settingsSection("text-size")} class="lk-card-row-action">
            {t(TEXT_SIZE_LABEL_KEY[useTextSize()])}
          </A>
        </div>
      </section>
      <QuickReactionCard />
    </>
  );
}

/** The preview bubbles' times: a few minutes before now, in the interface
 *  language's short time format. */
function previewTime(minutesAgo: number): string {
  return new Date(Date.now() + minutesAgo * 60_000).toLocaleTimeString(displayLocale(), {
    hour: "numeric",
    minute: "2-digit",
  });
}

const BACKGROUND_LABEL_KEY: Readonly<Record<Exclude<ChatBackgroundId, "photo">, string>> = {
  none: "settings.appearance.background.none",
  dots: "settings.appearance.background.dots",
  waves: "settings.appearance.background.waves",
  grid: "settings.appearance.background.grid",
  dawn: "settings.appearance.background.dawn",
  dusk: "settings.appearance.background.dusk",
  sea: "settings.appearance.background.sea",
};

/** docs/ux/settings.md 7.2 - Chat background: None, the six built-ins and
 *  the person's photo, as square tiles; the choice is this device's. */
function ChatBackgroundCard(): JSX.Element {
  const background = useChatBackground();
  const [error, setError] = createSignal(false);
  const [busy, setBusy] = createSignal(false);
  let input: HTMLInputElement | undefined;
  const ids: readonly Exclude<ChatBackgroundId, "photo">[] = ["none", ...BUILT_IN_BACKGROUNDS];
  async function onPicked(file: File | undefined): Promise<void> {
    if (file === undefined) return;
    setError(false);
    setBusy(true);
    try {
      await background.choosePhoto(file);
    } catch {
      setError(true);
    } finally {
      setBusy(false);
      if (input !== undefined) input.value = "";
    }
  }
  return (
    <section class="lk-card">
      <h2>{t("settings.appearance.background.title")}</h2>
      <div class="lk-bg-tiles" role="radiogroup" aria-label={t("settings.appearance.background.title")}>
        <For each={ids}>
          {(id) => (
            <button
              type="button"
              role="radio"
              class="lk-bg-tile"
              classList={{ selected: background.choice() === id, none: id === "none" }}
              aria-checked={background.choice() === id}
              aria-label={t(BACKGROUND_LABEL_KEY[id])}
              title={t(BACKGROUND_LABEL_KEY[id])}
              style={chatBackgroundStyle(id, resolvedDark())}
              onClick={() => background.choose(id)}
            >
              <Show when={background.choice() === id}>
                <span class="lk-theme-check" aria-hidden="true">
                  <Icon name="checkmark" size={14} />
                </span>
              </Show>
            </button>
          )}
        </For>
        <button
          type="button"
          role="radio"
          class="lk-bg-tile photo"
          classList={{ selected: background.choice() === "photo" }}
          aria-checked={background.choice() === "photo"}
          aria-label={t("settings.appearance.background.photo")}
          title={t("settings.appearance.background.photo")}
          disabled={busy()}
          style={background.photoUrl() === null ? {} : chatBackgroundStyle("photo", resolvedDark(), background.photoUrl())}
          onClick={() => {
            if (background.photoUrl() === null) input?.click();
            else background.choose("photo");
          }}
        >
          <Show when={background.photoUrl() === null}>
            <Icon name="photo" size={22} />
          </Show>
          <Show when={background.choice() === "photo"}>
            <span class="lk-theme-check" aria-hidden="true">
              <Icon name="checkmark" size={14} />
            </span>
          </Show>
        </button>
      </div>
      <input
        ref={input}
        type="file"
        accept="image/*"
        hidden
        onChange={(e) => void onPicked(e.currentTarget.files?.[0])}
      />
      <div class="lk-actions">
        <button type="button" disabled={busy()} onClick={() => input?.click()}>
          {t("settings.appearance.background.choose_photo")}
        </button>
        <Show when={background.photoUrl() !== null}>
          <button type="button" class="ghost" disabled={busy()} onClick={() => void background.removePhoto()}>
            {t("settings.appearance.background.remove_photo")}
          </button>
        </Show>
      </div>
      <Show when={error()}>
        <p class="form-error" role="alert">
          {t("settings.appearance.background.photo_error")}
        </p>
      </Show>
    </section>
  );
}

/** One miniature chat in a fixed colour scheme (`docs/ux/settings.md`
 *  7.1): the tokens resolve through `light-dark()` under the element's own
 *  `color-scheme`, so Light always draws light and Dark always dark. Text is
 *  drawn as bars, never letters. */
function ThemeMiniChat(props: { readonly scheme: "light" | "dark" }): JSX.Element {
  return (
    <span class="lk-mini-chat" data-scheme={props.scheme}>
      <span class="lk-mini-header">
        <span class="lk-mini-avatar" />
        <span class="lk-mini-bar lk-mini-name" />
      </span>
      <span class="lk-mini-messages">
        <span class="lk-mini-bubble in">
          <span class="lk-mini-bar" />
          <span class="lk-mini-bar short" />
        </span>
        <span class="lk-mini-bubble out">
          <span class="lk-mini-bar" />
        </span>
      </span>
      <span class="lk-mini-composer">
        <span class="lk-mini-bar" />
      </span>
    </span>
  );
}

/** `docs/ux/text-size.md` - the three steps as one choice, a preview above
 *  them drawn at the chosen step. A pick applies at once (no Save). */
function TextSizeSection(): JSX.Element {
  return (
    <>
      <div class="lk-page-head">
        <h1>{t("settings.text_size.title")}</h1>
      </div>
      <section class="lk-card lk-text-size-preview" aria-hidden="true">
        <ul class="lk-text-size-preview-list">
          <li class="lk-bubble-row incoming run-start run-end">
            <div class="lk-bubble incoming run-start run-end">
              <div class="lk-bubble-text" dir="auto">{t("settings.text_size.preview_incoming")}</div>
              <div class="lk-reactions">
                <span class="lk-reaction">
                  <span class="lk-reaction-emoji">{"\u{1F44D}"}</span>
                  <span class="lk-reaction-count">2</span>
                </span>
              </div>
            </div>
          </li>
          <li class="lk-bubble-row outgoing run-start run-end">
            <div class="lk-bubble outgoing run-start run-end">
              <div class="lk-bubble-text" dir="auto">{t("settings.text_size.preview_outgoing")}</div>
            </div>
          </li>
        </ul>
      </section>
      <section class="lk-card">
        <div class="lk-lang-list" role="radiogroup" aria-label={t("settings.text_size.title")}>
          <For each={TEXT_SIZES}>
            {(size) => (
              <button
                type="button"
                role="radio"
                class="lk-lang-row"
                aria-checked={useTextSize() === size}
                onClick={() => setTextSize(size)}
              >
                <span class="lk-lang-text">
                  <span class="lk-lang-title">{t(TEXT_SIZE_LABEL_KEY[size])}</span>
                </span>
                <span class="lk-lang-mark" aria-hidden="true">
                  <Show when={useTextSize() === size}>
                    <Icon name="checkmark" size={20} />
                  </Show>
                </span>
              </button>
            )}
          </For>
        </div>
      </section>
    </>
  );
}

/** `docs/ux/reactions-and-emoji.md` section 6 (D4) — Settings > Appearance >
 *  Quick reaction: the current emoji; a tap opens the picker in reaction
 *  mode, a pick saves (to the account, D3) and closes. */
function QuickReactionCard(): JSX.Element {
  const auth = useAuth();
  const [open, setOpen] = createSignal(false);
  const account = (): string | null => {
    const st = auth.state();
    return st.kind === "session" ? st.account.accountId : null;
  };
  return (
    <section class="lk-card" style={{ position: "relative" }}>
      <div class="lk-card-row">
        <span class="lk-card-row-icon" aria-hidden="true">
          <Icon name="thumbsup" size={20} />
        </span>
        <div class="lk-card-row-body">
          <span class="lk-card-row-title">{t("settings.appearance.quick_reaction")}</span>
          <span class="lk-card-row-sub">{t("settings.appearance.quick_reaction_sub")}</span>
        </div>
        <button
          type="button"
          class="lk-card-row-action"
          data-picker-toggle
          aria-label={t("settings.appearance.quick_reaction_change")}
          disabled={account() === null}
          onClick={() => setOpen(!open())}
        >
          {quickReactionOf(account())}
        </button>
      </div>
      <Show when={open()}>
        <EmojiPicker
          mode="reaction"
          onEmoji={(emoji) => {
            const a = account();
            if (a !== null) chooseQuickReaction(a, emoji);
          }}
          onClose={() => setOpen(false)}
          sessionToken={() => null}
          align="right"
        />
      </Show>
    </section>
  );
}

function LanguageSection(): JSX.Element {
  return (
    <>
      <div class="lk-page-head">
        <h1>{t("settings.language.title")}</h1>
      </div>
      <section class="lk-card">
        <LanguagePicker />
      </section>
      <section class="lk-card">
        <div class="lk-card-row">
          <span class="lk-card-row-icon">
            <Icon name="translate" size={20} />
          </span>
          <div class="lk-card-row-body">
            <span class="lk-card-row-title">{t("settings.translation.title")}</span>
          </div>
          <A href={paths.settingsSection("translation")} class="lk-card-row-action">
            {t("common.manage")}
          </A>
        </div>
      </section>
    </>
  );
}

function AboutSection(): JSX.Element {
  return (
    <>
      <div class="lk-page-head">
        <h1>{t("settings.section.about")}</h1>
        <p>{t("settings.about.lede_web")}</p>
      </div>
      <section class="lk-card">
        {/* docs/ux/beta-notice.md: first, so the protection claim below is
            read with the caveat. */}
        <BetaNoticeRow />
        {/* No row when the build names no real version (walk 7: "0.0.0"). */}
        <Show when={appVersion()}>
          {(version) => (
            <div class="lk-card-row">
              <span class="lk-card-row-icon">
                <Icon name="info-circle" size={20} />
              </span>
              <div class="lk-card-row-body">
                <span class="lk-card-row-title">{t("settings.about.version")}</span>
                <span class="lk-card-row-sub">{version()}</span>
              </div>
            </div>
          )}
        </Show>
        <div class="lk-card-row">
          <span class="lk-card-row-icon">
            <Icon name="heart" size={20} />
          </span>
          <div class="lk-card-row-body">
            <span class="lk-card-row-title">{t("settings.about.support")}</span>
          </div>
          <A href={paths.donations} class="lk-card-row-action">
            {t("common.open")}
          </A>
        </div>
        <div class="lk-card-row">
          <span class="lk-card-row-icon">
            <Icon name="doc-text" size={20} />
          </span>
          <div class="lk-card-row-body">
            <span class="lk-card-row-title">{t("settings.about.licence")}</span>
            <span class="lk-card-row-sub">{t("settings.about.licence_body", { licence: appLicense })}</span>
          </div>
        </div>
        <div class="lk-card-row">
          <span class="lk-card-row-icon">
            <Icon name="lock-shield" size={20} />
          </span>
          <div class="lk-card-row-body">
            <span class="lk-card-row-title">{t("settings.about.protection.title")}</span>
            <span class="lk-card-row-sub">{t("settings.about.protection.body")}</span>
          </div>
        </div>
        {/* docs/ux/supporters.md section 2.1: after "How Lakko protects you",
            only while a verified list with names is held. */}
        <SupportersRow />
        {/* docs/ux/faq.md section 3 and docs/ux/legal-pages.md section 2:
            each opens its page outside the app. */}
        <LegalAnchor page="faq" class="lk-card-row lk-card-row-link">
          <span class="lk-card-row-icon">
            <Icon name="info-circle" size={18} />
          </span>
          <span class="lk-card-row-body">
            <span class="lk-card-row-title">{t("settings.about.faq")}</span>
          </span>
        </LegalAnchor>
        <LegalAnchor page="terms" class="lk-card-row lk-card-row-link">
          <span class="lk-card-row-icon">
            <Icon name="book" size={18} />
          </span>
          <span class="lk-card-row-body">
            <span class="lk-card-row-title">{t("legal.terms_title")}</span>
          </span>
        </LegalAnchor>
        <LegalAnchor page="privacy" class="lk-card-row lk-card-row-link">
          <span class="lk-card-row-icon">
            <Icon name="shield" size={18} />
          </span>
          <span class="lk-card-row-body">
            <span class="lk-card-row-title">{t("legal.privacy_title")}</span>
          </span>
        </LegalAnchor>
        <div class="lk-card-row">
          <span class="lk-card-row-icon">
            <Icon name="globe" size={20} />
          </span>
          <div class="lk-card-row-body">
            <span class="lk-card-row-sub">{t("settings.about.city_data")}</span>
          </div>
        </div>
      </section>
      <Show when={showsShortcutList(isDesktop())}>
        <KeyboardShortcutsCard />
      </Show>
    </>
  );
}

/** Settings > Privacy: "Show my city to my other devices" (ADR-0080; per
 *  device, on by default). */
function ShowCitySection(): JSX.Element {
  return (
    <section class="lk-card">
      <div class="lk-card-row">
        <span class="lk-card-row-icon">
          <Icon name="location" size={20} />
        </span>
        <div class="lk-card-row-body">
          <span class="lk-card-row-title">{t("settings.privacy.show_city")}</span>
          <span class="lk-card-row-sub">{t("settings.privacy.show_city.sub")}</span>
        </div>
        <button
          type="button"
          role="switch"
          aria-checked={showCityToOwnDevices()}
          class="lk-card-row-action"
          classList={{ primary: showCityToOwnDevices() }}
          onClick={() => setShowCityToOwnDevices(!showCityToOwnDevices())}
        >
          {showCityToOwnDevices() ? t("common.on") : t("common.off")}
        </button>
      </div>
    </section>
  );
}

function MediaSection(): JSX.Element {
  return (
    <>
      <div class="lk-page-head">
        <h1>{t("settings.section.media")}</h1>
        <p>{t("settings.media.lede")}</p>
      </div>
      <section class="lk-card">
        <div class="lk-card-row">
          <span class="lk-card-row-icon">
            <Icon name="play-circle" size={20} />
          </span>
          <div class="lk-card-row-body">
            <span class="lk-card-row-title">{t("settings.media.autoplay_video_notes.title")}</span>
            <span class="lk-card-row-sub">{t("settings.media.autoplay_video_notes.sub")}</span>
          </div>
          <button
            type="button"
            role="switch"
            aria-checked={autoplayVideoNotes()}
            class="lk-card-row-action"
            classList={{ primary: autoplayVideoNotes() }}
            onClick={() => setAutoplayVideoNotes(!autoplayVideoNotes())}
          >
            {autoplayVideoNotes() ? t("common.on") : t("common.off")}
          </button>
        </div>
      </section>
    </>
  );
}
