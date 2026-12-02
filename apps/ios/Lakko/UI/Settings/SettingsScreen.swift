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

    /// What this screen draws (`docs/ux/navigation.md` 9.2, Settings row).
    enum Mode: Equatable {
        /// Every section, one under another: a narrow window.
        case all
        /// The profile header and one row per section: the wide list column.
        case index
        /// One section, titled by its name: the wide content column.
        case section(SettingsSectionId)
    }

    private let mode: Mode
    /// UX 17.5 — the Devices row of the section list carries the badge.
    @ObservedObject private var deviceNotice = NewDeviceNoticeCenter.shared

    init(
        account: SessionAccount,
        authRepository: AuthRepository,
        accountProtection: AccountProtectionCenter? = nil,
        devices: DevicesWiring? = nil,
        mode: Mode = .all,
        onOpen: @escaping (TabRoute) -> Void,
        onForgetDevice: @escaping () -> Void
    ) {
        self.mode = mode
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
            if mode == .index {
                indexRows
            } else {
                if mode == .all { profileSection }
                if shows(.privacy) { privacySections }
                if shows(.security) { securitySections }
                if shows(.devices) { devicesSections }
                if shows(.notifications) { notificationsSection }
                if shows(.folders) { foldersSection }
                if shows(.appearance) { appearanceSections }
                if shows(.language) { languageSection }
                if shows(.media) { mediaSection }
                if shows(.about) { aboutSection }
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
        .navigationTitle(navigationTitle)
        .navigationBarTitleDisplayMode(.large)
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
        .lakkoDialog(
            isPresented: $confirmingForget,
            title: l10n.t("settings.account.forget_device.title"),
            message: l10n.t("settings.account.forget_device.body_device")
        ) {
            [.danger(l10n.t("settings.account.forget_device.confirm"), perform: onForgetDevice), .cancel()]
        }
        // UX 17.5 — the device list is on this page: opening it while a
        // device is pending is the acknowledgement (not the section list).
        .onAppear { if shows(.devices) { NewDeviceNoticeCenter.shared.beginVisit() } }
        .onDisappear { if shows(.devices) { NewDeviceNoticeCenter.shared.endVisit() } }
    }

    /// Whether `section`'s rows are drawn: all of them in a narrow window,
    /// the chosen one in the wide content column.
    private func shows(_ section: SettingsSectionId) -> Bool {
        mode == .all || mode == .section(section)
    }

    /// A section shown alone is titled by the navigation bar, so its own
    /// header is not repeated.
    private var titled: Bool { mode == .all }

    private var navigationTitle: String {
        if case .section(let section) = mode { return l10n.t(section.titleKey) }
        return l10n.t("nav.settings")
    }

    /// `docs/ux/navigation.md` 9.2 — the list column of a wide window: the
    /// profile header and the sections; the chosen one opens beside it and
    /// is drawn selected.
    @ViewBuilder private var indexRows: some View {
        Section {
            profileHeaderButton
        }
        Section {
            ForEach(SettingsSectionId.allCases.filter { $0 != .profile }, id: \.self) { section in
                Button { onOpen(section.route) } label: {
                    HStack(spacing: 12) {
                        Label {
                            // One line: a long name ("Конфиденциальность")
                            // shrinks a little rather than breaking mid-word.
                            Text(l10n.t(section.titleKey))
                                .lineLimit(1)
                                .minimumScaleFactor(0.75)
                        } icon: {
                            LkIconView(section.icon, size: 20)
                        }
                        .foregroundStyle(Color.lakkoText)
                        .layoutPriority(1)
                        Spacer(minLength: 4)
                        if section == .devices, deviceNotice.badgeVisible {
                            NewDeviceAttentionBadge()
                        }
                        if section == .language {
                            // Smaller than the title, so both fit the
                            // 280-wide column without shrinking the title.
                            Text(l10n.ownName(of: l10n.language))
                                .font(.subheadline)
                                .lineLimit(1)
                                .fixedSize()
                                .foregroundStyle(Color.lakkoTextMuted)
                        }
                        // No chevron: a sidebar row opens beside the list
                        // (as on web), and the name needs the width.
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .modifier(SettingsRowSelection(route: section.route))
                .accessibilityLabel(
                    section == .devices && deviceNotice.badgeVisible
                        ? l10n.t("settings.devices.attention_a11y") : l10n.t(section.titleKey))
                .accessibilityIdentifier("settings-section-\(section.rawValue)")
            }
        }
    }

    private var profileHeaderButton: some View {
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
    }

    @ViewBuilder private var profileSection: some View {
        Section {
            profileHeaderButton
        } header: {
            Text(l10n.t("settings.section.profile"))
        }
    }

    // `docs/ux/who-can-find-me.md` section 2 — Privacy, after Profile.
    @ViewBuilder private var privacySections: some View {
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
            if titled { Text(l10n.t("settings.section.privacy")) }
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
    }

    // `docs/ux/settings.md` section 5 — Protect your account (every way back
    // in), then Password, Passkeys, Anti-censorship.
    @ViewBuilder private var securitySections: some View {
        if let accountProtection {
            Section {
                // UX 19.1 / 19.2 / 19.5 — its own view observes the
                // centre, so this screen is not re-evaluated by it.
                AccountProtectionSection(
                    center: accountProtection,
                    authRepository: authRepository,
                    hasUsername: !account.username.isEmpty,
                    onOpen: onOpen)
            } header: {
                if titled { Text(l10n.t("settings.section.security")) }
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
            // The scroll target of a new-device notification (one list
            // only): the last row before Devices, scrolled to the top.
            .id(SettingsScrollRequest.devicesAnchor)
        } header: {
            if titled, accountProtection == nil { Text(l10n.t("settings.section.security")) }
        }
    }

    // `docs/ux/settings.md` section 6 — the device list itself, with Forget
    // on this device's row.
    @ViewBuilder private var devicesSections: some View {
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
            // The title and lede sit in the list's first header: an empty
            // section of their own left a band before "This device".
            .environment(\.lakkoDevicesLead, DevicesLead(
                title: titled ? l10n.t("settings.section.devices") : nil,
                lede: l10n.t("settings.devices.section_lede")))
        }
    }

    // Reactions-and-emoji spec section 12 — one switch, on by default, per
    // device (the notification extension reads it too).
    @ViewBuilder private var notificationsSection: some View {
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
            if titled { Text(l10n.t("settings.section.notifications")) }
        }
    }

    // `docs/ux/chat-folders.md` section 4 — between Notifications and
    // Appearance.
    @ViewBuilder private var foldersSection: some View {
        Section {
            row(l10n.t("settings.section.folders"), icon: .folder, route: .chatFolders(reorder: false)) { onOpen(.chatFolders(reorder: false)) }
        }
    }

    @ViewBuilder private var appearanceSections: some View {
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
            if titled { Text(l10n.t("settings.section.appearance")) }
        } footer: {
            Text(l10n.t("settings.appearance.quick_reaction_sub"))
        }
        // Section 7.2 — the chat background.
        Section(l10n.t("settings.appearance.background.title")) {
            ChatBackgroundPicker()
        }
    }

    // UX spec `docs/ux/localization.md` section 1: a top-level row after
    // Appearance, trailing text = the current language in its own name.
    @ViewBuilder private var languageSection: some View {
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
    }

    @ViewBuilder private var mediaSection: some View {
        Section {
            Toggle(isOn: $autoplayVideoNotes) {
                Label {
                    // Two lines rather than a word cut in the middle
                    // ("Автовоспроизведение").
                    Text(l10n.t("settings.media.autoplay_video_notes.title"))
                        .lineLimit(2)
                        .minimumScaleFactor(0.8)
                } icon: {
                    LkIconView(.playCircle, size: 20)
                }
            }
        } header: {
            if titled { Text(l10n.t("settings.section.media")) }
        } footer: {
            Text(l10n.t("settings.media.autoplay_video_notes.sub"))
        }
    }

    /// `docs/ux/settings.md` section 7.3 — About's rows in the order every
    /// client draws them (``SettingsAboutRow/order``).
    @ViewBuilder private var aboutSection: some View {
        Section {
            ForEach(SettingsAboutRow.order, id: \.self) { item in
                aboutRow(item)
            }
        } header: {
            if titled { Text(l10n.t("settings.section.about")) }
        }
    }

    @ViewBuilder private func aboutRow(_ item: SettingsAboutRow) -> some View {
        switch item {
        case .betaNotice:
            // `docs/ux/beta-notice.md` section 4: first in About, so any
            // claim about protection is read with the caveat. Static text,
            // one accessibility element, not a button.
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
        case .version:
            HStack {
                Label(l10n.t("settings.about.version"), icon: .infoCircle)
                    .foregroundStyle(Color.lakkoText)
                Spacer()
                Text(versionLabel)
                    .foregroundStyle(Color.lakkoTextMuted)
            }
        case .translationsUpdated:
            // ADR-0061 section 5 — only while a signed translation update is
            // active (UX spec section 7).
            if let signedAt = l10n.translationsSignedAtMillis {
                Text(l10n.t(
                    "settings.about.translations_updated",
                    texts: ["date": Self.translationsDate(signedAt, locale: l10n.locale)]
                ))
                .foregroundStyle(Color.lakkoTextMuted)
            }
        case .support:
            // docs/ux/donations.md section 4 — the app's own donations
            // screen (maintainer decision, 2026-11-16).
            row(l10n.t("settings.about.support"), icon: .heart, route: .donations) {
                onOpen(.donations)
            }
        case .licence:
            HStack {
                Label(l10n.t("settings.about.licence"), icon: .docText)
                    .foregroundStyle(Color.lakkoText)
                Spacer()
                Text("AGPL-3.0-or-later")
                    .foregroundStyle(Color.lakkoTextMuted)
            }
        case .protection:
            // Static text, one accessibility element.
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
        case .supporters:
            // ADR-0097 / `docs/ux/supporters.md` section 2.1 — only while a
            // checked list with at least one name is held.
            if supporters.showsRow {
                row(l10n.t("settings.about.supporters"), icon: .star, route: .supporters) {
                    onOpen(.supporters)
                }
            }
        case .faq:
            // `docs/ux/faq.md` section 3, opened in the system browser.
            if let url = FaqPage.url() {
                row(l10n.t("settings.about.faq"), icon: .infoCircle) {
                    openURL(url)
                }
            }
        case .terms:
            // `docs/ux/legal-pages.md` section 2.
            if let url = LegalPage.terms.url() {
                row(l10n.t(LegalPage.terms.titleKey), icon: .doc) { openURL(url) }
            }
        case .privacyPolicy:
            if let url = LegalPage.privacy.url() {
                row(l10n.t(LegalPage.privacy.titleKey), icon: .doc) { openURL(url) }
            }
        case .cityData:
            // ADR-0080 — the city database's attribution (CC BY 4.0).
            Text(l10n.t("settings.about.city_data"))
                .font(.footnote)
                .foregroundStyle(Color.lakkoTextMuted)
        }
    }

    /// Scroll to the asked-for place once, a moment after the list laid out.
    private func scrollIfAsked(_ proxy: ScrollViewProxy) {
        guard let target = scrollRequest.take() else { return }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) {
            // The row before Devices at the top: the Devices header and its
            // list follow right under it.
            withAnimation { proxy.scrollTo(target, anchor: .top) }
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

/// The sections of Settings, in order (`docs/ux/settings.md` section 1).
enum SettingsSectionId: String, CaseIterable, Hashable {
    case profile, privacy, security, devices, notifications, folders, appearance, language, media, about

    var titleKey: String {
        switch self {
        case .profile: return "settings.section.profile"
        case .privacy: return "settings.section.privacy"
        case .security: return "settings.section.security"
        case .devices: return "settings.section.devices"
        case .notifications: return "settings.section.notifications"
        case .folders: return "settings.section.folders"
        case .appearance: return "settings.section.appearance"
        case .language: return "settings.language.title"
        case .media: return "settings.section.media"
        case .about: return "settings.section.about"
        }
    }

    /// The icon of its row in the wide section list (web's icons).
    var icon: LkIcon {
        switch self {
        case .profile: return .personSquare
        case .privacy: return .eye
        case .security: return .shield
        case .devices: return .devices
        case .notifications: return .bell
        case .folders: return .folder
        case .appearance: return .appearance
        case .language: return .globe
        case .media: return .video
        case .about: return .infoCircle
        }
    }

    /// What its row in the wide section list opens: Profile, Chat folders
    /// and Language are pages of their own, the others one section.
    var route: TabRoute {
        switch self {
        case .profile: return .profile
        case .folders: return .chatFolders(reorder: false)
        case .language: return .language
        default: return .settingsSection(self)
        }
    }

    /// The section a Settings route belongs to: the section itself, or the
    /// one a page is opened from. `nil` for a route outside Settings.
    static func of(_ route: TabRoute?) -> SettingsSectionId? {
        guard let route else { return nil }
        switch route {
        case .settingsSection(let section): return section
        case .profile: return .profile
        case .whoCanFindMe, .blockedPeople, .yourReports, .exportData: return .privacy
        case .password, .passkeys, .antiCensorship, .recoveryEmail, .savePhrase, .authenticator:
            return .security
        case .addDevice: return .devices
        case .chatFolders: return .folders
        case .textSize: return .appearance
        case .language: return .language
        case .donations, .supporters: return .about
        default: return nil
        }
    }

    /// `docs/ux/settings.md` section 7 — the section a page is opened from,
    /// which its back control names; `nil` for a section itself.
    static func parent(of route: TabRoute) -> SettingsSectionId? {
        guard let section = of(route), section.route != route else { return nil }
        return section
    }
}

/// The rows of Settings > About.
enum SettingsAboutRow: Hashable {
    case betaNotice, version, translationsUpdated, support, licence, protection, supporters, faq, terms,
         privacyPolicy, cityData

    /// `docs/ux/settings.md` section 7.3 — the order every client draws
    /// (a row a client lacks is left out).
    static let order: [SettingsAboutRow] = [
        .betaNotice, .version, .translationsUpdated, .support, .licence, .protection, .supporters,
        .faq, .terms, .privacyPolicy, .cityData,
    ]
}

/// `docs/ux/settings.md` section 7 — a page opened from a Settings section,
/// in a wide window where the section list is beside it: a text button
/// "‹ Section" in place of the bare back icon. A phone keeps the navigation
/// bar's own back control. `action` `nil` pops this page.
struct SettingsSectionBack: ViewModifier {
    let titleKey: String?
    var action: (() -> Void)? = nil
    @Environment(\.lakkoWideWindow) private var wide
    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var l10n = Localization.shared

    func body(content: Content) -> some View {
        if wide, let titleKey {
            let title = l10n.t(titleKey)
            content
                .navigationBarBackButtonHidden(true)
                .toolbar {
                    ToolbarItem(placement: .topBarLeading) {
                        Button {
                            if let action { action() } else { dismiss() }
                        } label: {
                            HStack(spacing: 4) {
                                LkIconView(.chevronBack, size: 17, relativeTo: .body)
                                Text(title).lineLimit(1)
                            }
                        }
                        .foregroundStyle(Color.lakkoAccent)
                        .accessibilityLabel(l10n.t("settings.back_to_section", texts: ["section": title]))
                        .accessibilityIdentifier("settings-section-back")
                    }
                }
        } else {
            content
        }
    }
}
