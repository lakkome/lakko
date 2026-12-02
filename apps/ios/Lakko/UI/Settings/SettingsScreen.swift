// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

import SwiftUI

/// The Settings tab (`docs/ux/settings.md`): a grouped list of the sections
/// Profile (the header), Privacy, Security, Devices, Notifications, Chat
/// folders, Appearance, Language, Media and About (anti-censorship is a row
/// of Security). A row pushes its page onto the tab's stack;
/// the navigation bar's back control returns here.
struct SettingsScreen: View {
    let account: SessionAccount
    /// Push a route on the Settings stack.
    let onOpen: (TabRoute) -> Void
    let onForgetDevice: () -> Void

    /// What the Devices section needs (`docs/ux/settings.md` section 6).
    struct DevicesWiring {
        let removal: DeviceRemovalRunner
        let rotation: KeyRotationRunner?
        let onDeviceRemoved: (Data) -> Void
    }

    @ObservedObject private var authRepository: AuthRepository
    private let devices: DevicesWiring?

    /// ADR-0048 — the own name in the header updates when saved.
    @ObservedObject private var profiles = ProfileDirectory.shared
    /// ADR-0061 — the interface language; every catalog string here follows it.
    @ObservedObject private var l10n = Localization.shared
    @Environment(\.openURL) private var openURL
    /// ADR-0080 — the "Show my city to my other devices" switch.
    @ObservedObject private var deviceCards = DeviceCardCenter.shared
    /// ADR-0097 — the supporters list; fetched when About is shown.
    @ObservedObject private var supporters = SupportersListCenter.shared

    /// ADR-0075 — what protects the account: the status line and the rows
    /// of "Protect your account" (Security, first).
    private let accountProtection: AccountProtectionCenter?

    init(
        account: SessionAccount,
        authRepository: AuthRepository,
        accountProtection: AccountProtectionCenter? = nil,
        devices: DevicesWiring? = nil,
        onOpen: @escaping (TabRoute) -> Void,
        onForgetDevice: @escaping () -> Void
    ) {
        self.account = account
        self.authRepository = authRepository
        self.accountProtection = accountProtection
        self.devices = devices
        self.onOpen = onOpen
        self.onForgetDevice = onForgetDevice
    }
    /// ADR-0047 / UX spec section 3 — "Autoplay video notes", default OFF:
    /// autoplay downloads media, so it is the user's choice, per device.
    @AppStorage(MediaPrefs.autoplayKey) private var autoplayVideoNotes = false
    @AppStorage(AppearanceSetting.storageKey)
    private var appearanceRaw = AppearanceSetting.system.rawValue

    /// `docs/ux/text-size.md` — the chat text size, per device.
    @AppStorage(ChatTextSize.storageKey)
    private var chatTextSizeRaw = ChatTextSize.defaultStep.rawValue

    /// Reactions-and-emoji spec section 6 — the quick-reaction picker.
    @State private var choosingQuickReaction = false
    @ObservedObject private var quickReaction = QuickReactionSetting.shared
    /// Section 12 — the Reactions notification switch, mirrored for the view.
    @State private var reactionNotifications = ReactionNotificationPreference.isOn
    @State private var confirmingForget = false

    /// "1.2 (34)" from the bundle; the catalog's "unknown" when the bundle
    /// carries none.
    /// The signing date of the active translation update, in the
    /// interface locale.
    static func translationsDate(_ millis: Int64, locale: Locale) -> String {
        Date(timeIntervalSince1970: TimeInterval(millis) / 1000)
            .formatted(.dateTime.year().month(.abbreviated).day().locale(locale))
    }

    private var versionLabel: String {
        let info = Bundle.main.infoDictionary ?? [:]
        let short = (info["CFBundleShortVersionString"] as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let build = (info["CFBundleVersion"] as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        switch (short.isEmpty, build.isEmpty) {
        case (false, false): return short == build ? short : "\(short) (\(build))"
        case (false, true): return short
        case (true, false): return build
        case (true, true): return l10n.t("common.unknown")
        }
    }

    private var appearance: Binding<AppearanceSetting> {
        Binding(
            get: { AppearanceSetting(rawValue: appearanceRaw) ?? .system },
            set: { appearanceRaw = $0.rawValue }
        )
    }

    private var hasProfileName: Bool {
        !(profiles.ownProfile?.displayName?
            .trimmingCharacters(in: .whitespacesAndNewlines) ?? "").isEmpty
    }

    private var displayName: String {
        let name = profiles.ownProfile?.displayName?
            .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        if !name.isEmpty { return name }
        // docs/ux/profile-names.md section 4: an account with no name shows
        // `@username` (as web and Android do).
        if !account.username.isEmpty { return "@\(account.username)" }
        return l10n.t("settings.me.guest")
    }

    /// UX 17.5 — a tap on the new-device notification scrolls to Devices.
    @ObservedObject private var scrollRequest = SettingsScrollRequest.shared

    var body: some View {
        ScrollViewReader { proxy in
        List {
            Section {
                Button { onOpen(.profile) } label: {
                    // The name and the username on one line each, never
                    // broken mid-word: beside the avatar when they fit, under
                    // it in the narrow list column of a wide window (240 to
                    // 280 wide), shrunk a little and then shortened only if
                    // even that is too narrow.
                    ViewThatFits(in: .horizontal) {
                        HStack(spacing: 12) {
                            headerAvatar
                            headerNames.fixedSize(horizontal: true, vertical: false)
                            Spacer(minLength: 8)
                            headerChevron
                        }
                        VStack(alignment: .leading, spacing: 8) {
                            HStack {
                                headerAvatar
                                Spacer(minLength: 8)
                                headerChevron
                            }
                            headerNames
                        }
                    }
                    .padding(.vertical, 4)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .modifier(SettingsRowSelection(route: .profile))
                .accessibilityIdentifier("settings-profile")
            } header: {
                Text(l10n.t("settings.section.profile"))
            }

            // `docs/ux/who-can-find-me.md` section 2 — Privacy, after Profile.
            Section {
                row(l10n.t("who_can_find_me.title"), icon: .person2Gear, route: .whoCanFindMe) {
                    onOpen(.whoCanFindMe)
                }
                // ADR-0099 / UX 1.1, 2.3.
                row(l10n.t("block.list.title"), icon: .personCircleXmark, route: .blockedPeople) { onOpen(.blockedPeople) }
                row(l10n.t("report.list.title"), icon: .flag, route: .yourReports) { onOpen(.yourReports) }
                // ADR-0080 — per device, on by default.
                Toggle(isOn: Binding(
                    get: { deviceCards.showCity },
                    set: { deviceCards.setShowCity($0) }
                )) {
                    Label(l10n.t("settings.privacy.show_city"), icon: .location)
                        .foregroundStyle(Color.lakkoText)
                }
            } header: {
                Text(l10n.t("settings.section.privacy"))
            } footer: {
                Text(l10n.t("settings.privacy.show_city.sub"))
            }
            // `docs/ux/settings.md` section 4 — the last card of Privacy.
            Section(l10n.t("settings.data.title")) {
                subRow(
                    l10n.t("settings.data.export"), sub: l10n.t("settings.data.row_sub"), icon: .download
                ) { onOpen(.exportData) }
                    .modifier(SettingsRowSelection(route: .exportData))
                    .accessibilityIdentifier("settings-export-data")
            }

            // `docs/ux/settings.md` section 5 — Protect your account (every
            // way back in), then Password, Passkeys, Anti-censorship.
            if let accountProtection {
                Section(l10n.t("settings.section.security")) {
                    // UX 19.1 / 19.2 / 19.5 — its own view observes the
                    // centre, so this screen is not re-evaluated by it.
                    AccountProtectionSection(
                        center: accountProtection,
                        authRepository: authRepository,
                        hasUsername: !account.username.isEmpty,
                        onOpen: onOpen)
                }
            }
            Section {
                // Choosing a new password needs the login handle of a
                // username, so a guest account has no row.
                if !account.username.isEmpty {
                    row(l10n.t("settings.password.title"), icon: .lock, route: .password) { onOpen(.password) }
                }
                row(l10n.t("settings.passkeys.title"), icon: .passkey, route: .passkeys) { onOpen(.passkeys) }
                // `docs/ux/settings.md` — Anti-censorship sits in Security,
                // after Passkeys; there is no Network section.
                row(l10n.t("settings.anti_censorship.title"), icon: .networkShield, route: .antiCensorship) {
                    onOpen(.antiCensorship)
                }
            } header: {
                if accountProtection == nil { Text(l10n.t("settings.section.security")) }
            }
            // `docs/ux/settings.md` section 6 — the device list itself, then
            // Forget this device.
            Section {
                // The scroll target of a new-device notification: a List
                // scrolls only to a row, and this header has none of its own.
                Color.clear
                    .frame(height: 0)
                    .listRowInsets(EdgeInsets())
                    .listRowBackground(Color.clear)
                    .listRowSeparator(.hidden)
                    .accessibilityHidden(true)
                    .id(SettingsScrollRequest.devicesAnchor)
            } header: {
                VStack(alignment: .leading, spacing: 4) {
                    Text(l10n.t("settings.section.devices"))
                    Text(l10n.t("settings.devices.section_lede"))
                        .textCase(nil)
                        .font(.footnote)
                }
            }
            .environment(\.defaultMinListRowHeight, 0)
            if let devices {
                DevicesListContent(
                    authRepository: authRepository,
                    removal: devices.removal,
                    rotation: devices.rotation,
                    onAddDevice: { onOpen(.addDevice) },
                    onChangePassword: { onOpen(.password) },
                    onDeviceRemoved: devices.onDeviceRemoved,
                    scrollProxy: nil,
                    onForget: { confirmingForget = true })
            }
            // Reactions-and-emoji spec section 12 — one switch, on by
            // default, per device (the notification extension reads it too).
            Section {
                Toggle(isOn: Binding(
                    get: { reactionNotifications },
                    set: { reactionNotifications = $0; ReactionNotificationPreference.isOn = $0 }
                )) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(l10n.t("settings.notifications.reactions"))
                        Text(l10n.t("settings.notifications.reactions_sub"))
                            .font(.footnote)
                            .foregroundStyle(Color.lakkoTextMuted)
                    }
                }
                .tint(Color.lakkoAccent)
            } header: {
                Text(l10n.t("settings.section.notifications"))
            }

            // `docs/ux/chat-folders.md` section 4 — between Notifications
            // (not a section on this client) and Appearance.
            Section {
                row(l10n.t("settings.section.folders"), icon: .folder, route: .chatFolders(reorder: false)) { onOpen(.chatFolders(reorder: false)) }
            }

            Section {
                // `docs/ux/settings.md` section 7.1 (amended 2026-12-02) — a
                // live chat preview in the chosen theme, text size and
                // background, then the three smaller theme cards.
                AppearanceChatPreview(scale: ChatTextSize.from(stored: chatTextSizeRaw).factor)
                    .listRowInsets(EdgeInsets())
                Text(l10n.t("settings.appearance.lede"))
                    .font(.footnote)
                    .foregroundStyle(Color.lakkoTextMuted)
                VStack(alignment: .leading, spacing: 8) {
                    Text(l10n.t("settings.appearance.theme"))
                        .foregroundStyle(Color.lakkoText)
                    ThemePreviewCards(selection: appearance)
                }
                .padding(.vertical, 4)
                // `docs/ux/text-size.md` — below Theme, the current step as
                // trailing text; opening it shows the steps and a preview.
                Button { onOpen(.textSize) } label: {
                    HStack {
                        Label(l10n.t("settings.text_size.title"), icon: .textSize)
                            .foregroundStyle(Color.lakkoText)
                        Spacer()
                        Text(l10n.t(ChatTextSize.from(stored: chatTextSizeRaw).labelKey))
                            .foregroundStyle(Color.lakkoTextMuted)
                        LkIconView(.chevronForward, size: 14, relativeTo: .footnote)
                            .foregroundStyle(Color.lakkoTextMuted)
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .modifier(SettingsRowSelection(route: .textSize))
                .accessibilityIdentifier("settings-text-size")
                // Section 6 (D4) — the quick reaction: the current emoji,
                // tapping opens the picker; a pick saves and closes.
                Button { choosingQuickReaction = true } label: {
                    HStack {
                        Label(l10n.t("settings.appearance.quick_reaction"), icon: .thumbsup)
                            .foregroundStyle(Color.lakkoText)
                        Spacer()
                        Text(quickReaction.current).font(.title3)
                        LkIconView(.chevronForward, size: 14, relativeTo: .footnote)
                            .foregroundStyle(Color.lakkoTextMuted)
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
            } header: {
                Text(l10n.t("settings.section.appearance"))
            } footer: {
                Text(l10n.t("settings.appearance.quick_reaction_sub"))
            }
            // Section 7.2 — the chat background.
            Section(l10n.t("settings.appearance.background.title")) {
                ChatBackgroundPicker()
            }
            .sheet(isPresented: $choosingQuickReaction) {
                Group {
                    NavigationStack {
                        EmojiTab(onPick: { emoji in
                            quickReaction.choose(emoji)
                            choosingQuickReaction = false
                        })
                        .navigationTitle(l10n.t("settings.appearance.quick_reaction"))
                        .navigationBarTitleDisplayMode(.inline)
                        .toolbar {
                            ToolbarItem(placement: .topBarTrailing) {
                                Button(l10n.t("common.done")) { choosingQuickReaction = false }
                            }
                        }
                    }
                    .presentationDetents([.medium, .large])
                }
                .lakkoSheetWidth()
            }

            // UX spec `docs/ux/localization.md` section 1: a top-level row
            // after Appearance, trailing text = the current language in its
            // own name.
            Section {
                Button { onOpen(.language) } label: {
                    HStack {
                        Label(l10n.t("settings.language.title"), icon: .globe)
                            .foregroundStyle(Color.lakkoText)
                        Spacer()
                        Text(l10n.ownName(of: l10n.language))
                            .foregroundStyle(Color.lakkoTextMuted)
                        LkIconView(.chevronForward, size: 14, relativeTo: .footnote)
                            .foregroundStyle(Color.lakkoTextMuted)
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .modifier(SettingsRowSelection(route: .language))
            }

            Section {
                Toggle(isOn: $autoplayVideoNotes) {
                    Label(l10n.t("settings.media.autoplay_video_notes.title"), icon: .playCircle)
                }
            } header: {
                Text(l10n.t("settings.section.media"))
            } footer: {
                Text(l10n.t("settings.media.autoplay_video_notes.sub"))
            }


            Section(l10n.t("settings.section.about")) {
                // `docs/ux/beta-notice.md` section 4: first in About, so any
                // claim about protection is read with the caveat. Static
                // text, one accessibility element, not a button.
                Label {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(l10n.t(BetaNoticeBanner.titleKey))
                            .foregroundStyle(Color.lakkoText)
                        Text(l10n.t(BetaNoticeBanner.bodyKey))
                            .font(.footnote)
                            .foregroundStyle(Color.lakkoTextMuted)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                } icon: {
                    LkIconView(.infoCircle, size: 20)
                }
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(Text(
                    l10n.t(BetaNoticeBanner.titleKey) + ". " + l10n.t(BetaNoticeBanner.bodyKey)))
                HStack {
                    Label(l10n.t("settings.about.version"), icon: .infoCircle)
                        .foregroundStyle(Color.lakkoText)
                    Spacer()
                    Text(versionLabel)
                        .foregroundStyle(Color.lakkoTextMuted)
                }
                HStack {
                    Label(l10n.t("settings.about.licence"), icon: .docText)
                        .foregroundStyle(Color.lakkoText)
                    Spacer()
                    Text("AGPL-3.0-or-later")
                        .foregroundStyle(Color.lakkoTextMuted)
                }
                // docs/ux/donations.md section 4 — the app's own donations
                // screen (maintainer decision, 2026-11-16).
                row(l10n.t("settings.about.support"), icon: .heart, route: .donations) {
                    onOpen(.donations)
                }
                // The same row as web and Android, after the licence: static
                // text, one accessibility element.
                Label {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(l10n.t("settings.about.protection.title"))
                            .foregroundStyle(Color.lakkoText)
                        Text(l10n.t("settings.about.protection.body"))
                            .font(.footnote)
                            .foregroundStyle(Color.lakkoTextMuted)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                } icon: {
                    LkIconView(.lockShield, size: 20)
                }
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(Text(
                    l10n.t("settings.about.protection.title") + ". "
                        + l10n.t("settings.about.protection.body")))
                // ADR-0097 / `docs/ux/supporters.md` section 2.1 — only while
                // a checked list with at least one name is held.
                if supporters.showsRow {
                    row(l10n.t("settings.about.supporters"), icon: .star, route: .supporters) {
                        onOpen(.supporters)
                    }
                }
                // `docs/ux/faq.md` section 3 and `docs/ux/legal-pages.md`
                // section 2: the FAQ and the two legal pages, opened in the
                // system browser.
                if let url = FaqPage.url() {
                    row(l10n.t("settings.about.faq"), icon: .infoCircle) {
                        openURL(url)
                    }
                }
                ForEach([LegalPage.terms, LegalPage.privacy], id: \.path) { page in
                    if let url = page.url() {
                        row(l10n.t(page.titleKey), icon: .doc) {
                            openURL(url)
                        }
                    }
                }
                // ADR-0080 — the city database's attribution (CC BY 4.0).
                Text(l10n.t("settings.about.city_data"))
                    .font(.footnote)
                    .foregroundStyle(Color.lakkoTextMuted)
                // ADR-0061 section 5 — only while a signed translation
                // update is active (UX spec section 7).
                if let signedAt = l10n.translationsSignedAtMillis {
                    Text(l10n.t(
                        "settings.about.translations_updated",
                        texts: ["date": Self.translationsDate(signedAt, locale: l10n.locale)]
                    ))
                    .foregroundStyle(Color.lakkoTextMuted)
                }
            }

        }
        .listStyle(.insetGrouped)
        .onChange(of: scrollRequest.generation) { _, _ in scrollIfAsked(proxy) }
        .onAppear {
            scrollIfAsked(proxy)
        }
        }
        // Settings opened: the phrase-saved flag and the protection rows
        // follow the server. On the list, not on a row of it: a row with no
        // content still takes a row's height.
        .task { await accountProtection?.refresh() }
        .task { await supporters.aboutOpened() }
        // A UIKit-backed List keeps the mirroring it was built with when the
        // environment's layout direction flips under it (its glyphs come out
        // mirrored), so the list is rebuilt when the direction changes.
        .id(l10n.layoutDirection)
        .navigationTitle(l10n.t("nav.settings"))
        .navigationBarTitleDisplayMode(.large)
        .lakkoDialog(
            isPresented: $confirmingForget,
            title: l10n.t("settings.account.forget_device.title"),
            message: l10n.t("settings.account.forget_device.body_device")
        ) {
            [.danger(l10n.t("settings.account.forget_device.confirm"), perform: onForgetDevice), .cancel()]
        }
        // UX 17.5 — the device list is on this page now: opening it while
        // a device is pending is the acknowledgement.
        .onAppear { NewDeviceNoticeCenter.shared.beginVisit() }
        .onDisappear { NewDeviceNoticeCenter.shared.endVisit() }
    }

    /// Scroll to the asked-for place once, a moment after the list laid out.
    private func scrollIfAsked(_ proxy: ScrollViewProxy) {
        guard let target = scrollRequest.take() else { return }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) {
            // A little below the top, so the section header above the
            // target row shows under the navigation bar.
            withAnimation { proxy.scrollTo(target, anchor: UnitPoint(x: 0.5, y: 0.22)) }
        }
    }

    private var headerAvatar: some View {
        InitialsAvatar(
            name: displayName,
            // Hashed for the tint only; the id itself is never shown.
            identity: account.accountIdB64,
            size: 56,
            photo: .own
        )
    }

    private var headerNames: some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(displayName)
                .font(.headline)
                .foregroundStyle(Color.lakkoText)
                .lineLimit(1)
                .minimumScaleFactor(0.8)
            // docs/ux/profile-names.md section 4: with no profile name the
            // first line already is `@username`, so it is not repeated.
            if hasProfileName, !account.username.isEmpty {
                Text("@\(account.username)")
                    .font(.subheadline)
                    .foregroundStyle(Color.lakkoTextMuted)
                    .lineLimit(1)
                    .minimumScaleFactor(0.8)
                    .truncationMode(.middle)
            }
        }
    }

    private var headerChevron: some View {
        LkIconView(.chevronForward, size: 14, relativeTo: .footnote)
            .foregroundStyle(Color.lakkoTextMuted)
    }

    private func row(
        _ title: String, icon: LkIcon, route: TabRoute? = nil, action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            HStack {
                Label(title, icon: icon)
                    .foregroundStyle(Color.lakkoText)
                Spacer()
                LkIconView(.chevronForward, size: 14, relativeTo: .footnote)
                    .foregroundStyle(Color.lakkoTextMuted)
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .modifier(SettingsRowSelection(route: route))
    }
}

/// `docs/ux/navigation.md` section 9.2 — in a wide window the section shown
/// in the content column is drawn selected in the section list. Nothing is
/// selected while Profile is only the filler, or in a narrow window.
struct SettingsRowSelection: ViewModifier {
    let route: TabRoute?
    @Environment(\.lakkoSelectedSettingsRoute) private var selected

    func body(content: Content) -> some View {
        let isSelected = route != nil && route == selected
        content
            .listRowBackground(isSelected ? Color.lakkoSurfaceSelected : nil)
            .accessibilityAddTraits(isSelected ? .isSelected : [])
    }
}

extension SettingsScreen {
    /// A row with a line under its title and, optionally, a trailing word
    /// (Manage).
    func subRow(
        _ title: String, sub: String, icon: LkIcon, trailing: String? = nil,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            HStack(spacing: 12) {
                LkIconView(icon, size: 20)
                    .foregroundStyle(Color.lakkoAccent)
                VStack(alignment: .leading, spacing: 2) {
                    Text(title).foregroundStyle(Color.lakkoText)
                    Text(sub)
                        .font(.footnote)
                        .foregroundStyle(Color.lakkoTextMuted)
                        .fixedSize(horizontal: false, vertical: true)
                }
                Spacer(minLength: 8)
                if let trailing {
                    Text(trailing).foregroundStyle(Color.lakkoTextMuted)
                }
                LkIconView(.chevronForward, size: 14, relativeTo: .footnote)
                    .foregroundStyle(Color.lakkoTextMuted)
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }
}

/// `docs/ux/text-size.md` — the three steps as one choice with a check mark,
/// under a preview drawn at the selected step: an incoming bubble with a
/// reaction chip under it and an outgoing bubble. A choice applies at once.
struct TextSizeScreen: View {
    @Binding var raw: String
    @ObservedObject private var l10n = Localization.shared

    private var selected: ChatTextSize { ChatTextSize.from(stored: raw) }

    var body: some View {
        List {
            Section {
                TextSizePreview()
                    .environment(\.chatTextScale, selected.factor)
                    .listRowInsets(EdgeInsets(top: 12, leading: 12, bottom: 12, trailing: 12))
                    .accessibilityElement(children: .combine)
            }
            Section {
                ForEach(ChatTextSize.allCases) { step in
                    Button {
                        raw = step.rawValue
                    } label: {
                        HStack {
                            Text(l10n.t(step.labelKey)).foregroundStyle(Color.lakkoText)
                            Spacer()
                            if step == selected {
                                LkIconView(.checkmark, size: 20)
                                    .foregroundStyle(Color.lakkoAccent)
                            }
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityAddTraits(step == selected ? .isSelected : [])
                    .accessibilityIdentifier("text-size-\(step.rawValue)")
                }
            }
        }
    }
}

/// Settings > Appearance > Text size as a page of the Settings stack: the
/// navigation bar's back control returns to Settings (`docs/ux/settings.md`
/// section 7).
struct TextSizePage: View {
    @AppStorage(ChatTextSize.storageKey)
    private var raw = ChatTextSize.defaultStep.rawValue
    @ObservedObject private var l10n = Localization.shared

    var body: some View {
        TextSizeScreen(raw: $raw)
            .navigationTitle(l10n.t("settings.text_size.title"))
            .navigationBarTitleDisplayMode(.inline)
    }
}

/// The two bubbles of the preview, drawn with the chat's own fonts and chip.
private struct TextSizePreview: View {
    @ObservedObject private var l10n = Localization.shared

    var body: some View {
        VStack(spacing: 10) {
            VStack(alignment: .leading, spacing: 4) {
                bubble(l10n.t("settings.text_size.preview_incoming"), outgoing: false)
                ReactionChipLabel(emoji: "👍", content: .count(1.formatted(.number.locale(l10n.locale))))
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            bubble(l10n.t("settings.text_size.preview_outgoing"), outgoing: true)
                .frame(maxWidth: .infinity, alignment: .trailing)
        }
    }

    private func bubble(_ text: String, outgoing: Bool) -> some View {
        Text(text)
            .chatFont(.body)
            .padding(.vertical, 8)
            .padding(.horizontal, 12)
            .background(outgoing ? Color.lakkoAccent : Color.lakkoSurfaceSunken)
            .foregroundStyle(outgoing ? Color.lakkoAccentForeground : Color.lakkoText)
            .clipShape(RoundedRectangle(cornerRadius: LakkoRadius.bubble, style: .continuous))
    }
}

/// A place on the Settings list another screen asks to be shown (UX 17.5: the
/// new-device notification lands on Devices). Taken once by the list.
@MainActor
final class SettingsScrollRequest: ObservableObject {
    static let shared = SettingsScrollRequest()
    static let devicesAnchor = "settings-devices"

    @Published private(set) var generation = 0
    private var pending: String?

    func ask(_ anchor: String) {
        pending = anchor
        generation &+= 1
    }

    func take() -> String? {
        defer { pending = nil }
        return pending
    }
}
