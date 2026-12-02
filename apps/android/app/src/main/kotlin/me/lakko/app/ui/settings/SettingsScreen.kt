// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.ui.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.lakko.app.l10n.t
import me.lakko.app.ui.auth.LegalPages
import me.lakko.app.ui.components.openInSystemBrowser
import me.lakko.app.push.NOTIFICATIONS_OFF_NOTICE_KEY
import me.lakko.app.push.NOTIFICATIONS_OFF_TITLE_KEY
import me.lakko.app.ui.chat.AutoplayVideoNotesSetting
import me.lakko.app.ui.components.LakkoAvatar
import me.lakko.app.ui.theme.ThemeMode
import me.lakko.app.ui.theme.ThemePreference
import me.lakko.app.ui.components.LakkoDialog
import me.lakko.app.ui.components.LakkoDialogAction
import me.lakko.app.ui.components.LakkoDialogTone
import me.lakko.app.R
import me.lakko.app.ui.components.LkIcon
import me.lakko.app.ui.components.LkIconSize

/**
 * The sections of Settings, in order (`docs/ux/settings.md` section 1). The
 * screen draws them in this order; there is no Account section.
 */
public enum class SettingsSection(public val titleKey: String) {
    PROFILE("settings.section.profile"),
    PRIVACY("settings.section.privacy"),
    SECURITY("settings.section.security"),
    DEVICES("settings.section.devices"),
    NOTIFICATIONS("settings.section.notifications"),
    CHAT_FOLDERS("settings.section.folders"),
    APPEARANCE("settings.section.appearance"),
    LANGUAGE("settings.language.title"),
    MEDIA("settings.section.media"),
    ABOUT("settings.section.about"),
}

/**
 * What [SettingsScreen] draws (`docs/ux/navigation.md` 9.2, Settings row):
 * every section in one list (a narrow window), the section list alone (the
 * list column of a wide window), or one section (the wide content column).
 */
public sealed interface SettingsScreenMode {
    /** Every section, one under another: a narrow window. */
    public data object All : SettingsScreenMode

    /** The profile header and one row per section: the wide list column. */
    public data object Index : SettingsScreenMode

    /** One section, titled by its name: the wide content column. */
    public data class Section(val section: SettingsSection) : SettingsScreenMode
}

/**
 * A section another screen asked to be scrolled into view (the new-device
 * notification and Recovery open Settings > Devices). Consumed once.
 */
public object SettingsSectionRequest {
    private val mutable = kotlinx.coroutines.flow.MutableStateFlow<SettingsSection?>(null)
    public val requested: kotlinx.coroutines.flow.StateFlow<SettingsSection?> = mutable

    public fun request(section: SettingsSection) {
        mutable.value = section
    }

    public fun consume() {
        mutable.value = null
    }
}

/**
 * The Settings tab — `docs/ux/settings.md`.
 *
 * One list of the ten sections in order: Profile (the header row opens the
 * profile page, which holds Log out and Delete account), Privacy (with Your
 * data > Export my data), Security (Protect your account first, Password,
 * Passkeys, Anti-censorship), Devices (the device list itself, with Forget
 * on this device's row), Notifications, Chat folders, Appearance (theme
 * previews), Language, Media and About.
 */
@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
public fun SettingsScreen(
    displayName: String?,
    /** ADR-0084 — the own profile photo for the header, or `null`. */
    ownAvatar: me.lakko.app.profile.AvatarRefs? = null,
    username: String?,
    onOpenProfile: () -> Unit,
    onOpenPasskeys: () -> Unit,
    /** Security -> Password: choose a new password from this device. */
    onOpenPassword: () -> Unit = {},
    onOpenAntiCensorship: () -> Unit,
    onOpenLanguage: () -> Unit,
    /** docs/ux/text-size.md — Settings > Appearance > Text size. */
    onOpenTextSize: () -> Unit = {},
    onForgetDevice: () -> Unit,
    /** Settings > Devices — the device list drawn inline (section 6); it
     *  is handed what "Forget" on this device's row runs. */
    devices: @Composable (requestForget: () -> Unit) -> Unit = {},
    modifier: Modifier = Modifier,
    /** docs/ux/chat-folders.md section 4. */
    onOpenChatFolders: () -> Unit = {},
    /** `docs/ux/who-can-find-me.md` section 2 — Settings > Privacy. */
    onOpenWhoCanFindMe: () -> Unit = {},
    /** ADR-0099 — Settings > Privacy > Blocked people. */
    onOpenBlockedPeople: () -> Unit = {},
    /** ADR-0099 — Settings > Privacy > Your reports. */
    onOpenYourReports: () -> Unit = {},
    /** `docs/ux/settings.md` section 4 — Privacy > Your data > Export my data. */
    onOpenExport: () -> Unit = {},
    /** ADR-0075 / UX 19.1 — Security > Protect your account (status line,
     *  recovery email, recovery phrase, passkey). */
    accountProtection: @Composable () -> Unit = {},
    /** reactions-and-emoji D3 / D4 — Appearance > Quick reaction. */
    onSetQuickReaction: (String) -> Unit = {},
    /** docs/ux/donations.md section 4 — About > Support Lakko. */
    onOpenSupport: () -> Unit = {},
    /** `docs/ux/supporters.md` section 2.1 — About > Supporters. */
    onOpenSupporters: () -> Unit = {},
    /** What this screen draws; see [SettingsScreenMode]. */
    screenMode: SettingsScreenMode = SettingsScreenMode.All,
    /** [SettingsScreenMode.Index]: a section row was pressed. */
    onOpenSection: (SettingsSection) -> Unit = {},
    /** [SettingsScreenMode.Section]: the back icon's action when the page
     *  covers something (a narrow window); `null` draws none. */
    onBack: (() -> Unit)? = null,
) {
    val mode by ThemePreference.mode.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // `docs/ux/supporters.md` section 2.1: About is shown with Settings, so
    // the list is fetched when Settings is (dormant with no release key).
    val supporters = remember(context) { me.lakko.app.updates.SupportersListController.get(context) }
    val supportersState by supporters.state.collectAsStateWithLifecycle()
    androidx.compose.runtime.LaunchedEffect(supporters) { supporters.refresh() }
    // docs/ux/calls.md section 2.1 — whether a wake can reach this phone at
    // all. Read every time Settings is resumed, never cached at process start:
    // the row below sends the person to system settings, so the state they
    // come back to is precisely the one a cached read would still be wrong
    // about. Starts `true` so the notice does not flash before the first read.
    var notificationsEnabled by remember { mutableStateOf(true) }
    LifecycleResumeEffect(Unit) {
        notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        onPauseOrDispose { }
    }
    // UX 17.5 — the device list is part of this screen now, so showing it
    // is what counts as having seen a new device (not the section list).
    val showsDevices = screenMode == SettingsScreenMode.All ||
        screenMode == SettingsScreenMode.Section(SettingsSection.DEVICES)
    if (showsDevices) me.lakko.app.ui.devices.DevicesSeenWhileShown()
    // A section shown alone is titled by the top bar, not by its label.
    val titled = screenMode == SettingsScreenMode.All
    val sections = when (screenMode) {
        SettingsScreenMode.All, SettingsScreenMode.Index -> SettingsSection.entries
        is SettingsScreenMode.Section -> listOf(screenMode.section)
    }
    // navigation.md 9.4 — kept across a width change (the list may move).
    var confirmingForget by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val headerName = displayName?.takeIf { it.isNotBlank() }
        ?: username?.let { "@$it" }
        ?: t("settings.me.guest")
    val devicesAnchor = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
    val securityAnchor = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
    val requested by SettingsSectionRequest.requested.collectAsStateWithLifecycle()
    androidx.compose.runtime.LaunchedEffect(requested) {
        when (requested) {
            SettingsSection.DEVICES -> devicesAnchor.bringIntoView()
            SettingsSection.SECURITY -> securityAnchor.bringIntoView()
            else -> return@LaunchedEffect
        }
        SettingsSectionRequest.consume()
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {
                    Text(if (screenMode is SettingsScreenMode.Section) t(screenMode.section.titleKey) else t("nav.settings"))
                },
                navigationIcon = {
                    if (screenMode is SettingsScreenMode.Section && onBack != null) {
                        me.lakko.app.ui.shell.LakkoBackButton(onClick = onBack)
                    }
                },
            )
        },
    ) { padding ->
        // The wide layout's Settings list column can be as narrow as 240
        // (navigation.md 9.2); the theme cards and the background tiles
        // wrap or shrink with it.
        // A long word ("Автовоспроизведение") is hyphenated rather than cut
        // in the middle (`docs/ux/settings.md`).
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.material3.LocalTextStyle provides
                androidx.compose.material3.LocalTextStyle.current.copy(
                    hyphens = settingsHyphens,
                    lineBreak = androidx.compose.ui.text.style.LineBreak.Paragraph,
                ),
        ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState()),
        ) {
            if (screenMode == SettingsScreenMode.Index) {
                SettingsIndex(headerName, username, ownAvatar, onOpenProfile, onOpenSection)
            } else for (section in sections) {
                when (section) {
                    SettingsSection.PROFILE -> ProfileHeader(headerName, username, ownAvatar, onOpenProfile)
                    SettingsSection.PRIVACY -> {
                        if (titled) SectionLabel(t(section.titleKey))
                        SettingsRow(t("who_can_find_me.title"), R.drawable.ic_lk_person_2_gear, onOpenWhoCanFindMe, route = SettingsSectionRoutes.WHO_CAN_FIND_ME)
                        ShowCityRow()
                        SettingsRow(t("block.list.title"), R.drawable.ic_lk_nosign, onOpenBlockedPeople, route = SettingsSectionRoutes.BLOCKED_PEOPLE)
                        SettingsRow(t("report.list.title"), R.drawable.ic_lk_flag, onOpenYourReports, route = SettingsSectionRoutes.YOUR_REPORTS)
                        SubLabel(t("settings.data.title"))
                        SettingsRow(
                            t("settings.data.export"),
                            R.drawable.ic_lk_download,
                            onOpenExport,
                            supporting = t("settings.data.row_sub"),
                            route = SettingsSectionRoutes.EXPORT,
                        )
                    }
                    SettingsSection.SECURITY -> {
                        if (titled) {
                            SectionLabel(t(section.titleKey), modifier = Modifier.bringIntoViewRequester(securityAnchor))
                        }
                        accountProtection()
                        // A guest account has no password to change.
                        if (username != null) {
                            SettingsRow(
                                t("settings.password.title"),
                                R.drawable.ic_lk_lock,
                                onOpenPassword,
                                supporting = t("settings.password.change"),
                                route = SettingsSectionRoutes.PASSWORD,
                            )
                        }
                        SettingsRow(t("settings.passkeys.title"), R.drawable.ic_lk_passkey, onOpenPasskeys, route = SettingsSectionRoutes.PASSKEYS)
                        // The natives' anti-censorship row; on the desktop
                        // it is also under Security.
                        SettingsRow(
                            t("settings.anti_censorship.title"),
                            R.drawable.ic_lk_network_shield,
                            onOpenAntiCensorship,
                            route = SettingsSectionRoutes.ANTI_CENSORSHIP,
                        )
                    }
                    SettingsSection.DEVICES -> {
                        if (titled) {
                            SectionLabel(
                                t(section.titleKey),
                                modifier = Modifier.bringIntoViewRequester(devicesAnchor),
                            )
                        }
                        Text(
                            t("settings.devices.section_lede"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                        devices { confirmingForget = true }
                    }
                    SettingsSection.NOTIFICATIONS -> {
                        if (titled) SectionLabel(t(section.titleKey))
                        // Only when broken: the person reading it is the one
                        // asking why their phone did not ring.
                        if (!notificationsEnabled) {
                            SettingsRow(
                                title = t(NOTIFICATIONS_OFF_TITLE_KEY),
                                icon = R.drawable.ic_lk_bell_slash,
                                onClick = { openAppNotificationSettings(context) },
                                supporting = t(NOTIFICATIONS_OFF_NOTICE_KEY),
                            )
                        }
                        // reactions-and-emoji section 12 — the one Reactions switch.
                        ReactionNotificationsRow()
                    }
                    // The row alone: a heading of the same name over it would
                    // say the name twice (iOS and web show one).
                    SettingsSection.CHAT_FOLDERS -> {
                        Spacer(Modifier.height(16.dp))
                        SettingsRow(t("settings.section.folders"), R.drawable.ic_lk_folder, onOpenChatFolders, route = SettingsSectionRoutes.FOLDERS)
                    }
                    SettingsSection.APPEARANCE -> {
                        if (titled) SectionLabel(t(section.titleKey))
                        Text(
                            t("settings.appearance.lede"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                        // Section 7.1 - the live chat preview, the app's own bubbles.
                        AppearanceChatPreview(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                        Text(
                            t("settings.appearance.theme"),
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                        ThemePreviewCards(
                            selected = mode,
                            onSelect = { ThemePreference.set(it) },
                            modifier = Modifier.padding(horizontal = 12.dp),
                        )
                        // Section 7.2 - the chat background, under the theme cards.
                        ChatBackgroundCard(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
                        // docs/ux/text-size.md — below Theme.
                        TextSizeSettingsRow(onClick = onOpenTextSize)
                        // reactions-and-emoji D4 — the quick reaction lives in Appearance.
                        QuickReactionSettingRow(onSet = onSetQuickReaction)
                    }
                    SettingsSection.LANGUAGE -> {
                        Spacer(Modifier.height(16.dp))
                        LanguageSettingsRow(onClick = onOpenLanguage)
                    }
                    SettingsSection.MEDIA -> {
                        if (titled) SectionLabel(t(section.titleKey))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                        ) {
                            LkIcon(
                                R.drawable.ic_lk_play_circle,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                size = LkIconSize.Row,
                            )
                            Spacer(Modifier.width(16.dp))
                            // ADR-0047 / UX spec §3 — autoplay downloads media,
                            // so it is off until the user turns it on.
                            AutoplayVideoNotesSetting(modifier = Modifier.weight(1f))
                        }
                    }
                    SettingsSection.ABOUT -> AboutSection(titled, supportersState.rowVisible, onOpenSupport, onOpenSupporters)
                }
            }
            Spacer(Modifier.height(24.dp))
        }
        }
    }

    if (confirmingForget) {
        LakkoDialog(
            onDismissRequest = { confirmingForget = false },
            title = t("settings.account.forget_device.title"),
            body = t("settings.account.forget_device.body_device"),
            confirm = LakkoDialogAction(t("settings.account.forget_device.confirm"), LakkoDialogTone.Danger) {
                confirmingForget = false
                onForgetDevice()
            },
        )
    }
}

/** Section 3 — the profile row at the top: avatar, name, username. */
@Composable
private fun ProfileHeader(
    headerName: String,
    username: String?,
    ownAvatar: me.lakko.app.profile.AvatarRefs?,
    onOpenProfile: () -> Unit,
    selected: Boolean = false,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (selected) {
                    Modifier.background(MaterialTheme.colorScheme.secondaryContainer)
                } else {
                    Modifier
                },
            )
            .clickable(onClick = onOpenProfile)
            .padding(horizontal = 16.dp, vertical = 16.dp),
    ) {
        LakkoAvatar(name = headerName, seed = username ?: headerName, size = 56.dp, avatar = ownAvatar)
        Spacer(Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            // A name keeps its own direction (FSI); a bare @username is LTR.
            // In a narrow list column (navigation.md 9.2) a name wraps by
            // words over two lines and an @username, one word, is cut with
            // an ellipsis rather than broken mid-word.
            val bareUsername = headerName.startsWith("@")
            Text(
                if (bareUsername) "⁦$headerName⁩" else "⁨$headerName⁩",
                style = MaterialTheme.typography.titleLarge,
                maxLines = if (bareUsername) 1 else 2,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
            // docs/ux/profile-names.md section 4: with no profile name the
            // first line already is `@username`, so it is not repeated.
            username?.takeIf { headerName != "@$it" }?.let {
                // A username is always laid out LTR (docs/ux/localization.md
                // section 6), isolated from an RTL interface around it.
                Text(
                    "⁦@$it⁩",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
        }
        LkIcon(
            R.drawable.ic_lk_chevron_forward,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            size = LkIconSize.Row,
        )
    }
    HorizontalDivider()
}

/** The rows of About in [ABOUT_ROW_ORDER] (`docs/ux/settings.md` section
 *  7.3, the order every client draws). */
@Composable
private fun AboutSection(
    titled: Boolean,
    supportersVisible: Boolean,
    onOpenSupport: () -> Unit,
    onOpenSupporters: () -> Unit,
) {
    val context = LocalContext.current
    if (titled) SectionLabel(t("settings.section.about"))
    for (row in ABOUT_ROW_ORDER) {
        when (row) {
            // docs/ux/beta-notice.md section 3 item 4: first in About.
            AboutRow.BETA_NOTICE -> InfoRow(
                title = t("beta.notice.title"),
                value = t("beta.notice.body"),
                icon = R.drawable.ic_lk_info_circle,
            )
            AboutRow.VERSION -> InfoRow(
                title = t("settings.about.version"),
                value = "${me.lakko.app.BuildConfig.VERSION_NAME} (${me.lakko.app.BuildConfig.VERSION_CODE})",
                icon = R.drawable.ic_lk_info_circle,
            )
            AboutRow.TRANSLATIONS_UPDATED -> TranslationsUpdatedRow()
            // docs/ux/donations.md section 4 - the app's own donations screen.
            AboutRow.SUPPORT -> SettingsRow(
                t("settings.about.support"),
                R.drawable.ic_lk_heart,
                onOpenSupport,
                route = SettingsSectionRoutes.DONATIONS,
            )
            AboutRow.LICENCE -> InfoRow(
                title = t("settings.about.licence"),
                value = t("settings.about.licence_body", mapOf("licence" to "AGPL-3.0-or-later")),
                icon = R.drawable.ic_lk_doc_text,
            )
            AboutRow.PROTECTION -> InfoRow(
                title = t("settings.about.protection.title"),
                value = t("settings.about.protection.body"),
                icon = R.drawable.ic_lk_lock_shield,
            )
            // `docs/ux/supporters.md` section 2.1: only for a checked list
            // with a name in it.
            AboutRow.SUPPORTERS -> if (supportersVisible) {
                SettingsRow(
                    title = t("settings.about.supporters"),
                    icon = R.drawable.ic_lk_star,
                    onClick = onOpenSupporters,
                    route = SettingsSectionRoutes.SUPPORTERS,
                )
            }
            // docs/ux/faq.md section 3: right above the legal pages.
            AboutRow.FAQ -> SettingsRow(
                title = t("settings.about.faq"),
                icon = R.drawable.ic_lk_info_circle,
                onClick = { openInSystemBrowser(context, LegalPages.faqUrl()) },
            )
            // docs/ux/legal-pages.md section 2 item 3.
            AboutRow.TERMS -> SettingsRow(
                title = t("legal.terms_title"),
                icon = R.drawable.ic_lk_doc,
                onClick = { openInSystemBrowser(context, LegalPages.termsUrl()) },
            )
            AboutRow.PRIVACY_POLICY -> SettingsRow(
                title = t("legal.privacy_title"),
                icon = R.drawable.ic_lk_lock,
                onClick = { openInSystemBrowser(context, LegalPages.privacyUrl()) },
            )
            // ADR-0080 - the city database's attribution (CC BY 4.0).
            AboutRow.CITY_DATA -> Text(
                t("settings.about.city_data"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
    }
}

/** How a long word in a Settings title breaks: hyphenated, never cut. */
internal val settingsHyphens: androidx.compose.ui.text.style.Hyphens =
    androidx.compose.ui.text.style.Hyphens.Auto

/**
 * The list column of a wide window (`docs/ux/navigation.md` 9.2): the
 * profile header and one row per section; the chosen one opens in the
 * content column and is drawn selected.
 */
@Composable
private fun SettingsIndex(
    headerName: String,
    username: String?,
    ownAvatar: me.lakko.app.profile.AvatarRefs?,
    onOpenProfile: () -> Unit,
    onOpenSection: (SettingsSection) -> Unit,
) {
    val chosen = settingsSectionOfRoute(LocalSelectedSettingsSection.current)
    val notice by me.lakko.app.devices.NewDeviceNotices.view.collectAsStateWithLifecycle()
    val language by me.lakko.app.l10n.Localization.state.collectAsStateWithLifecycle()
    ProfileHeader(
        headerName,
        username,
        ownAvatar,
        onOpenProfile,
        selected = chosen == SettingsSection.PROFILE,
    )
    for (section in SettingsSection.entries) {
        if (section == SettingsSection.PROFILE) continue
        val isSelected = section == chosen
        ListItem(
            headlineContent = {
                Text(t(section.titleKey), maxLines = 2)
            },
            leadingContent = {
                LkIcon(
                    section.icon,
                    contentDescription = null,
                    tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    size = LkIconSize.Row,
                )
            },
            trailingContent = when {
                // UX 17.5 — the Devices row carries the badge while a device
                // that joined has not been looked at.
                section == SettingsSection.DEVICES && notice.attention -> {
                    {
                        val spoken = t("settings.devices.attention_a11y")
                        me.lakko.app.ui.devices.AttentionBadge(
                            modifier = Modifier.semantics { contentDescription = spoken },
                        )
                    }
                }
                section == SettingsSection.LANGUAGE -> {
                    {
                        Text(
                            "⁨${me.lakko.app.l10n.Localization.ownName(language.resolved)}⁩",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
                else -> null
            },
            colors = ListItemDefaults.colors(
                containerColor = if (isSelected) {
                    MaterialTheme.colorScheme.secondaryContainer
                } else {
                    MaterialTheme.colorScheme.background
                },
            ),
            modifier = Modifier
                .clickable { onOpenSection(section) }
                .semantics { if (isSelected) selected = true },
        )
    }
}

@Composable
private fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier
            .padding(start = 16.dp, top = 20.dp, bottom = 4.dp)
            .semantics { heading() },
    )
}

/** A card title inside a section (Your data, Recovery, Forget this device). */
@Composable
private fun SubLabel(text: String, danger: Boolean = false) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 2.dp),
    )
}

/** A read-only row (About): title on the left, value as the supporting line. */
/**
 * ADR-0061 S6 / UX localization section 7 — "Translations updated <date>" when
 * a signed translation update is active; nothing otherwise. The date is
 * formatted for the interface language, not the system one.
 */
@Composable
private fun TranslationsUpdatedRow() {
    val signedAt by me.lakko.app.l10n.Localization.translationsUpdatedAt.collectAsStateWithLifecycle()
    val millis = signedAt ?: return
    val language = me.lakko.app.l10n.LocalStrings.current.language
    val date = remember(millis, language) {
        // Words from the language, order from the device (localization.md 5).
        me.lakko.app.l10n.DeviceFormats.mediumDate(millis, language)
    }
    ListItem(
        headlineContent = { Text(t("settings.about.translations_updated", mapOf("date" to date))) },
        leadingContent = {
            LkIcon(R.drawable.ic_lk_info_circle, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, size = LkIconSize.Row)
        },
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.background),
    )
}

@Composable
private fun ShowCityRow() {
    // ADR-0080 - "Show my city to my other devices": per device, on by default.
    val on by me.lakko.app.devices.DeviceCardCenter.showCity.collectAsStateWithLifecycle()
    ListItem(
        headlineContent = { Text(t("settings.privacy.show_city")) },
        supportingContent = { Text(t("settings.privacy.show_city.sub")) },
        leadingContent = {
            LkIcon(R.drawable.ic_lk_location, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, size = LkIconSize.Row)
        },
        trailingContent = {
            androidx.compose.material3.Switch(
                checked = on,
                onCheckedChange = { me.lakko.app.devices.DeviceCardCenter.setShowCity(it) },
            )
        },
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.background),
    )
}

@Composable
private fun InfoRow(title: String, value: String, @androidx.annotation.DrawableRes icon: Int) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(value) },
        leadingContent = { LkIcon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, size = LkIconSize.Row) },
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.background),
    )
}

@Composable
private fun SettingsRow(
    title: String,
    @androidx.annotation.DrawableRes icon: Int,
    onClick: () -> Unit,
    danger: Boolean = false,
    supporting: String? = null,
    /** The accessible name of the attention badge (UX 17.5); `null`: no badge. */
    attention: String? = null,
    /** The route this row opens ([SettingsSectionRoutes]), drawn selected
     *  while it is open in the wide content column. */
    route: String? = null,
) {
    val tint = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    ListItem(
        trailingContent = attention?.let {
            {
                me.lakko.app.ui.devices.AttentionBadge(
                    modifier = Modifier.semantics { contentDescription = it },
                )
            }
        },
        headlineContent = {
            Text(title, color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
        },
        supportingContent = supporting?.let { { Text(it) } },
        leadingContent = { LkIcon(icon, contentDescription = null, tint = tint, size = LkIconSize.Row) },
        colors = settingsRowColors(route),
        modifier = Modifier.clickable(onClick = onClick),
    )
}

/**
 * Open this app's notification settings — the only place a refused
 * `POST_NOTIFICATIONS` can be changed, since Android stops showing the prompt
 * after two dismissals.
 *
 * Falls back to the app details page if an OEM build has no per-app
 * notification screen, so the row can never be a dead end.
 */
private fun openAppNotificationSettings(context: Context) {
    val perApp = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    try {
        context.startActivity(perApp)
        return
    } catch (_: ActivityNotFoundException) {
        // Fall through to the app details page.
    }
    val details = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    )
    try {
        context.startActivity(details)
    } catch (_: ActivityNotFoundException) {
        // Nothing further to offer; the notice still says what is wrong.
    }
}
