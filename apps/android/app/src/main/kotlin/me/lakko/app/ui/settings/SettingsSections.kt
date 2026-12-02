// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.ui.settings

import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf

/**
 * The routes of the Settings sections, one definition shared by the
 * navigation and the Settings list, so the list can draw the open section
 * selected in a wide window (`docs/ux/navigation.md` 9.2; iOS does the same).
 */
public object SettingsSectionRoutes {
    public const val PROFILE: String = "settings/profile"
    public const val WHO_CAN_FIND_ME: String = "settings/privacy/who-can-find-me"
    public const val BLOCKED_PEOPLE: String = "settings/privacy/blocked"
    public const val YOUR_REPORTS: String = "settings/privacy/reports"
    public const val PASSKEYS: String = "settings/passkeys"
    public const val DELETE_ACCOUNT: String = "settings/delete-account"
    public const val PASSWORD: String = "settings/password"
    public const val EXPORT: String = "settings/export"
    public const val RECOVERY_EMAIL: String = "settings/recovery_email"
    public const val SAVE_PHRASE: String = "settings/save_phrase"
    public const val ANTI_CENSORSHIP: String = "settings/anti_censorship"
    public const val LANGUAGE: String = "settings/language"
    public const val TEXT_SIZE: String = "settings/text-size"
    public const val SUPPORTERS: String = "settings/supporters"
    public const val DONATIONS: String = "settings/donations"
    public const val FOLDERS: String = "settings/folders"

    /** A section shown alone in the wide content column; [sectionRoute]. */
    public const val SECTION: String = "settings/section/{section}"
    public const val DEVICES_ADD: String = "settings/devices/add"

    /** The route a section opens from the wide section list: Profile, Chat
     *  folders and Language are pages of their own, the others one section. */
    public fun sectionRoute(section: SettingsSection): String = when (section) {
        SettingsSection.PROFILE -> PROFILE
        SettingsSection.CHAT_FOLDERS -> FOLDERS
        SettingsSection.LANGUAGE -> LANGUAGE
        else -> "settings/section/${section.name.lowercase()}"
    }

    /** The section of a [SECTION] route argument, or `null`. */
    public fun sectionOfArgument(argument: String?): SettingsSection? =
        SettingsSection.entries.firstOrNull { it.name.lowercase() == argument }
}

/**
 * The section a Settings route belongs to: the section itself, or the one a
 * page is opened from (`docs/ux/settings.md` section 7: its back control
 * names it, and the section list draws it selected). `null` for a route
 * outside Settings.
 */
public fun settingsSectionOfRoute(route: String?): SettingsSection? {
    if (route == null) return null
    SettingsSectionRoutes.sectionOfArgument(route.removePrefix("settings/section/").takeIf { route.startsWith("settings/section/") })
        ?.let { return it }
    return when (route) {
        SettingsSectionRoutes.PROFILE, SettingsSectionRoutes.DELETE_ACCOUNT -> SettingsSection.PROFILE
        SettingsSectionRoutes.WHO_CAN_FIND_ME,
        SettingsSectionRoutes.BLOCKED_PEOPLE,
        SettingsSectionRoutes.YOUR_REPORTS,
        SettingsSectionRoutes.EXPORT,
        -> SettingsSection.PRIVACY
        SettingsSectionRoutes.PASSWORD,
        SettingsSectionRoutes.PASSKEYS,
        SettingsSectionRoutes.ANTI_CENSORSHIP,
        SettingsSectionRoutes.RECOVERY_EMAIL,
        SettingsSectionRoutes.SAVE_PHRASE,
        -> SettingsSection.SECURITY
        SettingsSectionRoutes.DEVICES_ADD -> SettingsSection.DEVICES
        SettingsSectionRoutes.FOLDERS -> SettingsSection.CHAT_FOLDERS
        SettingsSectionRoutes.TEXT_SIZE -> SettingsSection.APPEARANCE
        SettingsSectionRoutes.LANGUAGE -> SettingsSection.LANGUAGE
        SettingsSectionRoutes.SUPPORTERS, SettingsSectionRoutes.DONATIONS -> SettingsSection.ABOUT
        else -> null
    }
}

/**
 * The section a page is opened from, for its "‹ Section" back control
 * (`docs/ux/settings.md` section 7); `null` for a section itself (and for
 * Profile, Chat folders and Language, which are sections).
 */
public fun settingsParentSection(route: String?): SettingsSection? {
    val section = settingsSectionOfRoute(route) ?: return null
    return if (route == SettingsSectionRoutes.sectionRoute(section)) null else section
}

/** The icon of a section's row in the wide section list (web's icons). */
internal val SettingsSection.icon: Int
    get() = when (this) {
        SettingsSection.PROFILE -> me.lakko.app.R.drawable.ic_lk_person_square
        SettingsSection.PRIVACY -> me.lakko.app.R.drawable.ic_lk_eye
        SettingsSection.SECURITY -> me.lakko.app.R.drawable.ic_lk_shield
        SettingsSection.DEVICES -> me.lakko.app.R.drawable.ic_lk_devices
        SettingsSection.NOTIFICATIONS -> me.lakko.app.R.drawable.ic_lk_bell
        SettingsSection.CHAT_FOLDERS -> me.lakko.app.R.drawable.ic_lk_folder
        SettingsSection.APPEARANCE -> me.lakko.app.R.drawable.ic_lk_appearance
        SettingsSection.LANGUAGE -> me.lakko.app.R.drawable.ic_lk_globe
        SettingsSection.MEDIA -> me.lakko.app.R.drawable.ic_lk_video
        SettingsSection.ABOUT -> me.lakko.app.R.drawable.ic_lk_info_circle
    }

/** The rows of Settings > About. */
public enum class AboutRow {
    BETA_NOTICE,
    VERSION,
    TRANSLATIONS_UPDATED,
    SUPPORT,
    LICENCE,
    PROTECTION,
    SUPPORTERS,
    FAQ,
    TERMS,
    PRIVACY_POLICY,
    CITY_DATA,
}

/** `docs/ux/settings.md` section 7.3 — the order About draws its rows in,
 *  the same on every client (rows a client lacks are left out). */
public val ABOUT_ROW_ORDER: List<AboutRow> = listOf(
    AboutRow.BETA_NOTICE,
    AboutRow.VERSION,
    AboutRow.TRANSLATIONS_UPDATED,
    AboutRow.SUPPORT,
    AboutRow.LICENCE,
    AboutRow.PROTECTION,
    AboutRow.SUPPORTERS,
    AboutRow.FAQ,
    AboutRow.TERMS,
    AboutRow.PRIVACY_POLICY,
    AboutRow.CITY_DATA,
)

/** The route of the section open in the wide content column, or `null`
 *  (nothing chosen, or a narrow window). */
public val LocalSelectedSettingsSection = compositionLocalOf<String?> { null }

/** A Settings row's colours: the selected background when [route] is the
 *  open section. */
@Composable
internal fun settingsRowColors(route: String?): ListItemColors =
    ListItemDefaults.colors(
        containerColor = if (route != null && LocalSelectedSettingsSection.current == route) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.background
        },
    )
