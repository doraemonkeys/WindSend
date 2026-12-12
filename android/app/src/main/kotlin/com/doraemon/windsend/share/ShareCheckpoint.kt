package com.doraemon.windsend.share

import com.doraemon.windsend.protocol.device.DeviceProfile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Only a fresh intent has authority to auto-send. A saved snapshot can predate a dispatch. */
internal sealed interface ShareStart {
    val shareOpId: String

    data class Fresh(override val shareOpId: String, val target: ShareTarget) : ShareStart
}

@Serializable
internal data class ShareCheckpoint(
    override val shareOpId: String,
    val attemptId: String,
    val attemptCount: Int,
    val recovery: ShareRecovery,
) : ShareStart {
    fun encode(): String = Json.encodeToString(this)

    companion object {
        fun restore(encoded: String?, newId: () -> String): ShareCheckpoint {
            if (encoded != null) {
                try {
                    return Json.decodeFromString<ShareCheckpoint>(encoded)
                } catch (_: IllegalArgumentException) {
                    // Even an unreadable snapshot is evidence that this is not a new share.
                }
            }
            val id = newId()
            return ShareCheckpoint(id, id, 0, ShareRecovery.Pick(PickerReason.ChooseDevice))
        }
    }
}

@Serializable
internal sealed interface ShareRecovery {
    @Serializable
    data object Closed : ShareRecovery

    @Serializable
    data class Pick(val reason: PickerReason) : ShareRecovery

    @Serializable
    data class Review(
        val deviceId: String,
        val part: Part,
        val failure: ShareFailure.Summary,
    ) : ShareRecovery

    @Serializable
    enum class Part { Payload, CompanionText }

    fun resolve(devices: List<DeviceProfile>, opId: String): ShareSessionState = when (this) {
        Closed -> ShareSessionState.Completed(null)
        is Pick -> picker(devices, reason)
        is Review -> {
            val recipient = devices.find { it.id == deviceId }
            when (part) {
                Part.CompanionText -> if (recipient != null) {
                    ShareSheetState.CompanionTextFailed(recipient, failure, opId)
                } else {
                    // A replacement device didn't receive the files. Never offer a full upload here.
                    ShareSheetState.CompanionTargetUnavailable(deviceId, opId)
                }
                Part.Payload -> if (recipient != null) {
                    ShareSheetState.Failed(recipient, failure, devices.size > 1, opId)
                } else {
                    picker(devices, PickerReason.TargetUnavailable)
                }
            }
        }
    }

    private fun picker(devices: List<DeviceProfile>, reason: PickerReason) =
        if (devices.isEmpty()) ShareSheetState.NoDevices else ShareSheetState.SelectDevice(devices, reason)
}

internal fun ShareSessionState.recovery(start: ShareStart): ShareRecovery = when (this) {
    is ShareSessionState.Completed, is ShareSessionState.Closed -> ShareRecovery.Closed
    is ShareSheetState.SelectDevice -> ShareRecovery.Pick(reason)
    is ShareSheetState.Sending -> ShareRecovery.Review(
        device.id,
        if (phase == ShareSendPhase.CompanionText) ShareRecovery.Part.CompanionText else ShareRecovery.Part.Payload,
        ShareFailure.Summary.Unconfirmed,
    )
    is ShareSheetState.Failed -> ShareRecovery.Review(device.id, ShareRecovery.Part.Payload, failure.summary())
    is ShareSheetState.CompanionTextFailed ->
        ShareRecovery.Review(device.id, ShareRecovery.Part.CompanionText, failure.summary())
    // Saving again during hydration must not forget a previous attempt or its retry boundary.
    ShareSheetState.LoadingDevices, is ShareSheetState.DeviceLoadFailed ->
        (start as? ShareCheckpoint)?.recovery ?: ShareRecovery.Pick(PickerReason.ChooseDevice)
    ShareSheetState.NoDevices -> ShareRecovery.Pick(PickerReason.ChooseDevice)
    is ShareSheetState.CompanionTargetUnavailable ->
        ShareRecovery.Review(deviceId, ShareRecovery.Part.CompanionText, ShareFailure.Summary.Unconfirmed)
}
