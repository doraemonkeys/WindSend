package com.doraemon.windsend.runtime

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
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
import com.doraemon.windsend.platform.VpnRouting
import com.doraemon.windsend.ui.theme.AppColorSeed
import com.doraemon.windsend.ui.theme.ThemePreference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

internal data class SettingsRestoreResult(val localeRefreshError: Throwable? = null)

internal interface AppLocaleBridge {
    /** True on Android 13+ where framework LocaleManager owns persisted app locale instead of SharedPreferences. */
    val platformOwnsPersistence: Boolean

    fun currentLanguage(fallbackStored: AppLanguage): AppLanguage

    fun applyPlatformLocale(language: AppLanguage): Boolean
}

internal interface TreeUriPermissionStore {
    fun takePersistable(treeUri: Uri) = Unit

    fun releasePersistable(treeUriString: String) = Unit

    data object NoOp : TreeUriPermissionStore
}

private class AndroidAppLocaleBridge(
    private val applicationContext: Context,
) : AppLocaleBridge {
    override val platformOwnsPersistence: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    override fun currentLanguage(fallbackStored: AppLanguage): AppLanguage =
        AppLocaleManager.currentLanguage(applicationContext, fallbackStored)

    override fun applyPlatformLocale(language: AppLanguage): Boolean =
        AppLocaleManager.applyPlatformLocale(applicationContext, language)
}

private class AndroidTreeUriPermissionStore(
    private val applicationContext: Context,
) : TreeUriPermissionStore {
    override fun takePersistable(treeUri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching {
            applicationContext.contentResolver.takePersistableUriPermission(treeUri, flags)
        }
    }

    override fun releasePersistable(treeUriString: String) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching {
            applicationContext.contentResolver.releasePersistableUriPermission(treeUriString.toUri(), flags)
        }
    }
}

/**
 * Off-main SharedPreferences store for application-level UI, storage, diagnostic, and sync
 * preferences, keeping [AppGraph] strictly a thin composition root and keeping settings fault-
 * isolated from paired device storage.
 */
class AppSettingsStore internal constructor(
    private val sharedPreferences: () -> SharedPreferences,
    private val backgroundScope: CoroutineScope,
    private val diagnostics: DiagnosticRecorder,
    private val defaultLocalDeviceName: String,
    private val localeBridge: AppLocaleBridge,
    private val treePermissions: TreeUriPermissionStore = TreeUriPermissionStore.NoOp,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onHistoryRetentionTightened: () -> Unit = {},
    onVpnRoutingChanged: (VpnRouting) -> Unit = {},
) {
    constructor(
        applicationContext: Context,
        backgroundScope: CoroutineScope,
        diagnostics: DiagnosticRecorder,
        onHistoryRetentionTightened: () -> Unit = {},
        onVpnRoutingChanged: (VpnRouting) -> Unit = {},
    ) : this(
        // Resolve SharedPreferences lazily off the main thread so constructing AppSettingsStore
        // inside AppGraph never triggers cold-start disk I/O.
        sharedPreferences = { applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) },
        backgroundScope = backgroundScope,
        diagnostics = diagnostics,
        defaultLocalDeviceName = resolveHardwareDefaultLocalDeviceName(),
        localeBridge = AndroidAppLocaleBridge(applicationContext),
        treePermissions = AndroidTreeUriPermissionStore(applicationContext),
        onHistoryRetentionTightened = onHistoryRetentionTightened,
        onVpnRoutingChanged = onVpnRoutingChanged,
    )

    private val store = SettingsHydrationStore(
        onVpnRoutingChanged = onVpnRoutingChanged,
        initial = AppUiSettings(
            diagnosticMinLevel = diagnostics.minLevel,
            defaultLocalDeviceName = defaultLocalDeviceName,
        ),
    )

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
            val prefs = sharedPreferences()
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
            val pullSyncTarget = PullSyncTarget.fromPersisted(
                policy = prefs.getString(KEY_PULL_SYNC_POLICY, null),
                deviceId = prefs.getString(KEY_PULL_SYNC_DEVICE_ID, null),
            )
            val notificationPrompted = prefs.getString(KEY_NOTIFICATION_PROMPTED, null)?.toBooleanStrictOrNull()
            val storedLanguage = prefs.getString(KEY_APP_LANGUAGE, null)?.let(AppLanguage::fromLanguageTag)
            val effectiveLanguage = localeBridge.currentLanguage(
                fallbackStored = storedLanguage ?: AppLanguage.FOLLOW_SYSTEM,
            )
            val historyMaxDays = prefs.getString(KEY_HISTORY_MAX_DAYS, null)?.toIntOrNull()?.coerceAtLeast(0)
            val historyMaxCount = prefs.getString(KEY_HISTORY_MAX_COUNT, null)?.toIntOrNull()?.coerceAtLeast(0)

            val merged = store.applyHydrated(
                themePreference = theme,
                colorSeed = seed,
                useDynamicColor = dynamic,
                vpnRouting = VpnRouting.fromPersisted(prefs.getString(KEY_VPN_ROUTING, null)),
                diagnosticMinLevel = level,
                customLocalDeviceName = localName,
                fileSaveTreeUri = fileSaveTree,
                imageSaveTreeUri = imageSaveTree,
                filePickerPreference = filePickerPreference,
                pullSyncTarget = pullSyncTarget,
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
        editPrefsAsync {
            putString(KEY_NOTIFICATION_PROMPTED, settings.value.notificationPermissionPrompted.toString())
        }
    }

    fun syncPlatformLanguage() {
        val current = settings.value.appLanguage
        val platformLanguage = localeBridge.currentLanguage(fallbackStored = current)
        if (platformLanguage != current) {
            store.mutate(SettingField.APP_LANGUAGE) { it.copy(appLanguage = platformLanguage) }
        }
    }

    fun updateAppLanguage(language: AppLanguage) {
        store.mutate(SettingField.APP_LANGUAGE) { it.copy(appLanguage = language) }
        val handledByPlatform = localeBridge.applyPlatformLocale(language)
        if (!handledByPlatform) {
            editPrefsAsync {
                putNullableString(KEY_APP_LANGUAGE, settings.value.appLanguage.languageTag)
            }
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
        editPrefsAsync { putString(KEY_THEME_PREF, settings.value.themePreference.name) }
    }

    fun updateColorSeed(seed: AppColorSeed) {
        // Choosing an explicit palette seed turns off Material You dynamic color immediately
        // so the user always sees their selection take effect right away.
        store.mutate(SettingField.COLOR_SEED, SettingField.USE_DYNAMIC_COLOR) {
            it.copy(colorSeed = seed, useDynamicColor = false)
        }
        editPrefsAsync {
            val current = settings.value
            putString(KEY_COLOR_SEED, current.colorSeed.name)
            putString(KEY_DYNAMIC_COLOR, current.useDynamicColor.toString())
        }
    }

    fun updateUseDynamicColor(enabled: Boolean) {
        store.mutate(SettingField.USE_DYNAMIC_COLOR) { it.copy(useDynamicColor = enabled) }
        editPrefsAsync { putString(KEY_DYNAMIC_COLOR, settings.value.useDynamicColor.toString()) }
    }

    fun updateVpnRouting(policy: VpnRouting) {
        store.mutate(SettingField.VPN_ROUTING) { it.copy(vpnRouting = policy) }
        editPrefsAsync {
            // An out-of-order write must never re-enable bypass after the user turns it off.
            putString(KEY_VPN_ROUTING, settings.value.vpnRouting.name)
        }
    }

    fun updateDiagnosticMinLevel(level: DiagnosticLevel) {
        diagnostics.minLevel = level
        store.mutate(SettingField.DIAGNOSTIC_MIN_LEVEL) { it.copy(diagnosticMinLevel = level) }
        editPrefsAsync { putString(KEY_LOG_LEVEL, settings.value.diagnosticMinLevel.name) }
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.UI,
            event = "diagnostics.level.changed",
            fields = mapOf("minLevel" to level.name),
        )
    }

    fun updateLocalDeviceName(rawName: String?) {
        store.mutate(SettingField.LOCAL_DEVICE_NAME) { it.withLocalDeviceName(rawName) }
        editPrefsAsync {
            putNullableString(KEY_LOCAL_DEVICE_NAME, settings.value.customLocalDeviceName)
        }
    }

    fun updateHistoryMaxDays(days: Int) {
        val sanitized = days.coerceAtLeast(0)
        var previous: AppUiSettings? = null
        val updated = store.mutate(SettingField.HISTORY_MAX_DAYS) { current ->
            previous = current
            current.copy(historyMaxDays = sanitized)
        }
        editPrefsAsync { putString(KEY_HISTORY_MAX_DAYS, settings.value.historyMaxDays.toString()) }
        notifyIfHistoryRetentionTightened(previous, updated)
    }

    fun updateHistoryMaxCount(count: Int) {
        val sanitized = count.coerceAtLeast(0)
        var previous: AppUiSettings? = null
        val updated = store.mutate(SettingField.HISTORY_MAX_COUNT) { current ->
            previous = current
            current.copy(historyMaxCount = sanitized)
        }
        editPrefsAsync { putString(KEY_HISTORY_MAX_COUNT, settings.value.historyMaxCount.toString()) }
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
        editPrefsAsync { putNullableString(KEY_FILE_SAVE_TREE_URI, settings.value.fileSaveTreeUri) }
        releaseOldTreePermissionIfUnused(previous, keepUris = setOfNotNull(next, settings.value.imageSaveTreeUri))
    }

    fun updateImageSaveTreeUri(treeUri: Uri?) {
        val previous = settings.value.imageSaveTreeUri
        val next = treeUri?.toString()
        if (treeUri != null) {
            takePersistableTreePermission(treeUri)
        }
        store.mutate(SettingField.IMAGE_SAVE_TREE_URI) { it.copy(imageSaveTreeUri = next) }
        editPrefsAsync { putNullableString(KEY_IMAGE_SAVE_TREE_URI, settings.value.imageSaveTreeUri) }
        releaseOldTreePermissionIfUnused(previous, keepUris = setOfNotNull(next, settings.value.fileSaveTreeUri))
    }

    fun updateFilePickerPreference(preference: FilePickerPreference) {
        store.mutate(SettingField.FILE_PICKER) { it.copy(filePickerPreference = preference) }
        val customPackage = (preference as? FilePickerPreference.CustomApp)?.packageName
        editPrefsAsync {
            val current = settings.value.filePickerPreference
            val currentPackage = (current as? FilePickerPreference.CustomApp)?.packageName
            putString(KEY_FILE_PICKER_MODE, current.wireMode)
            if (currentPackage == null) {
                remove(KEY_FILE_PICKER_PACKAGE)
            } else {
                putString(KEY_FILE_PICKER_PACKAGE, currentPackage)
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

    fun updatePullSyncTarget(target: PullSyncTarget) {
        store.mutate(SettingField.PULL_SYNC_TARGET) { it.copy(pullSyncTarget = target) }
        persistPullSyncTargetAsync()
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
        persistPullSyncTargetAsync()
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.UI,
            event = "ui.pull_sync.device_deleted",
            opId = diagnostics.nextOperationId(),
            deviceId = deviceId,
        )
    }

    internal suspend fun restore(snapshot: PortableSettings): SettingsRestoreResult {
        awaitHydrated()
        return preferenceWrites.withLock {
            withContext(NonCancellable + ioDispatcher) {
                val committed = sharedPreferences()
                    .edit()
                    .apply { writePortableSnapshot(snapshot) }
                    .commit()
                if (!committed) throw IOException("Failed to persist restored preferences")
                val before = settings.value
                val localeError = if (before.appLanguage != snapshot.language) {
                    applyRestoredPlatformLocale(snapshot.language)
                } else {
                    null
                }
                val effectiveSnapshot = if (localeError != null && localeBridge.platformOwnsPersistence) {
                    // On API 33+, LocaleManager is the source of truth; never publish an unpersisted language.
                    snapshot.copy(language = before.appLanguage)
                } else {
                    snapshot
                }
                val after = store.mutate(*PORTABLE_SETTING_FIELDS) { effectiveSnapshot.applyTo(it) }
                diagnostics.minLevel = after.diagnosticMinLevel
                // Preferences are already durable on disk; post-commit hooks must never turn a
                // succeeded commit into a false PartialCommit or restore failure.
                runPostCommitSideEffect("history_retention_cleanup") {
                    notifyIfHistoryRetentionTightened(before, after)
                }
                SettingsRestoreResult(localeRefreshError = localeError)
            }
        }
    }

    private inline fun runPostCommitSideEffect(target: String, block: () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            diagnostics.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.STORAGE,
                event = "settings.restore.post_commit.failed",
                fields = mapOf(
                    "target" to target,
                    "errorType" to error::class.java.simpleName,
                ),
            )
        }
    }

    private fun applyRestoredPlatformLocale(language: AppLanguage): Throwable? {
        if (!localeBridge.platformOwnsPersistence) return null
        return try {
            val handled = localeBridge.applyPlatformLocale(language)
            if (handled) null else IllegalStateException("Platform LocaleManager is unavailable")
        } catch (err: Exception) {
            err
        }
    }

    private fun SharedPreferences.Editor.writePortableSnapshot(snapshot: PortableSettings) {
        putString(KEY_THEME_PREF, snapshot.theme.name)
        putString(KEY_COLOR_SEED, snapshot.colorSeed.name)
        putString(KEY_DYNAMIC_COLOR, snapshot.dynamicColor.toString())
        putString(KEY_VPN_ROUTING, snapshot.vpnRouting.name)
        putString(KEY_LOG_LEVEL, snapshot.diagnosticLevel.name)
        if (snapshot.localDeviceName != null) {
            putNullableString(
                KEY_LOCAL_DEVICE_NAME,
                AppUiSettings.normalizeCustomLocalDeviceName(snapshot.localDeviceName, defaultLocalDeviceName),
            )
        }
        val picker = snapshot.picker
        putString(KEY_FILE_PICKER_MODE, picker.wireMode)
        if (picker is FilePickerPreference.CustomApp) {
            putString(KEY_FILE_PICKER_PACKAGE, picker.packageName)
        } else {
            remove(KEY_FILE_PICKER_PACKAGE)
        }
        snapshot.pullTarget?.let { target ->
            putString(KEY_PULL_SYNC_POLICY, target.wirePolicy)
            if (target is PullSyncTarget.Specific) {
                putString(KEY_PULL_SYNC_DEVICE_ID, target.deviceId)
            } else {
                remove(KEY_PULL_SYNC_DEVICE_ID)
            }
        }
        if (!localeBridge.platformOwnsPersistence) {
            putNullableString(KEY_APP_LANGUAGE, snapshot.language.languageTag)
        }
        putString(KEY_HISTORY_MAX_DAYS, snapshot.historyMaxDays.toString())
        putString(KEY_HISTORY_MAX_COUNT, snapshot.historyMaxCount.toString())
    }

    private fun persistPullSyncTargetAsync() {
        editPrefsAsync {
            // Deletion and a new selection can race on different dispatchers. A late writer must
            // persist the current choice, never restore a stale device or undo the new selection.
            val target = settings.value.pullSyncTarget
            putString(KEY_PULL_SYNC_POLICY, target.wirePolicy)
            if (target is PullSyncTarget.Specific) {
                putString(KEY_PULL_SYNC_DEVICE_ID, target.deviceId)
            } else {
                remove(KEY_PULL_SYNC_DEVICE_ID)
            }
        }
    }

    private fun takePersistableTreePermission(treeUri: Uri) {
        treePermissions.takePersistable(treeUri)
    }

    private fun releaseOldTreePermissionIfUnused(previousUriString: String?, keepUris: Set<String>) {
        if (previousUriString.isNullOrBlank() || previousUriString in keepUris) return
        treePermissions.releasePersistable(previousUriString)
    }

    private fun editPrefsAsync(block: SharedPreferences.Editor.() -> Unit) {
        backgroundScope.launch {
            preferenceWrites.withLock {
                sharedPreferences().edit(action = block)
            }
        }
    }

    private fun SharedPreferences.Editor.putNullableString(key: String, value: String?) {
        if (value.isNullOrBlank()) remove(key) else putString(key, value)
    }

    companion object {
        private val PORTABLE_SETTING_FIELDS: Array<SettingField> =
            SettingField.portableFields.toTypedArray()

        private fun resolveHardwareDefaultLocalDeviceName(): String = Build.MODEL
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: AppUiSettings.DEFAULT_LOCAL_DEVICE_NAME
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
