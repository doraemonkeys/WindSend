package com.doraemon.windsend.runtime

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.ui.theme.AppColorSeed
import com.doraemon.windsend.ui.theme.ThemePreference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

        // User toggles dark mode, renames device, and resets file save folder before disk hydration finishes.
        store.mutate(SettingField.THEME_PREFERENCE) { it.copy(themePreference = ThemePreference.DARK) }
        store.mutate(SettingField.LOCAL_DEVICE_NAME) { it.copy(localDeviceName = "MyPhone") }
        store.mutate(SettingField.FILE_SAVE_TREE_URI) { it.copy(fileSaveTreeUri = null) }

        val merged = store.applyHydrated(
            themePreference = ThemePreference.LIGHT,
            colorSeed = AppColorSeed.MINT_GREEN,
            useDynamicColor = true,
            diagnosticMinLevel = DiagnosticLevel.WARN,
            localDeviceName = "OldPhoneName",
            fileSaveTreeUri = "content://com.android.externalstorage.documents/tree/primary%3ADownload%2FCustom",
            imageSaveTreeUri = "content://com.android.externalstorage.documents/tree/primary%3APictures%2FShots",
        )

        assertEquals(ThemePreference.DARK, merged.themePreference)
        assertEquals("MyPhone", merged.localDeviceName)
        assertNull("Dirty null reset must not be clobbered by stale disk URI", merged.fileSaveTreeUri)
        assertEquals(
            "content://com.android.externalstorage.documents/tree/primary%3APictures%2FShots",
            merged.imageSaveTreeUri,
        )
        assertEquals(AppColorSeed.MINT_GREEN, merged.colorSeed)
        assertTrue(merged.useDynamicColor)
        assertEquals(DiagnosticLevel.WARN, merged.diagnosticMinLevel)
    }
}
