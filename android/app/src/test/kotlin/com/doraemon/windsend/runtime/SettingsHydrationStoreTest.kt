package com.doraemon.windsend.runtime

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.ui.theme.AppColorSeed
import com.doraemon.windsend.ui.theme.ThemePreference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsHydrationStoreTest {
    @Test
    fun coldStartMutationIsNotClobberedByDelayedDiskHydration() {
        val store = SettingsHydrationStore(
            initial = AppUiSettings(
                themePreference = ThemePreference.FOLLOW_SYSTEM,
                colorSeed = AppColorSeed.BASELINE,
                useDynamicColor = false,
                diagnosticMinLevel = DiagnosticLevel.DEBUG,
                localDeviceName = "Pixel",
            ),
        )

        // User toggles dark mode and renames device before background SharedPreferences read returns.
        store.mutate(SettingField.THEME_PREFERENCE) { it.copy(themePreference = ThemePreference.DARK) }
        store.mutate(SettingField.LOCAL_DEVICE_NAME) { it.copy(localDeviceName = "MyPhone") }

        val merged = store.applyHydrated(
            themePreference = ThemePreference.LIGHT,
            colorSeed = AppColorSeed.MINT_GREEN,
            useDynamicColor = true,
            diagnosticMinLevel = DiagnosticLevel.WARN,
            localDeviceName = "OldPhoneName",
        )

        assertEquals(ThemePreference.DARK, merged.themePreference)
        assertEquals("MyPhone", merged.localDeviceName)
        assertEquals(AppColorSeed.MINT_GREEN, merged.colorSeed)
        assertTrue(merged.useDynamicColor)
        assertEquals(DiagnosticLevel.WARN, merged.diagnosticMinLevel)
    }
}
