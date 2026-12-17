package com.doraemon.windsend.runtime

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.history.HistoryRetentionPolicy
import com.doraemon.windsend.io.SaveDirectoryConfig
import com.doraemon.windsend.platform.AppLanguage
import com.doraemon.windsend.platform.FilePickerPreference
import com.doraemon.windsend.platform.VpnRouting
import com.doraemon.windsend.ui.theme.AppColorSeed
import com.doraemon.windsend.ui.theme.ThemePreference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AppUiSettings(
    val themePreference: ThemePreference = ThemePreference.FOLLOW_SYSTEM,
    val colorSeed: AppColorSeed = AppColorSeed.BASELINE,
    val useDynamicColor: Boolean = false,
    val vpnRouting: VpnRouting = VpnRouting.SYSTEM,
    val diagnosticMinLevel: DiagnosticLevel = DiagnosticLevel.DEBUG,
    val defaultLocalDeviceName: String = DEFAULT_LOCAL_DEVICE_NAME,
    // Null means follow hardware Build.MODEL so cross-device restores never overwrite a new phone's model.
    val customLocalDeviceName: String? = null,
    // Null indicates permissionless public defaults (Download/WindSend & Pictures/WindSend).
    val fileSaveTreeUri: String? = null,
    val imageSaveTreeUri: String? = null,
    val filePickerPreference: FilePickerPreference = FilePickerPreference.SystemDocument,
    // Devices may be ready before preferences. Never guess a clipboard recipient during that gap.
    val pullSyncTarget: PullSyncTarget = PullSyncTarget.Disabled,
    val notificationPermissionPrompted: Boolean = false,
    // Used on API 26-32; on API 33+ platform LocaleManager is the source of truth.
    val appLanguage: AppLanguage = AppLanguage.FOLLOW_SYSTEM,
    // 0 means keep forever / unlimited, preserving pinned entries in all automatic cleanups.
    val historyMaxDays: Int = HistoryRetentionPolicy.DEFAULT_MAX_DAYS,
    val historyMaxCount: Int = HistoryRetentionPolicy.DEFAULT_MAX_COUNT,
) {
    init {
        require(defaultLocalDeviceName.isNotBlank()) { "defaultLocalDeviceName must not be blank" }
        require(
            customLocalDeviceName == null ||
                customLocalDeviceName == normalizeCustomLocalDeviceName(customLocalDeviceName, defaultLocalDeviceName),
        ) { "customLocalDeviceName must be null or a trimmed non-blank name distinct from defaultLocalDeviceName" }
    }

    val localDeviceName: String
        get() = customLocalDeviceName ?: defaultLocalDeviceName

    val saveDirectories = SaveDirectoryConfig(fileTreeUri = fileSaveTreeUri, imageTreeUri = imageSaveTreeUri)

    fun withLocalDeviceName(rawName: String?): AppUiSettings =
        copy(customLocalDeviceName = normalizeCustomLocalDeviceName(rawName, defaultLocalDeviceName))

    companion object {
        const val DEFAULT_LOCAL_DEVICE_NAME: String = "Android"

        fun normalizeCustomLocalDeviceName(rawName: String?, defaultName: String): String? =
            rawName?.trim()?.takeIf { it.isNotEmpty() && it != defaultName }
    }
}

// Every persisted setting must explicitly declare whether it belongs in cross-device backups
// or remains installation-local (e.g. SAF grants and OS permission prompts).
enum class SettingField(val portable: Boolean) {
    THEME_PREFERENCE(portable = true),
    COLOR_SEED(portable = true),
    USE_DYNAMIC_COLOR(portable = true),
    VPN_ROUTING(portable = true),
    DIAGNOSTIC_MIN_LEVEL(portable = true),
    LOCAL_DEVICE_NAME(portable = true),
    FILE_SAVE_TREE_URI(portable = false),
    IMAGE_SAVE_TREE_URI(portable = false),
    FILE_PICKER(portable = true),
    PULL_SYNC_TARGET(portable = true),
    NOTIFICATION_PERMISSION_PROMPTED(portable = false),
    APP_LANGUAGE(portable = true),
    HISTORY_MAX_DAYS(portable = true),
    HISTORY_MAX_COUNT(portable = true),
    ;

    companion object {
        val portableFields: List<SettingField> = entries.filter { it.portable }
        val nonPortableFields: List<SettingField> = entries.filterNot { it.portable }
    }
}

/**
 * Race-free settings state holder ensuring cold-start async disk hydration never clobbers a
 * setting mutated in memory before the background SharedPreferences read finishes.
 */
class SettingsHydrationStore(
    initial: AppUiSettings,
    private val onVpnRoutingChanged: (VpnRouting) -> Unit = {},
) {
    private val lock = Any()
    private val dirtyFields = HashSet<SettingField>()
    private val _settings = MutableStateFlow(initial)
    val settings: StateFlow<AppUiSettings> = _settings.asStateFlow()

    // Serialize policy updates with hydration and user edits. A queued collector could otherwise
    // briefly route new sockets with a permission the user just revoked.
    private fun publish(next: AppUiSettings) {
        if (next.vpnRouting != _settings.value.vpnRouting) onVpnRoutingChanged(next.vpnRouting)
        _settings.value = next
    }

    fun mutate(vararg fields: SettingField, transform: (AppUiSettings) -> AppUiSettings): AppUiSettings {
        synchronized(lock) {
            dirtyFields.addAll(fields)
            val next = transform(_settings.value)
            publish(next)
            return next
        }
    }

    fun disablePullSyncForDeletedDevice(deviceId: String): Boolean = synchronized(lock) {
        val target = _settings.value.pullSyncTarget
        if (target !is PullSyncTarget.Specific || target.deviceId != deviceId) return false
        mutate(SettingField.PULL_SYNC_TARGET) { it.copy(pullSyncTarget = PullSyncTarget.Disabled) }
        true
    }

    fun applyHydrated(
        themePreference: ThemePreference?,
        colorSeed: AppColorSeed?,
        useDynamicColor: Boolean?,
        diagnosticMinLevel: DiagnosticLevel?,
        customLocalDeviceName: String?,
        vpnRouting: VpnRouting? = null,
        fileSaveTreeUri: String? = null,
        imageSaveTreeUri: String? = null,
        filePickerPreference: FilePickerPreference? = null,
        pullSyncTarget: PullSyncTarget = PullSyncTarget.Disabled,
        notificationPermissionPrompted: Boolean? = null,
        appLanguage: AppLanguage? = null,
        historyMaxDays: Int? = null,
        historyMaxCount: Int? = null,
    ): AppUiSettings {
        synchronized(lock) {
            val current = _settings.value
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
                vpnRouting = if (SettingField.VPN_ROUTING in dirtyFields) {
                    current.vpnRouting
                } else {
                    vpnRouting ?: current.vpnRouting
                },
                diagnosticMinLevel = if (SettingField.DIAGNOSTIC_MIN_LEVEL in dirtyFields) {
                    current.diagnosticMinLevel
                } else {
                    diagnosticMinLevel ?: current.diagnosticMinLevel
                },
                defaultLocalDeviceName = current.defaultLocalDeviceName,
                customLocalDeviceName = if (SettingField.LOCAL_DEVICE_NAME in dirtyFields) {
                    current.customLocalDeviceName
                } else {
                    AppUiSettings.normalizeCustomLocalDeviceName(
                        rawName = customLocalDeviceName,
                        defaultName = current.defaultLocalDeviceName,
                    ) ?: current.customLocalDeviceName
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
                pullSyncTarget = if (SettingField.PULL_SYNC_TARGET in dirtyFields) {
                    current.pullSyncTarget
                } else {
                    pullSyncTarget
                },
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
            publish(merged)
            return merged
        }
    }
}
