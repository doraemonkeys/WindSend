package com.doraemon.windsend.share

import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.transfer.TransferHandle
import com.doraemon.windsend.transfer.TransferOutcome

sealed interface ShareFailure {
    data class Transfer(val outcome: TransferOutcome.Failed) : ShareFailure
    data class Error(val throwable: Throwable) : ShareFailure
}

enum class PickerReason { ChooseDevice, TargetUnavailable }

sealed interface ShareSendPhase {
    data object Payload : ShareSendPhase
    data class Uploading(val handle: TransferHandle) : ShareSendPhase
    data object CompanionText : ShareSendPhase
}

sealed interface ShareSessionState {
    // Keep rendering the outgoing sheet during its exit animation, with no live actions.
    data class Closed(val lastSheet: ShareSheetState) : ShareSessionState
}

sealed interface ShareSheetState : ShareSessionState {
    data object LoadingDevices : ShareSheetState

    data object NoDevices : ShareSheetState
    data class DeviceLoadFailed(val diagnosticOpId: String) : ShareSheetState

    data class SelectDevice(
        val devices: List<DeviceProfile>,
        val reason: PickerReason,
    ) : ShareSheetState

    data class Sending(
        val device: DeviceProfile,
        val phase: ShareSendPhase = ShareSendPhase.Payload,
    ) : ShareSheetState

    data class Failed(
        val device: DeviceProfile,
        val failure: ShareFailure,
        val canSwitchDevice: Boolean,
        val diagnosticOpId: String? = null,
    ) : ShareSheetState

    /**
     * Explicit partial-success state when shared files already reached [device] but the optional
     * accompanying text failed. Modeled separately from [Failed] so retry can only resend text and
     * can never accidentally re-upload already-delivered files.
     */
    data class CompanionTextFailed(
        val device: DeviceProfile,
        val error: Throwable,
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
