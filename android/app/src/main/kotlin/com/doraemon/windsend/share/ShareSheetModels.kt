package com.doraemon.windsend.share

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.ProtocolException.UnconfirmedClipboardWrite
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.transfer.TransferHandle
import com.doraemon.windsend.transfer.TransferOutcome
import kotlinx.serialization.Serializable

sealed interface ShareFailure {
    sealed interface Live : ShareFailure
    data class Transfer(val outcome: TransferOutcome.Failed) : Live
    data class Error(val throwable: Throwable) : Live

    // Retain only a safe classification across process death. Exceptions and peer responses
    // may contain private details and cannot be reliably reconstituted.
    @Serializable
    sealed interface Summary : ShareFailure {
        @Serializable
        data object Unconfirmed : Summary

        @Serializable
        data class Known(val kind: DiagnosticErrorKind) : Summary
    }

    fun summary(): Summary = when (this) {
        is Summary -> this
        is Transfer -> Summary.Known(outcome.errorKind)
        is Error -> if (throwable is UnconfirmedClipboardWrite) {
            Summary.Unconfirmed
        } else {
            Summary.Known(UserErrorMessageMapper.classifyErrorKind(throwable))
        }
    }
}

@Serializable
enum class PickerReason { ChooseDevice, TargetUnavailable }

sealed interface ShareSendPhase {
    data object Payload : ShareSendPhase
    data class Uploading(val handle: TransferHandle) : ShareSendPhase
    data object CompanionText : ShareSendPhase
}

sealed interface ShareSessionState {
    data class Completed(val sentTo: DeviceProfile?) : ShareSessionState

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
        val failure: ShareFailure,
        val diagnosticOpId: String? = null,
    ) : ShareSheetState

    data class CompanionTargetUnavailable(val deviceId: String, val diagnosticOpId: String) : ShareSheetState
}

internal fun shouldDismissSheetDrag(
    offsetPx: Float,
    velocityPxPerSec: Float,
    dismissDistancePx: Float,
    dismissVelocityPxPerSec: Float,
): Boolean {
    return offsetPx >= dismissDistancePx || velocityPxPerSec >= dismissVelocityPxPerSec
}
