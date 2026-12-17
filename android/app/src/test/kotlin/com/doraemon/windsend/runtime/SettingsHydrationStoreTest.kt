package com.doraemon.windsend.runtime

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.platform.AppLanguage
import com.doraemon.windsend.platform.FilePickerPreference
import com.doraemon.windsend.platform.VpnRouting
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.ui.theme.AppColorSeed
import com.doraemon.windsend.ui.theme.ThemePreference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsHydrationStoreTest {
    @Test
    fun vpnBypassIsOptInAndDelayedHydrationCannotUndoRevocation() {
        val policies = mutableListOf<VpnRouting>()
        val store = SettingsHydrationStore(AppUiSettings(), policies::add)
        assertEquals(VpnRouting.SYSTEM, store.settings.value.vpnRouting)
        assertEquals(VpnRouting.SYSTEM, VpnRouting.fromPersisted("unsupported"))
        assertEquals(VpnRouting.SYSTEM, VpnRouting.fromPersisted(null))
        VpnRouting.entries.forEach { assertEquals(it, VpnRouting.fromPersisted(it.name)) }
        fun hydrate() = store.applyHydrated(
            themePreference = null,
            colorSeed = null,
            useDynamicColor = null,
            diagnosticMinLevel = null,
            customLocalDeviceName = null,
            vpnRouting = VpnRouting.LAN_AND_RELAY,
        )
        assertEquals(VpnRouting.LAN_AND_RELAY, hydrate().vpnRouting)
        store.mutate(SettingField.VPN_ROUTING) { it.copy(vpnRouting = VpnRouting.SYSTEM) }
        assertEquals(VpnRouting.SYSTEM, hydrate().vpnRouting)
        assertEquals(listOf(VpnRouting.LAN_AND_RELAY, VpnRouting.SYSTEM), policies)
    }

    @Test
    fun coldStartMutationIsNotClobberedByDelayedDiskHydration() {
        val store = SettingsHydrationStore(
            initial = AppUiSettings(
                themePreference = ThemePreference.FOLLOW_SYSTEM,
                colorSeed = AppColorSeed.BASELINE,
                useDynamicColor = false,
                diagnosticMinLevel = DiagnosticLevel.DEBUG,
                defaultLocalDeviceName = "Pixel",
            ),
        )

        // User toggles dark mode, renames device, resets file save folder, and answers notification prompt before disk hydration finishes.
        store.mutate(SettingField.THEME_PREFERENCE) { it.copy(themePreference = ThemePreference.DARK) }
        store.mutate(SettingField.LOCAL_DEVICE_NAME) { it.withLocalDeviceName("MyPhone") }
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
            customLocalDeviceName = "OldPhoneName",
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
        assertEquals("MyPhone", merged.customLocalDeviceName)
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

        val followFirst = PullSyncTarget.fromPersisted("FIRST_DEVICE", null)
        val fixed = PullSyncTarget.fromPersisted("SPECIFIC_DEVICE", dev2.id)
        val unconfigured = PullSyncTarget.fromPersisted(null, null)
        for (order in listOf(list, list.reversed())) {
            assertEquals(order.first(), followFirst.resolve(order))
            assertEquals(dev2, fixed.resolve(order))
            assertNull(unconfigured.resolve(order))
            assertNull(PullSyncTarget.Disabled.resolve(order))
        }
        assertNull(fixed.resolve(listOf(dev1)))
        assertNull(PullSyncTarget.FirstDevice.resolve(emptyList()))
    }

    @Test
    fun onlyExplicitValidPreferencesEnablePullSync() {
        assertEquals(PullSyncTarget.FirstDevice, PullSyncTarget.fromPersisted("FIRST_DEVICE", null))
        assertEquals(PullSyncTarget.Specific("d2"), PullSyncTarget.fromPersisted("SPECIFIC_DEVICE", "d2"))
        for ((policy, id) in listOf(
            null to null,
            "DISABLED" to null,
            "SPECIFIC_DEVICE" to null,
            "SPECIFIC_DEVICE" to "  ",
            "FIRST_DEVICE" to "d2",
            null to "d2",
            "unknown" to null,
        )) {
            assertEquals(PullSyncTarget.Disabled, PullSyncTarget.fromPersisted(policy, id))
        }
    }

    @Test
    fun hydrationWithoutAPreferenceKeepsPullSyncDisabled() {
        val store = SettingsHydrationStore(AppUiSettings())
        val hydrated = store.applyHydrated(null, null, null, null, null)
        assertEquals(PullSyncTarget.Disabled, hydrated.pullSyncTarget)
    }

    @Test
    fun coldStartNeverGuessesAndAnEarlySelectionSurvivesHydration() {
        val store = SettingsHydrationStore(AppUiSettings())
        assertEquals(PullSyncTarget.Disabled, store.settings.value.pullSyncTarget)
        val selected = PullSyncTarget.Specific("d2")
        store.mutate(SettingField.PULL_SYNC_TARGET) { it.copy(pullSyncTarget = selected) }
        val hydrated = store.applyHydrated(null, null, null, null, null, pullSyncTarget = PullSyncTarget.FirstDevice)
        assertEquals(selected, hydrated.pullSyncTarget)
    }

    @Test
    fun deletionDisablesOnlyTheSpecificPeerStillSelected() {
        val store = SettingsHydrationStore(AppUiSettings())
        val selected = PullSyncTarget.Specific("d2")
        store.applyHydrated(null, null, null, null, null, pullSyncTarget = selected)
        assertFalse(store.disablePullSyncForDeletedDevice("d1"))
        assertEquals(selected, store.settings.value.pullSyncTarget)
        assertTrue(store.disablePullSyncForDeletedDevice("d2"))
        assertEquals(PullSyncTarget.Disabled, store.settings.value.pullSyncTarget)
        assertFalse(store.disablePullSyncForDeletedDevice("d2"))

        store.mutate(SettingField.PULL_SYNC_TARGET) { it.copy(pullSyncTarget = PullSyncTarget.FirstDevice) }
        assertFalse(store.disablePullSyncForDeletedDevice("d2"))
        assertEquals(PullSyncTarget.FirstDevice, store.settings.value.pullSyncTarget)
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
            customLocalDeviceName = null,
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
            customLocalDeviceName = null,
            filePickerPreference = FilePickerPreference.SystemContent,
        )
        assertEquals(FilePickerPreference.SystemContent, merged.filePickerPreference)
    }

    @Test
    fun normalizesCustomLocalDeviceNameAgainstHardwareDefault() {
        val store = SettingsHydrationStore(initial = AppUiSettings(defaultLocalDeviceName = "Pixel 9"))
        // Legacy persisted name matching Build.MODEL stays non-custom after hydration.
        val hydrated = store.applyHydrated(
            themePreference = null,
            colorSeed = null,
            useDynamicColor = null,
            diagnosticMinLevel = null,
            customLocalDeviceName = "Pixel 9",
        )
        assertEquals("Pixel 9", hydrated.localDeviceName)
        assertNull(hydrated.customLocalDeviceName)

        val renamed = store.mutate(SettingField.LOCAL_DEVICE_NAME) { it.withLocalDeviceName("  Work Phone  ") }
        assertEquals("Work Phone", renamed.localDeviceName)
        assertEquals("Work Phone", renamed.customLocalDeviceName)

        // Null, blank input, or hardware default resets back to follow Build.MODEL.
        val resetByNull = store.mutate(SettingField.LOCAL_DEVICE_NAME) { it.withLocalDeviceName(null) }
        assertEquals("Pixel 9", resetByNull.localDeviceName)
        assertNull(resetByNull.customLocalDeviceName)

        store.mutate(SettingField.LOCAL_DEVICE_NAME) { it.withLocalDeviceName("Work Phone") }
        val resetByBlank = store.mutate(SettingField.LOCAL_DEVICE_NAME) { it.withLocalDeviceName("   ") }
        assertEquals("Pixel 9", resetByBlank.localDeviceName)
        assertNull(resetByBlank.customLocalDeviceName)

        store.mutate(SettingField.LOCAL_DEVICE_NAME) { it.withLocalDeviceName("Work Phone") }
        val resetByDefault = store.mutate(SettingField.LOCAL_DEVICE_NAME) { it.withLocalDeviceName("Pixel 9") }
        assertEquals("Pixel 9", resetByDefault.localDeviceName)
        assertNull(resetByDefault.customLocalDeviceName)

        for (invalid in listOf("", "   ", " Work ", "Pixel 9")) {
            assertThrows(IllegalArgumentException::class.java) {
                AppUiSettings(defaultLocalDeviceName = "Pixel 9", customLocalDeviceName = invalid)
            }
        }
    }
}
