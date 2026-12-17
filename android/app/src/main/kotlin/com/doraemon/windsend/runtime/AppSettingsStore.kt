package com.doraemon.windsend.runtime

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import androidx.core.content.edit
import androidx.core.net.toUri
import com.doraemon.windsend.data.ConfigurationFile
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.history.HistoryRetentionPolicy
import com.doraemon.windsend.platform.AppLanguage
import com.doraemon.windsend.platform.AppLocaleManager
import com.doraemon.windsend.platform.FilePickerPreference
import com.doraemon.windsend.platform.VpnRouting
import com.doraemon.windsend.ui.theme.AppColorSeed
import com.doraemon.windsend.ui.theme.ThemePreference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class AppSettingsStore internal constructor(
    private val configuration: ConfigurationFile,
    private val applicationContext: Context,
    private val backgroundScope: CoroutineScope,
    private val diagnostics: DiagnosticRecorder,
    private val onHistoryRetentionTightened: () -> Unit = {},
    onVpnRoutingChanged: (VpnRouting) -> Unit = {},
) {
    private val defaultLocalDeviceName: String = Build.MODEL
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: AppUiSettings.DEFAULT_LOCAL_DEVICE_NAME

    private val defaults = AppUiSettings(
        diagnosticMinLevel = diagnostics.minLevel,
        localDeviceName = defaultLocalDeviceName,
    )
    private val store = SettingsHydrationStore(initial = defaults, onVpnRoutingChanged = onVpnRoutingChanged)

    private val preferenceWrites = Mutex()
    private val hydrated = CompletableDeferred<Unit>()

    val settings: StateFlow<AppUiSettings> = store.settings

    val isHydrated: Boolean
        get() = hydrated.isCompleted

    suspend fun awaitHydrated() {
        if (hydrated.isCompleted) return
        hydrated.await()
    }

    suspend fun hydrate() {
        try {
            val prefs = applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val saved = try {
                configuration.read().settings ?: prefs.initialPortableSettings()
            } catch (failure: Exception) {
                // An unreadable snapshot must never reactivate a previous clipboard or VPN policy.
                recordStorageFailure("settings.load.failed", failure)
                PortableSettings.from(defaults)
            }
            val merged = store.applyHydrated(
                themePreference = saved.theme,
                colorSeed = saved.colorSeed,
                useDynamicColor = saved.dynamicColor,
                vpnRouting = saved.vpnRouting,
                diagnosticMinLevel = saved.diagnosticLevel,
                localDeviceName = saved.localDeviceName,
                fileSaveTreeUri = prefs.getString(KEY_FILE_SAVE_TREE_URI, null),
                imageSaveTreeUri = prefs.getString(KEY_IMAGE_SAVE_TREE_URI, null),
                filePickerPreference = saved.picker,
                pullSyncTarget = saved.pullTarget,
                notificationPermissionPrompted = prefs.getString(KEY_NOTIFICATION_PROMPTED, null)?.toBooleanStrictOrNull(),
                appLanguage = AppLocaleManager.currentLanguage(applicationContext, saved.language),
                historyMaxDays = saved.historyMaxDays,
                historyMaxCount = saved.historyMaxCount,
            )
            diagnostics.minLevel = merged.diagnosticMinLevel
        } finally {
            hydrated.complete(Unit)
        }
    }

    // Existing installs seed their first snapshot from these keys. Only installation-bound
    // directory grants and notification state continue to be written to SharedPreferences.
    private fun SharedPreferences.initialPortableSettings(): PortableSettings {
        fun value(key: String) = getString(key, null)
        val theme = value(KEY_THEME_PREF)
        val seed = value(KEY_COLOR_SEED)
        val level = value(KEY_LOG_LEVEL)
        val initial = defaults.copy(
            themePreference = ThemePreference.entries.firstOrNull { it.name == theme }
                ?: defaults.themePreference,
            colorSeed = AppColorSeed.entries.firstOrNull { it.name == seed } ?: defaults.colorSeed,
            useDynamicColor = value(KEY_DYNAMIC_COLOR)?.toBooleanStrictOrNull() ?: defaults.useDynamicColor,
            vpnRouting = VpnRouting.fromPersisted(value(KEY_VPN_ROUTING)),
            diagnosticMinLevel = DiagnosticLevel.entries.firstOrNull { it.name == level }
                ?: defaults.diagnosticMinLevel,
            localDeviceName = value(KEY_LOCAL_DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: defaultLocalDeviceName,
            filePickerPreference = FilePickerPreference.fromPersisted(value(KEY_FILE_PICKER_MODE), value(KEY_FILE_PICKER_PACKAGE)),
            pullSyncTarget = PullSyncTarget.fromPersisted(value(KEY_PULL_SYNC_POLICY), value(KEY_PULL_SYNC_DEVICE_ID)),
            appLanguage = AppLanguage.fromLanguageTag(value(KEY_APP_LANGUAGE)),
            historyMaxDays = value(KEY_HISTORY_MAX_DAYS)?.toIntOrNull()?.coerceAtLeast(0) ?: defaults.historyMaxDays,
            historyMaxCount = value(KEY_HISTORY_MAX_COUNT)?.toIntOrNull()?.coerceAtLeast(0) ?: defaults.historyMaxCount,
        )
        return PortableSettings.from(initial)
    }

    private fun recordStorageFailure(event: String, failure: Exception) {
        // Serialization failures can quote input containing pairing keys.
        diagnostics.record(
            level = DiagnosticLevel.ERROR,
            stage = DiagnosticStage.STORAGE,
            event = event,
            opId = diagnostics.nextOperationId(),
            fields = mapOf("errorType" to failure.javaClass.simpleName),
        )
    }

    fun markNotificationPermissionPrompted() {
        store.mutate(SettingField.NOTIFICATION_PERMISSION_PROMPTED) {
            it.copy(notificationPermissionPrompted = true)
        }
        persistNullableSettingAsync(KEY_NOTIFICATION_PROMPTED, "true")
    }

    fun syncPlatformLanguage() {
        val current = settings.value.appLanguage
        val platformLanguage = AppLocaleManager.currentLanguage(
            context = applicationContext,
            fallbackStored = current,
        )
        if (platformLanguage != current) {
            store.mutate(SettingField.APP_LANGUAGE) { it.copy(appLanguage = platformLanguage) }
        }
    }

    fun updateAppLanguage(language: AppLanguage) {
        store.mutate(SettingField.APP_LANGUAGE) { it.copy(appLanguage = language) }
        val handledByPlatform = AppLocaleManager.applyPlatformLocale(applicationContext, language)
        persistPortableAsync()
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.UI,
            event = "ui.language.changed",
            fields = mapOf(
                "language" to (language.languageTag ?: "system"),
                "platformLocaleManager" to handledByPlatform.toString(),
            ),
        )
    }

    fun updateThemePreference(preference: ThemePreference) {
        store.mutate(SettingField.THEME_PREFERENCE) { it.copy(themePreference = preference) }
        persistPortableAsync()
    }

    fun updateColorSeed(seed: AppColorSeed) {
        // Choosing an explicit palette seed turns off Material You dynamic color immediately
        // so the user always sees their selection take effect right away.
        store.mutate(SettingField.COLOR_SEED, SettingField.USE_DYNAMIC_COLOR) {
            it.copy(colorSeed = seed, useDynamicColor = false)
        }
        persistPortableAsync()
    }

    fun updateUseDynamicColor(enabled: Boolean) {
        store.mutate(SettingField.USE_DYNAMIC_COLOR) { it.copy(useDynamicColor = enabled) }
        persistPortableAsync()
    }

    fun updateVpnRouting(policy: VpnRouting) {
        store.mutate(SettingField.VPN_ROUTING) { it.copy(vpnRouting = policy) }
        persistPortableAsync()
    }

    fun updateDiagnosticMinLevel(level: DiagnosticLevel) {
        diagnostics.minLevel = level
        store.mutate(SettingField.DIAGNOSTIC_MIN_LEVEL) { it.copy(diagnosticMinLevel = level) }
        persistPortableAsync()
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.UI,
            event = "diagnostics.level.changed",
            fields = mapOf("minLevel" to level.name),
        )
    }

    fun updateLocalDeviceName(rawName: String) {
        val sanitized = rawName.trim().ifEmpty { defaultLocalDeviceName }
        store.mutate(SettingField.LOCAL_DEVICE_NAME) { it.copy(localDeviceName = sanitized) }
        persistPortableAsync()
    }

    fun updateHistoryMaxDays(days: Int) {
        val sanitized = days.coerceAtLeast(0)
        var previous: AppUiSettings? = null
        val updated = store.mutate(SettingField.HISTORY_MAX_DAYS) { current ->
            previous = current
            current.copy(historyMaxDays = sanitized)
        }
        persistPortableAsync()
        notifyIfHistoryRetentionTightened(previous, updated)
    }

    fun updateHistoryMaxCount(count: Int) {
        val sanitized = count.coerceAtLeast(0)
        var previous: AppUiSettings? = null
        val updated = store.mutate(SettingField.HISTORY_MAX_COUNT) { current ->
            previous = current
            current.copy(historyMaxCount = sanitized)
        }
        persistPortableAsync()
        notifyIfHistoryRetentionTightened(previous, updated)
    }

    private fun notifyIfHistoryRetentionTightened(previous: AppUiSettings?, updated: AppUiSettings) {
        val prev = previous ?: return
        val prevPolicy = HistoryRetentionPolicy(prev.historyMaxDays, prev.historyMaxCount)
        val nextPolicy = HistoryRetentionPolicy(updated.historyMaxDays, updated.historyMaxCount)
        if (nextPolicy.isStricterThan(prevPolicy)) {
            onHistoryRetentionTightened()
        }
    }

    fun updateFileSaveTreeUri(treeUri: Uri?) {
        val previous = settings.value.fileSaveTreeUri
        val next = treeUri?.toString()
        if (treeUri != null) {
            takePersistableTreePermission(treeUri)
        }
        store.mutate(SettingField.FILE_SAVE_TREE_URI) { it.copy(fileSaveTreeUri = next) }
        persistNullableSettingAsync(KEY_FILE_SAVE_TREE_URI, next)
        releaseOldTreePermissionIfUnused(previous, keepUris = setOfNotNull(next, settings.value.imageSaveTreeUri))
    }

    fun updateImageSaveTreeUri(treeUri: Uri?) {
        val previous = settings.value.imageSaveTreeUri
        val next = treeUri?.toString()
        if (treeUri != null) {
            takePersistableTreePermission(treeUri)
        }
        store.mutate(SettingField.IMAGE_SAVE_TREE_URI) { it.copy(imageSaveTreeUri = next) }
        persistNullableSettingAsync(KEY_IMAGE_SAVE_TREE_URI, next)
        releaseOldTreePermissionIfUnused(previous, keepUris = setOfNotNull(next, settings.value.fileSaveTreeUri))
    }

    fun updateFilePickerPreference(preference: FilePickerPreference) {
        store.mutate(SettingField.FILE_PICKER) { it.copy(filePickerPreference = preference) }
        val customPackage = (preference as? FilePickerPreference.CustomApp)?.packageName
        persistPortableAsync()
        val fields = LinkedHashMap<String, String>(2).apply {
            put("mode", preference.wireMode)
            if (customPackage != null) {
                put("targetPackage", customPackage)
            }
        }
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.UI,
            event = "ui.file_picker.changed",
            fields = fields,
        )
    }

    fun updatePullSyncTarget(target: PullSyncTarget) {
        store.mutate(SettingField.PULL_SYNC_TARGET) { it.copy(pullSyncTarget = target) }
        persistPortableAsync()
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.UI,
            event = "ui.pull_sync.changed",
            opId = diagnostics.nextOperationId(),
            deviceId = (target as? PullSyncTarget.Specific)?.deviceId,
            fields = mapOf("policy" to target.wirePolicy),
        )
    }

    suspend fun onDeviceDeleted(deviceId: String) {
        awaitHydrated()
        if (!store.disablePullSyncForDeletedDevice(deviceId)) return
        persistPortableAsync()
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.UI,
            event = "ui.pull_sync.device_deleted",
            opId = diagnostics.nextOperationId(),
            deviceId = deviceId,
        )
    }

    private fun persistPortableAsync() {
        backgroundScope.launch {
            awaitHydrated()
            // A delayed writer must never re-enable a revoked VPN policy or a stale sync target.
            preferenceWrites.withLock {
                val snapshot = PortableSettings.from(settings.value)
                try {
                    configuration.update { it.copy(settings = snapshot) }
                } catch (failure: Exception) {
                    recordStorageFailure("settings.save.failed", failure)
                }
            }
        }
    }

    internal suspend fun restore(snapshot: PortableSettings?, commit: suspend (PortableSettings?) -> Unit) {
        awaitHydrated()
        preferenceWrites.withLock {
            withContext(NonCancellable + Dispatchers.IO) {
                commit(snapshot)
                if (snapshot == null) return@withContext
                val before = settings.value
                val after = store.mutate { snapshot.applyTo(it) }
                diagnostics.minLevel = after.diagnosticMinLevel
                notifyIfHistoryRetentionTightened(before, after)
                if (before.appLanguage != after.appLanguage) {
                    AppLocaleManager.applyPlatformLocale(applicationContext, after.appLanguage)
                }
            }
        }
    }

    private fun takePersistableTreePermission(treeUri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching {
            applicationContext.contentResolver.takePersistableUriPermission(treeUri, flags)
        }
    }

    private fun releaseOldTreePermissionIfUnused(previousUriString: String?, keepUris: Set<String>) {
        if (previousUriString.isNullOrBlank() || previousUriString in keepUris) return
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching {
            applicationContext.contentResolver.releasePersistableUriPermission(previousUriString.toUri(), flags)
        }
    }

    private fun persistNullableSettingAsync(key: String, value: String?) {
        backgroundScope.launch {
            applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit {
                    if (value.isNullOrBlank()) remove(key) else putString(key, value)
                }
        }
    }

    companion object {
        private const val PREFS_NAME = "windsend_preferences"
        private const val KEY_THEME_PREF = "theme_pref"
        private const val KEY_COLOR_SEED = "color_seed"
        private const val KEY_DYNAMIC_COLOR = "dynamic_color"
        private const val KEY_VPN_ROUTING = "vpn_routing"
        private const val KEY_LOG_LEVEL = "diagnostic_min_level"
        private const val KEY_LOCAL_DEVICE_NAME = "local_device_name"
        private const val KEY_FILE_SAVE_TREE_URI = "file_save_tree_uri"
        private const val KEY_IMAGE_SAVE_TREE_URI = "image_save_tree_uri"
        private const val KEY_FILE_PICKER_MODE = "file_picker_mode"
        private const val KEY_FILE_PICKER_PACKAGE = "file_picker_package"
        private const val KEY_PULL_SYNC_POLICY = "pull_sync_policy"
        private const val KEY_PULL_SYNC_DEVICE_ID = "pull_sync_device_id"
        private const val KEY_NOTIFICATION_PROMPTED = "notification_permission_prompted"
        private const val KEY_APP_LANGUAGE = "app_language"
        private const val KEY_HISTORY_MAX_DAYS = "history_max_days"
        private const val KEY_HISTORY_MAX_COUNT = "history_max_count"
    }
}
