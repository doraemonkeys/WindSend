package com.doraemon.windsend.share

import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.transfer.TransferOutcome

sealed interface ShareFailure {
    data class Transfer(val outcome: TransferOutcome.Failed) : ShareFailure
    data class Error(val throwable: Throwable) : ShareFailure
}

sealed interface ShareSheetState {
    data object LoadingDevices : ShareSheetState

    data object NoDevices : ShareSheetState

    data class SelectDevice(val devices: List<DeviceProfile>) : ShareSheetState

    data class Sending(val device: DeviceProfile) : ShareSheetState

    data class Failed(
        val device: DeviceProfile,
        val failure: ShareFailure,
        val allDevices: List<DeviceProfile>,
        val diagnosticOpId: String? = null,
    ) : ShareSheetState
}

internal fun shouldDismissSheetDrag(
    offsetPx: Float,
    velocityPxPerSec: Float,
    dismissDistancePx: Float,
    dismissVelocityPxPerSec: Float,
): Boolean {
    return offsetPx >= dismissDistancePx || velocityPxPerSec >= dismissVelocityPxPerSec
}
