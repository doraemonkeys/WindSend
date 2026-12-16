package com.doraemon.windsend.sync

import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.history.HistoryUriAccess
import com.doraemon.windsend.history.TransferHistoryRecorder
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.sync.ClipboardPayload
import com.doraemon.windsend.protocol.sync.InboundSyncEvent

internal fun TransferHistoryRecorder.recordIncoming(
    device: DeviceProfile,
    event: InboundSyncEvent,
    outcome: RemoteClipboardApplyOutcome,
) {
    // A received text has its own durable representation. A skipped image only
    // lives in the bounded timeline and has no usable URI for transfer history.
    when (outcome) {
        is RemoteClipboardApplyOutcome.Failed -> return
        RemoteClipboardApplyOutcome.Skipped -> if (event.payload !is ClipboardPayload.Text) return
        is RemoteClipboardApplyOutcome.Applied -> Unit
    }
    recordSyncPayload(
        device, HistoryDirection.INCOMING, event.payload,
        (outcome as? RemoteClipboardApplyOutcome.Applied)?.imageUriString, event.diagnosticOpId,
    )
}

internal fun TransferHistoryRecorder.recordOutgoing(device: DeviceProfile, payload: ClipboardPayload) {
    recordSyncPayload(device, HistoryDirection.OUTGOING, payload, null, null)
}

private fun TransferHistoryRecorder.recordSyncPayload(
    device: DeviceProfile,
    direction: HistoryDirection,
    payload: ClipboardPayload,
    imageUri: String?,
    diagnosticOpId: String?,
) {
    when (payload) {
        is ClipboardPayload.Text -> if (payload.bundle.plainText.isNotEmpty()) {
            recordTextAsync(
                direction = direction,
                peerDeviceId = device.id,
                peerDeviceName = device.name,
                text = payload.bundle.plainText,
                diagnosticOpId = diagnosticOpId,
            )
        }
        is ClipboardPayload.ImagePng -> recordClipboardImageAsync(
            direction = direction,
            peerDeviceId = device.id,
            peerDeviceName = device.name,
            fileName = "clipboard_sync.png",
            sizeBytes = payload.byteSize.toLong(),
            mimeType = "image/png",
            locationUri = imageUri,
            uriAccess = if (imageUri != null) HistoryUriAccess.TEMPORARY else HistoryUriAccess.UNAVAILABLE,
            diagnosticOpId = diagnosticOpId,
        )
    }
}
