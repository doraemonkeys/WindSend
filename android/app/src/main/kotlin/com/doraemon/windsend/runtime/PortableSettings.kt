package com.doraemon.windsend.runtime

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.platform.AppLanguage
import com.doraemon.windsend.platform.FilePickerPreference
import com.doraemon.windsend.platform.VpnRouting
import com.doraemon.windsend.ui.theme.AppColorSeed
import com.doraemon.windsend.ui.theme.ThemePreference
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal sealed interface PortableFilePicker {
    @Serializable
    @SerialName("system_document")
    data object SystemDocument : PortableFilePicker

    @Serializable
    @SerialName("system_content")
    data object SystemContent : PortableFilePicker

    @Serializable
    @SerialName("custom_app")
    data class CustomApp(val packageName: String) : PortableFilePicker

    fun toDomain(): FilePickerPreference = when (this) {
        SystemDocument -> FilePickerPreference.SystemDocument
        SystemContent -> FilePickerPreference.SystemContent
        is CustomApp -> FilePickerPreference.CustomApp(packageName)
    }

    companion object {
        fun from(preference: FilePickerPreference): PortableFilePicker = when (preference) {
            FilePickerPreference.SystemDocument -> SystemDocument
            FilePickerPreference.SystemContent -> SystemContent
            is FilePickerPreference.CustomApp -> CustomApp(preference.packageName)
        }
    }
}

@Serializable
internal sealed interface PortablePullSyncTarget {
    @Serializable
    @SerialName("disabled")
    data object Disabled : PortablePullSyncTarget

    @Serializable
    @SerialName("first_device")
    data object FirstDevice : PortablePullSyncTarget

    @Serializable
    @SerialName("specific")
    data class Specific(val deviceId: String) : PortablePullSyncTarget

    fun toDomain(): PullSyncTarget = when (this) {
        Disabled -> PullSyncTarget.Disabled
        FirstDevice -> PullSyncTarget.FirstDevice
        is Specific -> PullSyncTarget.Specific(deviceId)
    }

    companion object {
        fun from(target: PullSyncTarget): PortablePullSyncTarget = when (target) {
            PullSyncTarget.Disabled -> Disabled
            PullSyncTarget.FirstDevice -> FirstDevice
            is PullSyncTarget.Specific -> Specific(target.deviceId)
        }
    }
}

// SAF grants and notification prompts belong to an installation. Keep this an explicit
// allowlist so OS-bound permissions never silently become transferable.
@Serializable
internal data class PortableSettings(
    val theme: ThemePreference,
    val colorSeed: AppColorSeed,
    val dynamicColor: Boolean,
    val vpnRouting: VpnRouting,
    val diagnosticLevel: DiagnosticLevel,
    // Null means the source device used its default hardware model; destination keeps its own name.
    val localDeviceName: String? = null,
    val filePicker: PortableFilePicker,
    // Null means pull-sync target was omitted (e.g. settings-only backup); destination keeps its current target.
    val pullSyncTarget: PortablePullSyncTarget? = null,
    val language: AppLanguage,
    val historyMaxDays: Int,
    val historyMaxCount: Int,
) {
    val picker: FilePickerPreference get() = filePicker.toDomain()
    val pullTarget: PullSyncTarget? get() = pullSyncTarget?.toDomain()

    fun validationFailureReason(): String? = when {
        localDeviceName != null && (localDeviceName.isBlank() || localDeviceName != localDeviceName.trim()) ->
            "settings.local_device_name"
        historyMaxDays < 0 || historyMaxCount < 0 ->
            "settings.history_retention"
        filePicker is PortableFilePicker.CustomApp && (
            filePicker.packageName != filePicker.packageName.trim() ||
                !FilePickerPreference.isValidPackageName(filePicker.packageName)
            ) -> "settings.file_picker"
        pullSyncTarget is PortablePullSyncTarget.Specific && (
            pullSyncTarget.deviceId.isBlank() ||
                pullSyncTarget.deviceId != pullSyncTarget.deviceId.trim()
            ) -> "settings.pull_sync_target"
        else -> null
    }

    fun withTarget(target: PullSyncTarget?): PortableSettings =
        copy(pullSyncTarget = target?.let(PortablePullSyncTarget::from))

    fun applyTo(local: AppUiSettings): AppUiSettings =
        local.copy(
            themePreference = theme,
            colorSeed = colorSeed,
            useDynamicColor = dynamicColor,
            vpnRouting = vpnRouting,
            diagnosticMinLevel = diagnosticLevel,
            // Null means the backup omitted a custom name (keep destination's name), whereas
            // normalizing to null means the explicit name matches destination's hardware model.
            customLocalDeviceName = if (localDeviceName == null) {
                local.customLocalDeviceName
            } else {
                AppUiSettings.normalizeCustomLocalDeviceName(localDeviceName, local.defaultLocalDeviceName)
            },
            filePickerPreference = picker,
            pullSyncTarget = pullTarget ?: local.pullSyncTarget,
            appLanguage = language,
            historyMaxDays = historyMaxDays,
            historyMaxCount = historyMaxCount,
        )

    companion object {
        fun from(
            settings: AppUiSettings,
            includePullSyncTarget: Boolean = true,
        ): PortableSettings = PortableSettings(
            theme = settings.themePreference,
            colorSeed = settings.colorSeed,
            dynamicColor = settings.useDynamicColor,
            vpnRouting = settings.vpnRouting,
            diagnosticLevel = settings.diagnosticMinLevel,
            localDeviceName = settings.customLocalDeviceName,
            filePicker = PortableFilePicker.from(settings.filePickerPreference),
            pullSyncTarget = if (includePullSyncTarget) {
                PortablePullSyncTarget.from(settings.pullSyncTarget)
            } else {
                null
            },
            language = settings.appLanguage,
            historyMaxDays = settings.historyMaxDays,
            historyMaxCount = settings.historyMaxCount,
        )
    }
}
