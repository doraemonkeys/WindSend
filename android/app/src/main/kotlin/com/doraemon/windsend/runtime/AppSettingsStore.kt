package com.doraemon.windsend.runtime

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.edit
import androidx.core.net.toUri
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.history.HistoryRetentionPolicy
import com.doraemon.windsend.platform.AppLanguage
import com.doraemon.windsend.platform.AppLocaleManager
import com.doraemon.windsend.platform.FilePickerPreference
import com.doraemon.windsend.ui.theme.AppColorSeed
import com.doraemon.windsend.ui.theme.ThemePreference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Off-main SharedPreferences store for application-level UI, storage, diagnostic, and sync
 * preferences, keeping [AppGraph] strictly a thin composition root.
 */
class AppSettingsStore(
    private val applicationContext: Context,
    private val backgroundScope: CoroutineScope,
    private val diagnostics: DiagnosticRecorder,
    private val onHistoryRetentionTightened: () -> Unit = {},
) {
    private val defaultLocalDeviceName: String = Build.MODEL
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: AppUiSettings.DEFAULT_LOCAL_DEVICE_NAME

    private val store = SettingsHydrationStore(
        initial = AppUiSettings(
            diagnosticMinLevel = diagnostics.minLevel,
            localDeviceName = defaultLocalDeviceName,
        ),
    )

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
            val theme = prefs.getString(KEY_THEME_PREF, null)
                ?.let { name -> ThemePreference.entries.firstOrNull { it.name == name } }
            val seed = prefs.getString(KEY_COLOR_SEED, null)
                ?.let { name -> AppColorSeed.entries.firstOrNull { it.name == name } }
            val dynamic = prefs.getString(KEY_DYNAMIC_COLOR, null)?.toBooleanStrictOrNull()
            val level = prefs.getString(KEY_LOG_LEVEL, null)
                ?.let { name -> DiagnosticLevel.entries.firstOrNull { it.name == name } }
            val localName = prefs.getString(KEY_LOCAL_DEVICE_NAME, null)
            val fileSaveTree = prefs.getString(KEY_FILE_SAVE_TREE_URI, null)
            val imageSaveTree = prefs.getString(KEY_IMAGE_SAVE_TREE_URI, null)
            val filePickerMode = prefs.getString(KEY_FILE_PICKER_MODE, null)
            val filePickerPackage = prefs.getString(KEY_FILE_PICKER_PACKAGE, null)
            val filePickerPreference = if (filePickerMode != null || filePickerPackage != null) {
                FilePickerPreference.fromPersisted(filePickerMode, filePickerPackage)
            } else {
                null
            }
            val pullSyncPolicy = prefs.getString(KEY_PULL_SYNC_POLICY, null)
                ?.let { name -> PullSyncPolicy.entries.firstOrNull { it.name == name } }
            val pullSyncDeviceId = prefs.getString(KEY_PULL_SYNC_DEVICE_ID, null)
            val notificationPrompted = prefs.getString(KEY_NOTIFICATION_PROMPTED, null)?.toBooleanStrictOrNull()
            val storedLanguage = prefs.getString(KEY_APP_LANGUAGE, null)?.let(AppLanguage::fromLanguageTag)
            val effectiveLanguage = AppLocaleManager.currentLanguage(
                context = applicationContext,
                fallbackStored = storedLanguage ?: AppLanguage.FOLLOW_SYSTEM,
            )
            val historyMaxDays = prefs.getString(KEY_HISTORY_MAX_DAYS, null)?.toIntOrNull()?.coerceAtLeast(0)
            val historyMaxCount = prefs.getString(KEY_HISTORY_MAX_COUNT, null)?.toIntOrNull()?.coerceAtLeast(0)

            val merged = store.applyHydrated(
                themePreference = theme,
                colorSeed = seed,
                useDynamicColor = dynamic,
                diagnosticMinLevel = level,
                localDeviceName = localName,
                fileSaveTreeUri = fileSaveTree,
                imageSaveTreeUri = imageSaveTree,
                filePickerPreference = filePickerPreference,
                pullSyncPolicy = pullSyncPolicy,
                pullSyncDeviceId = pullSyncDeviceId,
                notificationPermissionPrompted = notificationPrompted,
                appLanguage = effectiveLanguage,
                historyMaxDays = historyMaxDays,
                historyMaxCount = historyMaxCount,
            )
            diagnostics.minLevel = merged.diagnosticMinLevel
        } finally {
            hydrated.complete(Unit)
        }
    }

    fun markNotificationPermissionPrompted() {
        store.mutate(SettingField.NOTIFICATION_PERMISSION_PROMPTED) {
            it.copy(notificationPermissionPrompted = true)
        }
        persistSettingAsync(KEY_NOTIFICATION_PROMPTED, "true")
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
        if (!handledByPlatform) {
            persistNullableSettingAsync(KEY_APP_LANGUAGE, language.languageTag)
        }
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
        persistSettingAsync(KEY_THEME_PREF, preference.name)
    }

    fun updateColorSeed(seed: AppColorSeed) {
        // Choosing an explicit palette seed turns off Material You dynamic color immediately
        // so the user always sees their selection take effect right away.
        store.mutate(SettingField.COLOR_SEED, SettingField.USE_DYNAMIC_COLOR) {
            it.copy(colorSeed = seed, useDynamicColor = false)
        }
        backgroundScope.launch {
            applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
                putString(KEY_COLOR_SEED, seed.name)
                putString(KEY_DYNAMIC_COLOR, false.toString())
            }
        }
    }

    fun updateUseDynamicColor(enabled: Boolean) {
        store.mutate(SettingField.USE_DYNAMIC_COLOR) { it.copy(useDynamicColor = enabled) }
        persistSettingAsync(KEY_DYNAMIC_COLOR, enabled.toString())
    }

    fun updateDiagnosticMinLevel(level: DiagnosticLevel) {
        diagnostics.minLevel = level
        store.mutate(SettingField.DIAGNOSTIC_MIN_LEVEL) { it.copy(diagnosticMinLevel = level) }
        persistSettingAsync(KEY_LOG_LEVEL, level.name)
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
        persistSettingAsync(KEY_LOCAL_DEVICE_NAME, sanitized)
    }

    fun updateHistoryMaxDays(days: Int) {
        val sanitized = days.coerceAtLeast(0)
        var previous: AppUiSettings? = null
        val updated = store.mutate(SettingField.HISTORY_MAX_DAYS) { current ->
            previous = current
            current.copy(historyMaxDays = sanitized)
        }
        persistSettingAsync(KEY_HISTORY_MAX_DAYS, sanitized.toString())
        notifyIfHistoryRetentionTightened(previous, updated)
    }

    fun updateHistoryMaxCount(count: Int) {
        val sanitized = count.coerceAtLeast(0)
        var previous: AppUiSettings? = null
        val updated = store.mutate(SettingField.HISTORY_MAX_COUNT) { current ->
            previous = current
            current.copy(historyMaxCount = sanitized)
        }
        persistSettingAsync(KEY_HISTORY_MAX_COUNT, sanitized.toString())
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
        backgroundScope.launch {
            applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
                putString(KEY_FILE_PICKER_MODE, preference.wireMode)
                if (customPackage == null) {
                    remove(KEY_FILE_PICKER_PACKAGE)
                } else {
                    putString(KEY_FILE_PICKER_PACKAGE, customPackage)
                }
            }
        }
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

    fun updatePullSyncTarget(policy: PullSyncPolicy, deviceId: String? = null) {
        val effectiveId = if (policy == PullSyncPolicy.SPECIFIC_DEVICE) {
            deviceId?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        val effectivePolicy = if (policy == PullSyncPolicy.SPECIFIC_DEVICE && effectiveId == null) {
            PullSyncPolicy.FIRST_DEVICE
        } else {
            policy
        }
        store.mutate(SettingField.PULL_SYNC_TARGET) {
            it.copy(pullSyncPolicy = effectivePolicy, pullSyncDeviceId = effectiveId)
        }
        backgroundScope.launch {
            applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
                putString(KEY_PULL_SYNC_POLICY, effectivePolicy.name)
                if (effectiveId == null) remove(KEY_PULL_SYNC_DEVICE_ID) else putString(KEY_PULL_SYNC_DEVICE_ID, effectiveId)
            }
        }
    }

    fun onDeviceDeleted(deviceId: String) {
        val current = settings.value
        if (current.pullSyncPolicy == PullSyncPolicy.SPECIFIC_DEVICE && current.pullSyncDeviceId == deviceId) {
            updatePullSyncTarget(PullSyncPolicy.FIRST_DEVICE, null)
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

    private fun persistSettingAsync(key: String, value: String) {
        backgroundScope.launch {
            applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit { putString(key, value) }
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
