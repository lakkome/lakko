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
    public const val DEVICES: String = "settings/devices"
    public const val RECOVERY: String = "settings/recovery"
    public const val RECOVERY_EMAIL: String = "settings/recovery_email"
    public const val SAVE_PHRASE: String = "settings/save_phrase"
    public const val ANTI_CENSORSHIP: String = "settings/anti_censorship"
    public const val CHANNELS_I_SHARE: String = "settings/channels_i_share"
    public const val LANGUAGE: String = "settings/language"
    public const val TEXT_SIZE: String = "settings/text-size"
    public const val SUPPORTERS: String = "settings/supporters"
    public const val DONATIONS: String = "settings/donations"
    public const val FOLDERS: String = "settings/folders"
}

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
