package com.doraemon.windsend.runtime

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.history.HistoryRetentionPolicy
import com.doraemon.windsend.platform.AppLanguage
import com.doraemon.windsend.platform.FilePickerPreference
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.ui.theme.AppColorSeed
import com.doraemon.windsend.ui.theme.ThemePreference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Explicit pull-to-refresh clipboard sync target policy on the Home canvas.
 */
enum class PullSyncPolicy {
    FIRST_DEVICE,
    SPECIFIC_DEVICE,
    DISABLED,
}

data class AppUiSettings(
    val themePreference: ThemePreference = ThemePreference.FOLLOW_SYSTEM,
    val colorSeed: AppColorSeed = AppColorSeed.BASELINE,
    val useDynamicColor: Boolean = false,
    val diagnosticMinLevel: DiagnosticLevel = DiagnosticLevel.DEBUG,
    val localDeviceName: String = DEFAULT_LOCAL_DEVICE_NAME,
    // Null indicates permissionless public defaults (Download/WindSend & Pictures/WindSend).
    val fileSaveTreeUri: String? = null,
    val imageSaveTreeUri: String? = null,
    val filePickerPreference: FilePickerPreference = FilePickerPreference.SystemDocument,
    val pullSyncPolicy: PullSyncPolicy = PullSyncPolicy.FIRST_DEVICE,
    val pullSyncDeviceId: String? = null,
    val notificationPermissionPrompted: Boolean = false,
    // Used on API 26-32; on API 33+ platform LocaleManager is the source of truth.
    val appLanguage: AppLanguage = AppLanguage.FOLLOW_SYSTEM,
    // 0 means keep forever / unlimited, preserving pinned entries in all automatic cleanups.
    val historyMaxDays: Int = HistoryRetentionPolicy.DEFAULT_MAX_DAYS,
    val historyMaxCount: Int = HistoryRetentionPolicy.DEFAULT_MAX_COUNT,
) {
    fun resolvePullSyncTarget(devices: List<DeviceProfile>): DeviceProfile? {
        return when (pullSyncPolicy) {
            PullSyncPolicy.DISABLED -> null
            PullSyncPolicy.FIRST_DEVICE -> devices.firstOrNull()
            PullSyncPolicy.SPECIFIC_DEVICE -> {
                val targetId = pullSyncDeviceId
                devices.firstOrNull { it.id == targetId } ?: devices.firstOrNull()
            }
        }
    }

    companion object {
        const val DEFAULT_LOCAL_DEVICE_NAME: String = "Android"
    }
}

enum class SettingField {
    THEME_PREFERENCE,
    COLOR_SEED,
    USE_DYNAMIC_COLOR,
    DIAGNOSTIC_MIN_LEVEL,
    LOCAL_DEVICE_NAME,
    FILE_SAVE_TREE_URI,
    IMAGE_SAVE_TREE_URI,
    FILE_PICKER,
    PULL_SYNC_TARGET,
    NOTIFICATION_PERMISSION_PROMPTED,
    APP_LANGUAGE,
    HISTORY_MAX_DAYS,
    HISTORY_MAX_COUNT,
}

/**
 * Race-free settings state holder ensuring cold-start async disk hydration never clobbers a
 * setting mutated in memory before the background SharedPreferences read finishes.
 */
class SettingsHydrationStore(initial: AppUiSettings) {
    private val lock = Any()
    private val dirtyFields = HashSet<SettingField>()
    private val _settings = MutableStateFlow(initial)
    val settings: StateFlow<AppUiSettings> = _settings.asStateFlow()

    fun mutate(vararg fields: SettingField, transform: (AppUiSettings) -> AppUiSettings): AppUiSettings {
        synchronized(lock) {
            dirtyFields.addAll(fields)
            val next = transform(_settings.value)
            _settings.value = next
            return next
        }
    }

    fun applyHydrated(
        themePreference: ThemePreference?,
        colorSeed: AppColorSeed?,
        useDynamicColor: Boolean?,
        diagnosticMinLevel: DiagnosticLevel?,
        localDeviceName: String?,
        fileSaveTreeUri: String? = null,
        imageSaveTreeUri: String? = null,
        filePickerPreference: FilePickerPreference? = null,
        pullSyncPolicy: PullSyncPolicy? = null,
        pullSyncDeviceId: String? = null,
        notificationPermissionPrompted: Boolean? = null,
        appLanguage: AppLanguage? = null,
        historyMaxDays: Int? = null,
        historyMaxCount: Int? = null,
    ): AppUiSettings {
        synchronized(lock) {
            val current = _settings.value
            val pullSyncDirty = SettingField.PULL_SYNC_TARGET in dirtyFields
            val resolvedPolicy = if (pullSyncDirty) {
                current.pullSyncPolicy
            } else {
                pullSyncPolicy ?: current.pullSyncPolicy
            }
            val resolvedSyncDeviceId = if (pullSyncDirty) {
                current.pullSyncDeviceId
            } else if (resolvedPolicy == PullSyncPolicy.SPECIFIC_DEVICE) {
                pullSyncDeviceId?.takeIf { it.isNotBlank() }
            } else {
                null
            }
            val merged = AppUiSettings(
                themePreference = if (SettingField.THEME_PREFERENCE in dirtyFields) {
                    current.themePreference
                } else {
                    themePreference ?: current.themePreference
                },
                colorSeed = if (SettingField.COLOR_SEED in dirtyFields) {
                    current.colorSeed
                } else {
                    colorSeed ?: current.colorSeed
                },
                useDynamicColor = if (SettingField.USE_DYNAMIC_COLOR in dirtyFields) {
                    current.useDynamicColor
                } else {
                    useDynamicColor ?: current.useDynamicColor
                },
                diagnosticMinLevel = if (SettingField.DIAGNOSTIC_MIN_LEVEL in dirtyFields) {
                    current.diagnosticMinLevel
                } else {
                    diagnosticMinLevel ?: current.diagnosticMinLevel
                },
                localDeviceName = if (SettingField.LOCAL_DEVICE_NAME in dirtyFields) {
                    current.localDeviceName
                } else {
                    localDeviceName?.takeIf { it.isNotBlank() } ?: current.localDeviceName
                },
                fileSaveTreeUri = if (SettingField.FILE_SAVE_TREE_URI in dirtyFields) {
                    current.fileSaveTreeUri
                } else {
                    fileSaveTreeUri?.takeIf { it.isNotBlank() } ?: current.fileSaveTreeUri
                },
                imageSaveTreeUri = if (SettingField.IMAGE_SAVE_TREE_URI in dirtyFields) {
                    current.imageSaveTreeUri
                } else {
                    imageSaveTreeUri?.takeIf { it.isNotBlank() } ?: current.imageSaveTreeUri
                },
                filePickerPreference = if (SettingField.FILE_PICKER in dirtyFields) {
                    current.filePickerPreference
                } else {
                    filePickerPreference ?: current.filePickerPreference
                },
                pullSyncPolicy = resolvedPolicy,
                pullSyncDeviceId = resolvedSyncDeviceId,
                notificationPermissionPrompted = if (SettingField.NOTIFICATION_PERMISSION_PROMPTED in dirtyFields) {
                    current.notificationPermissionPrompted
                } else {
                    notificationPermissionPrompted ?: current.notificationPermissionPrompted
                },
                appLanguage = if (SettingField.APP_LANGUAGE in dirtyFields) {
                    current.appLanguage
                } else {
                    appLanguage ?: current.appLanguage
                },
                historyMaxDays = if (SettingField.HISTORY_MAX_DAYS in dirtyFields) {
                    current.historyMaxDays
                } else {
                    historyMaxDays?.coerceAtLeast(0) ?: current.historyMaxDays
                },
                historyMaxCount = if (SettingField.HISTORY_MAX_COUNT in dirtyFields) {
                    current.historyMaxCount
                } else {
                    historyMaxCount?.coerceAtLeast(0) ?: current.historyMaxCount
                },
            )
            _settings.value = merged
            return merged
        }
    }
}
