package com.doraemon.windsend.runtime

import android.content.SharedPreferences
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.platform.AppLanguage
import com.doraemon.windsend.platform.FilePickerPreference
import com.doraemon.windsend.platform.VpnRouting
import com.doraemon.windsend.ui.theme.AppColorSeed
import com.doraemon.windsend.ui.theme.ThemePreference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class AppSettingsStorePersistenceTest {
    @Test
    fun settingFieldsAndPortableSettingsStayInSyncWithoutDrift() {
        val uiSettingsFieldCount = AppUiSettings::class.java.declaredMethods
            .count { Regex("^component\\d+$").matches(it.name) }
        // AppUiSettings holds every SettingField plus hardware-derived defaultLocalDeviceName.
        assertEquals(
            "AppUiSettings constructor fields must stay aligned with SettingField entries",
            SettingField.entries.size + 1,
            uiSettingsFieldCount,
        )

        val expectedNonPortable = setOf(
            SettingField.FILE_SAVE_TREE_URI,
            SettingField.IMAGE_SAVE_TREE_URI,
            SettingField.NOTIFICATION_PERMISSION_PROMPTED,
        )
        assertEquals(expectedNonPortable, SettingField.nonPortableFields.toSet())
        assertEquals(SettingField.entries.toSet() - expectedNonPortable, SettingField.portableFields.toSet())

        val portableFieldToWireName = mapOf(
            SettingField.THEME_PREFERENCE to "theme",
            SettingField.COLOR_SEED to "colorSeed",
            SettingField.USE_DYNAMIC_COLOR to "dynamicColor",
            SettingField.VPN_ROUTING to "vpnRouting",
            SettingField.DIAGNOSTIC_MIN_LEVEL to "diagnosticLevel",
            SettingField.LOCAL_DEVICE_NAME to "localDeviceName",
            SettingField.FILE_PICKER to "filePicker",
            SettingField.PULL_SYNC_TARGET to "pullSyncTarget",
            SettingField.APP_LANGUAGE to "language",
            SettingField.HISTORY_MAX_DAYS to "historyMaxDays",
            SettingField.HISTORY_MAX_COUNT to "historyMaxCount",
        )
        assertEquals(
            "Every portable SettingField must be mapped to a PortableSettings wire field",
            portableFieldToWireName.keys,
            SettingField.portableFields.toSet(),
        )

        val descriptor = PortableSettings.serializer().descriptor
        val descriptorFields = (0 until descriptor.elementsCount).mapTo(linkedSetOf()) { descriptor.getElementName(it) }
        assertEquals(
            "PortableSettings serialized fields must match the portable SettingField mapping",
            portableFieldToWireName.values.toSet(),
            descriptorFields,
        )

        val source = AppUiSettings(
            themePreference = ThemePreference.DARK,
            colorSeed = AppColorSeed.MINT_GREEN,
            useDynamicColor = true,
            vpnRouting = VpnRouting.LAN_ONLY,
            diagnosticMinLevel = DiagnosticLevel.WARN,
            defaultLocalDeviceName = "Pixel 7",
            customLocalDeviceName = "Work Phone",
            fileSaveTreeUri = "content://source/files",
            imageSaveTreeUri = "content://source/images",
            filePickerPreference = FilePickerPreference.CustomApp("org.example.files"),
            pullSyncTarget = PullSyncTarget.Specific("dev-42"),
            notificationPermissionPrompted = true,
            appLanguage = AppLanguage.CHINESE,
            historyMaxDays = 90,
            historyMaxCount = 500,
        )
        val destination = AppUiSettings(
            themePreference = ThemePreference.LIGHT,
            colorSeed = AppColorSeed.RED,
            useDynamicColor = false,
            vpnRouting = VpnRouting.SYSTEM,
            diagnosticMinLevel = DiagnosticLevel.ERROR,
            defaultLocalDeviceName = "Pixel 9",
            customLocalDeviceName = "Local Phone",
            fileSaveTreeUri = "content://local/files",
            imageSaveTreeUri = "content://local/images",
            filePickerPreference = FilePickerPreference.SystemContent,
            pullSyncTarget = PullSyncTarget.FirstDevice,
            notificationPermissionPrompted = false,
            appLanguage = AppLanguage.ENGLISH,
            historyMaxDays = 7,
            historyMaxCount = 100,
        )

        val applied = PortableSettings.from(source).applyTo(destination)
        assertEquals(source.themePreference, applied.themePreference)
        assertEquals(source.colorSeed, applied.colorSeed)
        assertEquals(source.useDynamicColor, applied.useDynamicColor)
        assertEquals(source.vpnRouting, applied.vpnRouting)
        assertEquals(source.diagnosticMinLevel, applied.diagnosticMinLevel)
        assertEquals(destination.defaultLocalDeviceName, applied.defaultLocalDeviceName)
        assertEquals(source.customLocalDeviceName, applied.customLocalDeviceName)
        assertEquals(source.filePickerPreference, applied.filePickerPreference)
        assertEquals(source.pullSyncTarget, applied.pullSyncTarget)
        assertEquals(source.appLanguage, applied.appLanguage)
        assertEquals(source.historyMaxDays, applied.historyMaxDays)
        assertEquals(source.historyMaxCount, applied.historyMaxCount)
        assertEquals(destination.fileSaveTreeUri, applied.fileSaveTreeUri)
        assertEquals(destination.imageSaveTreeUri, applied.imageSaveTreeUri)
        assertEquals(destination.notificationPermissionPrompted, applied.notificationPermissionPrompted)
    }

    @Test
    fun constructorDefersSharedPreferencesResolutionUntilHydration() = runTest(UnconfinedTestDispatcher()) {
        val prefs = FakeSharedPreferences()
        var prefsLookups = 0
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val store = AppSettingsStore(
            sharedPreferences = {
                prefsLookups += 1
                prefs
            },
            backgroundScope = backgroundScope,
            diagnostics = DiagnosticRecorder(),
            defaultLocalDeviceName = "Pixel 9",
            localeBridge = FakeAppLocaleBridge(platformOwnsPersistence = false),
            ioDispatcher = dispatcher,
        )

        assertEquals(0, prefsLookups)
        assertFalse(store.isHydrated)

        store.hydrate()
        assertEquals(1, prefsLookups)
        assertTrue(store.isHydrated)
    }

    @Test
    fun restoreRoundTripsAllPortableFieldsAcrossHydrationAndNeverTouchesDeviceLocalKeys() = runTest(UnconfinedTestDispatcher()) {
        val prefs = FakeSharedPreferences(
            initial = linkedMapOf(
                KEY_FILE_SAVE_TREE_URI to "content://local/files",
                KEY_IMAGE_SAVE_TREE_URI to "content://local/images",
                KEY_NOTIFICATION_PROMPTED to "true",
            ),
        )
        val diagnostics = DiagnosticRecorder()
        val vpnUpdates = mutableListOf<VpnRouting>()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val localeBridge = FakeAppLocaleBridge(platformOwnsPersistence = false)
        val store = newStore(
            prefs = prefs,
            dispatcher = dispatcher,
            diagnostics = diagnostics,
            defaultLocalDeviceName = "Pixel 9",
            localeBridge = localeBridge,
            onVpnRoutingChanged = vpnUpdates::add,
        )
        store.hydrate()
        assertEquals("content://local/files", store.settings.value.fileSaveTreeUri)
        assertEquals("content://local/images", store.settings.value.imageSaveTreeUri)
        assertTrue(store.settings.value.notificationPermissionPrompted)

        val snapshot = PortableSettings.from(
            AppUiSettings(
                themePreference = ThemePreference.DARK,
                colorSeed = AppColorSeed.MINT_GREEN,
                useDynamicColor = true,
                vpnRouting = VpnRouting.LAN_ONLY,
                diagnosticMinLevel = DiagnosticLevel.WARN,
                defaultLocalDeviceName = "Pixel 7",
                customLocalDeviceName = "Work Phone",
                filePickerPreference = FilePickerPreference.CustomApp("org.example.files"),
                pullSyncTarget = PullSyncTarget.Specific("dev-42"),
                appLanguage = AppLanguage.CHINESE,
                historyMaxDays = 90,
                historyMaxCount = 500,
            ),
        )

        prefs.clearTouchedKeys()
        val result = store.restore(snapshot)
        assertNull(result.localeRefreshError)
        assertEquals(DiagnosticLevel.WARN, diagnostics.minLevel)
        assertEquals(listOf(VpnRouting.LAN_ONLY), vpnUpdates)
        for (deviceLocalKey in DEVICE_LOCAL_KEYS) {
            assertFalse("Restore must never touch $deviceLocalKey", deviceLocalKey in prefs.touchedKeys)
        }

        val expected = AppUiSettings(
            themePreference = ThemePreference.DARK,
            colorSeed = AppColorSeed.MINT_GREEN,
            useDynamicColor = true,
            vpnRouting = VpnRouting.LAN_ONLY,
            diagnosticMinLevel = DiagnosticLevel.WARN,
            defaultLocalDeviceName = "Pixel 9",
            customLocalDeviceName = "Work Phone",
            fileSaveTreeUri = "content://local/files",
            imageSaveTreeUri = "content://local/images",
            filePickerPreference = FilePickerPreference.CustomApp("org.example.files"),
            pullSyncTarget = PullSyncTarget.Specific("dev-42"),
            notificationPermissionPrompted = true,
            appLanguage = AppLanguage.CHINESE,
            historyMaxDays = 90,
            historyMaxCount = 500,
        )
        assertEquals(expected, store.settings.value)

        val reloaded = newStore(
            prefs = prefs,
            dispatcher = dispatcher,
            diagnostics = DiagnosticRecorder(),
            defaultLocalDeviceName = "Pixel 9",
            localeBridge = FakeAppLocaleBridge(platformOwnsPersistence = false),
        )
        reloaded.hydrate()
        assertEquals(expected, reloaded.settings.value)
    }

    @Test
    fun restorePreservesOmittedLocalDeviceNameAndClearsKeyWhenMatchingHardwareDefault() = runTest(UnconfinedTestDispatcher()) {
        val prefs = FakeSharedPreferences()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val store = newStore(prefs = prefs, dispatcher = dispatcher, defaultLocalDeviceName = "Pixel 9")
        store.hydrate()
        store.updateLocalDeviceName("Current Phone")

        val omittedName = PortableSettings.from(AppUiSettings(defaultLocalDeviceName = "Pixel 7"))
        assertNull(omittedName.localDeviceName)
        prefs.clearTouchedKeys()
        store.restore(omittedName)
        assertFalse(KEY_LOCAL_DEVICE_NAME in prefs.touchedKeys)
        assertEquals("Current Phone", store.settings.value.customLocalDeviceName)
        assertEquals("Current Phone", reloadSettings(prefs, dispatcher, "Pixel 9").customLocalDeviceName)

        // Explicit source name matching the destination's hardware model clears the custom key on disk.
        store.restore(omittedName.copy(localDeviceName = "Pixel 9"))
        assertFalse(prefs.contains(KEY_LOCAL_DEVICE_NAME))
        assertNull(store.settings.value.customLocalDeviceName)
        assertEquals("Pixel 9", store.settings.value.localDeviceName)
        val afterDefaultReset = reloadSettings(prefs, dispatcher, "Pixel 9")
        assertNull(afterDefaultReset.customLocalDeviceName)
        assertEquals("Pixel 9", afterDefaultReset.localDeviceName)

        store.restore(omittedName.copy(localDeviceName = "  Work Phone  "))
        assertEquals("Work Phone", store.settings.value.customLocalDeviceName)
        assertEquals("Work Phone", reloadSettings(prefs, dispatcher, "Pixel 9").customLocalDeviceName)
    }

    @Test
    fun restoreRemovesStaleCustomFilePickerPackageWhenSwitchingModes() = runTest(UnconfinedTestDispatcher()) {
        val prefs = FakeSharedPreferences()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val store = newStore(prefs = prefs, dispatcher = dispatcher)
        store.hydrate()

        val base = PortableSettings.from(
            AppUiSettings(filePickerPreference = FilePickerPreference.CustomApp("org.example.files")),
        )
        store.restore(base)
        assertEquals(FilePickerPreference.CustomApp("org.example.files"), reloadSettings(prefs, dispatcher).filePickerPreference)
        assertEquals("org.example.files", prefs.getString(KEY_FILE_PICKER_PACKAGE, null))

        store.restore(base.copy(filePicker = PortableFilePicker.SystemDocument))
        assertFalse(prefs.contains(KEY_FILE_PICKER_PACKAGE))
        assertEquals(FilePickerPreference.SystemDocument, reloadSettings(prefs, dispatcher).filePickerPreference)

        store.restore(base.copy(filePicker = PortableFilePicker.CustomApp("org.other.files")))
        store.restore(base.copy(filePicker = PortableFilePicker.SystemContent))
        assertFalse(prefs.contains(KEY_FILE_PICKER_PACKAGE))
        assertEquals(FilePickerPreference.SystemContent, reloadSettings(prefs, dispatcher).filePickerPreference)
    }

    @Test
    fun restorePreservesOmittedPullTargetAndClearsDeviceIdForNonSpecificTargets() = runTest(UnconfinedTestDispatcher()) {
        val prefs = FakeSharedPreferences()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val store = newStore(prefs = prefs, dispatcher = dispatcher)
        store.hydrate()
        store.updatePullSyncTarget(PullSyncTarget.Specific("dev-42"))

        val base = PortableSettings.from(AppUiSettings(), includePullSyncTarget = false)
        assertNull(base.pullTarget)
        prefs.clearTouchedKeys()
        store.restore(base)
        assertFalse(KEY_PULL_SYNC_POLICY in prefs.touchedKeys)
        assertFalse(KEY_PULL_SYNC_DEVICE_ID in prefs.touchedKeys)
        assertEquals(PullSyncTarget.Specific("dev-42"), store.settings.value.pullSyncTarget)
        assertEquals(PullSyncTarget.Specific("dev-42"), reloadSettings(prefs, dispatcher).pullSyncTarget)

        // FirstDevice requires KEY_PULL_SYNC_DEVICE_ID to be removed; a stale ID degrades to Disabled on hydrate.
        store.restore(base.withTarget(PullSyncTarget.FirstDevice))
        assertFalse(prefs.contains(KEY_PULL_SYNC_DEVICE_ID))
        assertEquals(PullSyncTarget.FirstDevice, reloadSettings(prefs, dispatcher).pullSyncTarget)

        store.restore(base.withTarget(PullSyncTarget.Specific("dev-99")))
        assertEquals(PullSyncTarget.Specific("dev-99"), reloadSettings(prefs, dispatcher).pullSyncTarget)

        store.restore(base.withTarget(PullSyncTarget.Disabled))
        assertFalse(prefs.contains(KEY_PULL_SYNC_DEVICE_ID))
        assertEquals(PullSyncTarget.Disabled, reloadSettings(prefs, dispatcher).pullSyncTarget)
    }

    @Test
    fun restoreHandlesLanguagePersistenceDifferentlyBelowAndFromApi33() = runTest(UnconfinedTestDispatcher()) {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)

        // API < 33: SharedPreferences owns KEY_APP_LANGUAGE.
        val legacyPrefs = FakeSharedPreferences()
        val legacyLocale = FakeAppLocaleBridge(platformOwnsPersistence = false)
        val legacyStore = newStore(prefs = legacyPrefs, dispatcher = dispatcher, localeBridge = legacyLocale)
        legacyStore.hydrate()

        val chineseSnapshot = PortableSettings.from(AppUiSettings(appLanguage = AppLanguage.CHINESE))
        assertNull(legacyStore.restore(chineseSnapshot).localeRefreshError)
        assertTrue(legacyLocale.appliedLanguages.isEmpty())
        assertEquals("zh", legacyPrefs.getString(KEY_APP_LANGUAGE, null))
        assertEquals(AppLanguage.CHINESE, reloadSettings(legacyPrefs, dispatcher, localeBridge = legacyLocale).appLanguage)

        assertNull(legacyStore.restore(chineseSnapshot.copy(language = AppLanguage.FOLLOW_SYSTEM)).localeRefreshError)
        assertFalse(legacyPrefs.contains(KEY_APP_LANGUAGE))
        assertEquals(
            AppLanguage.FOLLOW_SYSTEM,
            reloadSettings(legacyPrefs, dispatcher, localeBridge = legacyLocale).appLanguage,
        )

        // API 33+: platform LocaleManager owns persistence; SharedPreferences must not touch KEY_APP_LANGUAGE.
        val platformPrefs = FakeSharedPreferences(initial = linkedMapOf(KEY_APP_LANGUAGE to "en"))
        val platformLocale = FakeAppLocaleBridge(
            platformOwnsPersistence = true,
            platformLanguage = AppLanguage.ENGLISH,
        )
        val platformStore = newStore(prefs = platformPrefs, dispatcher = dispatcher, localeBridge = platformLocale)
        platformStore.hydrate()
        assertEquals(AppLanguage.ENGLISH, platformStore.settings.value.appLanguage)

        platformPrefs.clearTouchedKeys()
        assertNull(platformStore.restore(chineseSnapshot).localeRefreshError)
        assertFalse(KEY_APP_LANGUAGE in platformPrefs.touchedKeys)
        assertEquals(listOf(AppLanguage.CHINESE), platformLocale.appliedLanguages)
        assertEquals(AppLanguage.CHINESE, platformStore.settings.value.appLanguage)
        assertEquals(AppLanguage.CHINESE, reloadSettings(platformPrefs, dispatcher, localeBridge = platformLocale).appLanguage)

        // Restoring the already-active language avoids redundant LocaleManager calls.
        assertNull(platformStore.restore(chineseSnapshot).localeRefreshError)
        assertEquals(listOf(AppLanguage.CHINESE), platformLocale.appliedLanguages)
    }

    @Test
    fun restoreRollsBackOnlyInMemoryLanguageWhenApi33LocaleManagerFails() = runTest(UnconfinedTestDispatcher()) {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val prefs = FakeSharedPreferences()
        val localeBridge = FakeAppLocaleBridge(
            platformOwnsPersistence = true,
            platformLanguage = AppLanguage.ENGLISH,
            applyHandler = { false },
        )
        val store = newStore(prefs = prefs, dispatcher = dispatcher, localeBridge = localeBridge)
        store.hydrate()

        val unavailableSnapshot = PortableSettings.from(
            AppUiSettings(
                themePreference = ThemePreference.DARK,
                appLanguage = AppLanguage.CHINESE,
                historyMaxDays = 14,
            ),
        )
        val unavailableResult = store.restore(unavailableSnapshot)
        assertTrue(unavailableResult.localeRefreshError is IllegalStateException)
        assertEquals(AppLanguage.ENGLISH, store.settings.value.appLanguage)
        assertEquals(ThemePreference.DARK, store.settings.value.themePreference)
        assertEquals(14, store.settings.value.historyMaxDays)
        assertEquals(ThemePreference.DARK, reloadSettings(prefs, dispatcher, localeBridge = localeBridge).themePreference)

        localeBridge.applyHandler = { throw SecurityException("locale blocked") }
        val throwingSnapshot = unavailableSnapshot.copy(
            colorSeed = AppColorSeed.SKY_BLUE,
            language = AppLanguage.FOLLOW_SYSTEM,
        )
        val throwingResult = store.restore(throwingSnapshot)
        assertEquals("locale blocked", throwingResult.localeRefreshError?.message)
        assertEquals(AppLanguage.ENGLISH, store.settings.value.appLanguage)
        assertEquals(AppColorSeed.SKY_BLUE, store.settings.value.colorSeed)
        assertEquals(AppColorSeed.SKY_BLUE, reloadSettings(prefs, dispatcher, localeBridge = localeBridge).colorSeed)
    }

    @Test
    fun restoreKeepsMemoryUnchangedOnCommitFailureAndIsolatesRetentionHookExceptions() = runTest(UnconfinedTestDispatcher()) {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val prefs = FakeSharedPreferences()
        val diagnostics = DiagnosticRecorder()
        val vpnUpdates = mutableListOf<VpnRouting>()
        var retentionCleanups = 0
        var failRetentionCleanup = false
        val localeBridge = FakeAppLocaleBridge(platformOwnsPersistence = true)
        val store = newStore(
            prefs = prefs,
            dispatcher = dispatcher,
            diagnostics = diagnostics,
            localeBridge = localeBridge,
            onHistoryRetentionTightened = {
                retentionCleanups += 1
                if (failRetentionCleanup) throw IllegalStateException("cleanup crashed")
            },
            onVpnRoutingChanged = vpnUpdates::add,
        )
        store.hydrate()
        val initialSettings = store.settings.value
        val initialLevel = diagnostics.minLevel

        prefs.commitSucceeds = false
        val failedSnapshot = PortableSettings.from(
            AppUiSettings(
                themePreference = ThemePreference.DARK,
                vpnRouting = VpnRouting.LAN_AND_RELAY,
                diagnosticMinLevel = DiagnosticLevel.ERROR,
                appLanguage = AppLanguage.CHINESE,
                historyMaxDays = 3,
            ),
        )
        var caught: Throwable? = null
        try {
            store.restore(failedSnapshot)
        } catch (err: IOException) {
            caught = err
        }
        assertNotNull("Failed SharedPreferences.commit() must throw IOException", caught)
        assertEquals(initialSettings, store.settings.value)
        assertEquals(initialLevel, diagnostics.minLevel)
        assertTrue(vpnUpdates.isEmpty())
        assertTrue(localeBridge.appliedLanguages.isEmpty())
        assertEquals(0, retentionCleanups)

        // Looser retention should not trigger cleanup.
        prefs.commitSucceeds = true
        store.restore(PortableSettings.from(AppUiSettings(historyMaxDays = 0, historyMaxCount = 0)))
        assertEquals(0, retentionCleanups)

        // Stricter retention triggers cleanup, and a failing hook must never turn a durable commit into failure.
        failRetentionCleanup = true
        val tightenedResult = store.restore(
            PortableSettings.from(
                AppUiSettings(
                    themePreference = ThemePreference.DARK,
                    historyMaxDays = 7,
                    historyMaxCount = 100,
                ),
            ),
        )
        assertNull(tightenedResult.localeRefreshError)
        assertEquals(1, retentionCleanups)
        assertEquals(ThemePreference.DARK, store.settings.value.themePreference)
        assertEquals(7, reloadSettings(prefs, dispatcher, localeBridge = localeBridge).historyMaxDays)
        val warning = diagnostics.recentEvents().lastOrNull { it.event == "settings.restore.post_commit.failed" }
        assertNotNull(warning)
        assertEquals(DiagnosticLevel.WARN, warning!!.level)
        assertEquals("history_retention_cleanup", warning.fields["target"])
    }

    private fun TestScope.newStore(
        prefs: FakeSharedPreferences,
        dispatcher: CoroutineDispatcher,
        diagnostics: DiagnosticRecorder = DiagnosticRecorder(),
        defaultLocalDeviceName: String = "Pixel 9",
        localeBridge: AppLocaleBridge = FakeAppLocaleBridge(platformOwnsPersistence = false),
        onHistoryRetentionTightened: () -> Unit = {},
        onVpnRoutingChanged: (VpnRouting) -> Unit = {},
    ): AppSettingsStore = AppSettingsStore(
        sharedPreferences = { prefs },
        backgroundScope = backgroundScope,
        diagnostics = diagnostics,
        defaultLocalDeviceName = defaultLocalDeviceName,
        localeBridge = localeBridge,
        ioDispatcher = dispatcher,
        onHistoryRetentionTightened = onHistoryRetentionTightened,
        onVpnRoutingChanged = onVpnRoutingChanged,
    )

    private suspend fun TestScope.reloadSettings(
        prefs: FakeSharedPreferences,
        dispatcher: CoroutineDispatcher,
        defaultLocalDeviceName: String = "Pixel 9",
        localeBridge: AppLocaleBridge = FakeAppLocaleBridge(platformOwnsPersistence = false),
    ): AppUiSettings {
        val reloaded = newStore(
            prefs = prefs,
            dispatcher = dispatcher,
            defaultLocalDeviceName = defaultLocalDeviceName,
            localeBridge = localeBridge,
        )
        reloaded.hydrate()
        return reloaded.settings.value
    }

    private class FakeAppLocaleBridge(
        override val platformOwnsPersistence: Boolean,
        var platformLanguage: AppLanguage = AppLanguage.FOLLOW_SYSTEM,
        var applyHandler: ((AppLanguage) -> Boolean)? = null,
    ) : AppLocaleBridge {
        val appliedLanguages = mutableListOf<AppLanguage>()

        override fun currentLanguage(fallbackStored: AppLanguage): AppLanguage =
            if (platformOwnsPersistence) platformLanguage else fallbackStored

        override fun applyPlatformLocale(language: AppLanguage): Boolean {
            appliedLanguages += language
            applyHandler?.let { return it(language) }
            if (!platformOwnsPersistence) return false
            platformLanguage = language
            return true
        }
    }

    private class FakeSharedPreferences(
        initial: Map<String, Any?> = emptyMap(),
    ) : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>(initial)
        val touchedKeys = LinkedHashSet<String>()
        var commitSucceeds: Boolean = true

        fun clearTouchedKeys() {
            touchedKeys.clear()
        }

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)

        override fun getString(key: String?, defValue: String?): String? =
            if (key != null && data.containsKey(key)) data[key] as? String else defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            if (key != null && data.containsKey(key)) (data[key] as? Set<String>)?.toMutableSet() else defValues

        override fun getInt(key: String?, defValue: Int): Int =
            if (key != null && data.containsKey(key)) (data[key] as? Int) ?: defValue else defValue

        override fun getLong(key: String?, defValue: Long): Long =
            if (key != null && data.containsKey(key)) (data[key] as? Long) ?: defValue else defValue

        override fun getFloat(key: String?, defValue: Float): Float =
            if (key != null && data.containsKey(key)) (data[key] as? Float) ?: defValue else defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            if (key != null && data.containsKey(key)) (data[key] as? Boolean) ?: defValue else defValue

        override fun contains(key: String?): Boolean = key != null && data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = FakeEditor()

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        private inner class FakeEditor : SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) {
                    if (value == null) remove(key) else {
                        removals.remove(key)
                        updates[key] = value
                    }
                }
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) {
                    if (values == null) remove(key) else {
                        removals.remove(key)
                        updates[key] = LinkedHashSet(values)
                    }
                }
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    updates[key] = value
                }
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    updates[key] = value
                }
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    updates[key] = value
                }
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    updates[key] = value
                }
            }

            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) {
                    updates.remove(key)
                    removals.add(key)
                }
            }

            override fun clear(): SharedPreferences.Editor = apply {
                clearAll = true
                updates.clear()
                removals.clear()
            }

            override fun commit(): Boolean {
                if (!commitSucceeds) return false
                applyChanges()
                return true
            }

            override fun apply() {
                applyChanges()
            }

            private fun applyChanges() {
                if (clearAll) {
                    touchedKeys.addAll(data.keys)
                    data.clear()
                }
                for (key in removals) {
                    touchedKeys.add(key)
                    data.remove(key)
                }
                for ((key, value) in updates) {
                    touchedKeys.add(key)
                    data[key] = value
                }
            }
        }
    }

    companion object {
        private const val KEY_LOCAL_DEVICE_NAME = "local_device_name"
        private const val KEY_FILE_SAVE_TREE_URI = "file_save_tree_uri"
        private const val KEY_IMAGE_SAVE_TREE_URI = "image_save_tree_uri"
        private const val KEY_FILE_PICKER_PACKAGE = "file_picker_package"
        private const val KEY_PULL_SYNC_POLICY = "pull_sync_policy"
        private const val KEY_PULL_SYNC_DEVICE_ID = "pull_sync_device_id"
        private const val KEY_NOTIFICATION_PROMPTED = "notification_permission_prompted"
        private const val KEY_APP_LANGUAGE = "app_language"

        private val DEVICE_LOCAL_KEYS = setOf(
            KEY_FILE_SAVE_TREE_URI,
            KEY_IMAGE_SAVE_TREE_URI,
            KEY_NOTIFICATION_PROMPTED,
        )
    }
}
