// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** `docs/ux/settings.md` sections 1, 7 and 7.3, `navigation.md` 9.2. */
class SettingsSectionsTest {

    @Test
    fun every_section_route_names_its_own_section() {
        for (section in SettingsSection.entries) {
            val route = SettingsSectionRoutes.sectionRoute(section)
            assertEquals(section, settingsSectionOfRoute(route))
            // A section is not a page under one: no back control names it.
            assertNull(settingsParentSection(route))
        }
    }

    @Test
    fun a_page_names_the_section_it_is_opened_from() {
        val expected = mapOf(
            SettingsSectionRoutes.WHO_CAN_FIND_ME to SettingsSection.PRIVACY,
            SettingsSectionRoutes.BLOCKED_PEOPLE to SettingsSection.PRIVACY,
            SettingsSectionRoutes.YOUR_REPORTS to SettingsSection.PRIVACY,
            SettingsSectionRoutes.EXPORT to SettingsSection.PRIVACY,
            SettingsSectionRoutes.PASSWORD to SettingsSection.SECURITY,
            SettingsSectionRoutes.PASSKEYS to SettingsSection.SECURITY,
            SettingsSectionRoutes.ANTI_CENSORSHIP to SettingsSection.SECURITY,
            SettingsSectionRoutes.RECOVERY_EMAIL to SettingsSection.SECURITY,
            SettingsSectionRoutes.SAVE_PHRASE to SettingsSection.SECURITY,
            SettingsSectionRoutes.DEVICES_ADD to SettingsSection.DEVICES,
            SettingsSectionRoutes.TEXT_SIZE to SettingsSection.APPEARANCE,
            SettingsSectionRoutes.SUPPORTERS to SettingsSection.ABOUT,
            SettingsSectionRoutes.DONATIONS to SettingsSection.ABOUT,
        )
        for ((route, section) in expected) {
            assertEquals(route, section, settingsParentSection(route))
        }
    }

    @Test
    fun a_route_outside_settings_has_no_section() {
        assertNull(settingsSectionOfRoute("chat/abcd"))
        assertNull(settingsSectionOfRoute(null))
        assertNull(settingsSectionOfRoute("settings/section/nonsense"))
    }

    @Test
    fun about_rows_keep_the_shared_order() {
        assertEquals(
            listOf(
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
            ),
            ABOUT_ROW_ORDER,
        )
    }
}
