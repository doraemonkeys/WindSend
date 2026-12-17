package com.doraemon.windsend.runtime

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.platform.AppLanguage
import com.doraemon.windsend.platform.FilePickerPreference
import com.doraemon.windsend.platform.VpnRouting
import com.doraemon.windsend.ui.theme.AppColorSeed
import com.doraemon.windsend.ui.theme.ThemePreference
import kotlinx.serialization.Serializable

// SAF grants and notification prompts belong to an installation. Keep this an explicit
// allowlist so new OS permissions cannot silently become transferable.
@Serializable
internal data class PortableSettings(
    val theme: ThemePreference,
    val colorSeed: AppColorSeed,
    val dynamicColor: Boolean,
    val vpnRouting: VpnRouting,
    val diagnosticLevel: DiagnosticLevel,
    val localDeviceName: String,
    val pickerMode: String,
    val pickerPackage: String?,
    val pullPolicy: String,
    val pullDeviceId: String?,
    val language: AppLanguage,
    val historyMaxDays: Int,
    val historyMaxCount: Int,
) {
    val picker get() = FilePickerPreference.fromPersisted(pickerMode, pickerPackage)
    val pullTarget get() = PullSyncTarget.fromPersisted(pullPolicy, pullDeviceId)

    fun validate() {
        require(localDeviceName.isNotBlank())
        require(historyMaxDays >= 0 && historyMaxCount >= 0)
        require(picker.wireMode == pickerMode && (picker as? FilePickerPreference.CustomApp)?.packageName == pickerPackage)
        require(pullTarget.wirePolicy == pullPolicy && (pullTarget as? PullSyncTarget.Specific)?.deviceId == pullDeviceId)
    }

    fun withTarget(target: PullSyncTarget) = copy(
        pullPolicy = target.wirePolicy,
        pullDeviceId = (target as? PullSyncTarget.Specific)?.deviceId,
    )

    fun applyTo(local: AppUiSettings) = local.copy(
        themePreference = theme,
        colorSeed = colorSeed,
        useDynamicColor = dynamicColor,
        vpnRouting = vpnRouting,
        diagnosticMinLevel = diagnosticLevel,
        localDeviceName = localDeviceName,
        filePickerPreference = picker,
        pullSyncTarget = pullTarget,
        appLanguage = language,
        historyMaxDays = historyMaxDays,
        historyMaxCount = historyMaxCount,
    )

    companion object {
        fun from(settings: AppUiSettings) = PortableSettings(
            theme = settings.themePreference,
            colorSeed = settings.colorSeed,
            dynamicColor = settings.useDynamicColor,
            vpnRouting = settings.vpnRouting,
            diagnosticLevel = settings.diagnosticMinLevel,
            localDeviceName = settings.localDeviceName,
            pickerMode = settings.filePickerPreference.wireMode,
            pickerPackage = (settings.filePickerPreference as? FilePickerPreference.CustomApp)?.packageName,
            pullPolicy = settings.pullSyncTarget.wirePolicy,
            pullDeviceId = (settings.pullSyncTarget as? PullSyncTarget.Specific)?.deviceId,
            language = settings.appLanguage,
            historyMaxDays = settings.historyMaxDays,
            historyMaxCount = settings.historyMaxCount,
        )
    }
}
