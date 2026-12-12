package com.doraemon.windsend.share

import com.doraemon.windsend.protocol.device.DeviceProfile

/** A shortcut is an explicit choice even if Android returns a stale or unreadable ID. */
internal sealed interface ShareTarget {
    data object Standard : ShareTarget
    data class Direct(val deviceId: String) : ShareTarget
    data object InvalidShortcut : ShareTarget

    fun resolve(devices: List<DeviceProfile>): ShareSheetState {
        if (devices.isEmpty()) return ShareSheetState.NoDevices
        val recipient = when (this) {
            Standard -> devices.singleOrNull()
            is Direct -> devices.firstOrNull { it.id == deviceId }
            InvalidShortcut -> null
        }
        if (recipient != null) return ShareSheetState.Sending(recipient)
        return ShareSheetState.SelectDevice(
            devices = devices,
            reason = if (this == Standard) PickerReason.ChooseDevice else PickerReason.TargetUnavailable,
        )
    }

    companion object {
        fun fromShortcut(shortcutId: String?): ShareTarget =
            ShareShortcutPlanner.deviceIdFromShortcutId(shortcutId)?.let(::Direct) ?: InvalidShortcut
    }
}
