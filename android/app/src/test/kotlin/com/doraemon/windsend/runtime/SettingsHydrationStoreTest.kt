package com.doraemon.windsend.runtime

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.platform.AppLanguage
import com.doraemon.windsend.platform.FilePickerPreference
import com.doraemon.windsend.protocol.device.DeviceProfile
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

        // User toggles dark mode, renames device, resets file save folder, and answers notification prompt before disk hydration finishes.
        store.mutate(SettingField.THEME_PREFERENCE) { it.copy(themePreference = ThemePreference.DARK) }
        store.mutate(SettingField.LOCAL_DEVICE_NAME) { it.copy(localDeviceName = "MyPhone") }
        store.mutate(SettingField.FILE_SAVE_TREE_URI) { it.copy(fileSaveTreeUri = null) }
        store.mutate(SettingField.NOTIFICATION_PERMISSION_PROMPTED) { it.copy(notificationPermissionPrompted = true) }
        store.mutate(SettingField.APP_LANGUAGE) { it.copy(appLanguage = AppLanguage.CHINESE) }
        store.mutate(SettingField.HISTORY_MAX_DAYS) { it.copy(historyMaxDays = 90) }
        store.mutate(SettingField.FILE_PICKER) {
            it.copy(filePickerPreference = FilePickerPreference.CustomApp("bin.mt.plus"))
        }

        val merged = store.applyHydrated(
            themePreference = ThemePreference.LIGHT,
            colorSeed = AppColorSeed.MINT_GREEN,
            useDynamicColor = true,
            diagnosticMinLevel = DiagnosticLevel.WARN,
            localDeviceName = "OldPhoneName",
            fileSaveTreeUri = "content://com.android.externalstorage.documents/tree/primary%3ADownload%2FCustom",
            imageSaveTreeUri = "content://com.android.externalstorage.documents/tree/primary%3APictures%2FShots",
            filePickerPreference = FilePickerPreference.SystemContent,
            notificationPermissionPrompted = false,
            appLanguage = AppLanguage.ENGLISH,
            historyMaxDays = 7,
            historyMaxCount = 500,
        )

        assertEquals(ThemePreference.DARK, merged.themePreference)
        assertEquals("MyPhone", merged.localDeviceName)
        assertNull("Dirty null reset must not be clobbered by stale disk URI", merged.fileSaveTreeUri)
        assertEquals(
            "content://com.android.externalstorage.documents/tree/primary%3APictures%2FShots",
            merged.imageSaveTreeUri,
        )
        assertEquals(FilePickerPreference.CustomApp("bin.mt.plus"), merged.filePickerPreference)
        assertEquals(AppColorSeed.MINT_GREEN, merged.colorSeed)
        assertTrue(merged.useDynamicColor)
        assertEquals(DiagnosticLevel.WARN, merged.diagnosticMinLevel)
        assertTrue(merged.notificationPermissionPrompted)
        assertEquals(AppLanguage.CHINESE, merged.appLanguage)
        assertEquals(90, merged.historyMaxDays)
        assertEquals(500, merged.historyMaxCount)
    }

    @Test
    fun resolvesPullSyncTargetAcrossFirstSpecificAndDisabledPolicies() {
        val dev1 = DeviceProfile(
            id = "d1",
            name = "Office",
            ip = "10.0.0.1",
            secretKeyHex = "11".repeat(32),
            trustedCertificatePem = "-----BEGIN CERTIFICATE-----\nA\n-----END CERTIFICATE-----",
        )
        val dev2 = dev1.copy(id = "d2", name = "Home")
        val list = listOf(dev1, dev2)

        assertEquals(dev1, AppUiSettings(pullSyncPolicy = PullSyncPolicy.FIRST_DEVICE).resolvePullSyncTarget(list))
        assertEquals(
            dev2,
            AppUiSettings(pullSyncPolicy = PullSyncPolicy.SPECIFIC_DEVICE, pullSyncDeviceId = "d2")
                .resolvePullSyncTarget(list),
        )
        assertEquals(
            dev1,
            AppUiSettings(pullSyncPolicy = PullSyncPolicy.SPECIFIC_DEVICE, pullSyncDeviceId = "deleted-id")
                .resolvePullSyncTarget(list),
        )
        assertNull(AppUiSettings(pullSyncPolicy = PullSyncPolicy.DISABLED).resolvePullSyncTarget(list))
    }

    @Test
    fun selectingManualColorSeedAtomicallyDisablesDynamicColorAcrossHydration() {
        val store = SettingsHydrationStore(
            initial = AppUiSettings(
                colorSeed = AppColorSeed.BASELINE,
                useDynamicColor = true,
            ),
        )

        store.mutate(SettingField.COLOR_SEED, SettingField.USE_DYNAMIC_COLOR) {
            it.copy(colorSeed = AppColorSeed.SKY_BLUE, useDynamicColor = false)
        }

        val merged = store.applyHydrated(
            themePreference = null,
            colorSeed = AppColorSeed.RED,
            useDynamicColor = true,
            diagnosticMinLevel = null,
            localDeviceName = null,
        )

        assertEquals(AppColorSeed.SKY_BLUE, merged.colorSeed)
        assertEquals(false, merged.useDynamicColor)
    }

    @Test
    fun appliesHydratedFilePickerPreferenceWhenClean() {
        val store = SettingsHydrationStore(initial = AppUiSettings())
        val merged = store.applyHydrated(
            themePreference = null,
            colorSeed = null,
            useDynamicColor = null,
            diagnosticMinLevel = null,
            localDeviceName = null,
            filePickerPreference = FilePickerPreference.SystemContent,
        )
        assertEquals(FilePickerPreference.SystemContent, merged.filePickerPreference)
    }
}
