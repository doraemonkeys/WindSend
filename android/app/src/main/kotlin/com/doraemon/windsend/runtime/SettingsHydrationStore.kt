package com.doraemon.windsend.runtime

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.ui.theme.AppColorSeed
import com.doraemon.windsend.ui.theme.ThemePreference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AppUiSettings(
    val themePreference: ThemePreference = ThemePreference.FOLLOW_SYSTEM,
    val colorSeed: AppColorSeed = AppColorSeed.BASELINE,
    val useDynamicColor: Boolean = false,
    val diagnosticMinLevel: DiagnosticLevel = DiagnosticLevel.DEBUG,
    val localDeviceName: String = DEFAULT_LOCAL_DEVICE_NAME,
    // Null indicates permissionless public defaults (Download/WindSend & Pictures/WindSend).
    val fileSaveTreeUri: String? = null,
    val imageSaveTreeUri: String? = null,
) {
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

    fun mutate(field: SettingField, transform: (AppUiSettings) -> AppUiSettings): AppUiSettings {
        synchronized(lock) {
            dirtyFields.add(field)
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
            )
            _settings.value = merged
            return merged
        }
    }
}
