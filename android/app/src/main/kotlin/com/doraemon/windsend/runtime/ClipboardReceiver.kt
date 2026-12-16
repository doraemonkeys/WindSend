package com.doraemon.windsend.runtime

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.history.HistoryUriAccess
import com.doraemon.windsend.history.TransferHistoryRecorder
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.RemoteClipboard
import com.doraemon.windsend.transfer.TransferHandle

// Capture wall time at the gesture, before scheduling, resolving a local URI or retrying a peer.
// Android's ClipDescription timestamp is in the same clock domain.
data class ClipboardRequest(val deviceId: String, val requestedAtMillis: Long = System.currentTimeMillis())

// A caller presenting its own progress owns completion until it explicitly hands the transfer off.
sealed interface ClipboardActionResult {
    sealed interface Copy : ClipboardActionResult
    sealed interface Push : ClipboardActionResult
    data object EmptyLocal : Push
    data object Pushed : Push
    data class Transfer(val handle: TransferHandle) : Copy, Push
}

sealed interface ClipboardReceipt : ClipboardActionResult.Copy {
    data object Empty : ClipboardReceipt
    data class Echo(val text: String) : ClipboardReceipt
    data class Received(val clip: RemoteClip, val write: ClipboardWriteResult) : ClipboardReceipt
}

class ClipboardReceiver(
    private val clipboard: RemoteClipboard,
    history: Lazy<TransferHistoryRecorder>,
    private val diagnostics: DiagnosticRecorder,
    private val saveImage: suspend (String, ByteArray) -> RemoteClip.File,
) {
    private val history by history

    suspend fun text(
        request: ClipboardRequest,
        peerName: String,
        text: String,
        sentText: String? = null,
    ): ClipboardReceipt {
        if (text.isEmpty()) return unchanged(request, ClipboardReceipt.Empty)
        if (text == sentText) return unchanged(request, ClipboardReceipt.Echo(text))

        // A denied write or Binder size limit must not lose the remote content.
        history.recordTextAsync(
            direction = HistoryDirection.INCOMING,
            peerDeviceId = request.deviceId,
            peerDeviceName = peerName,
            text = text,
            diagnosticOpId = currentDiagnosticOpId(),
        )
        return receive(request, RemoteClip.Text(text))
    }

    suspend fun image(
        request: ClipboardRequest,
        peerName: String,
        fileName: String,
        bytes: ByteArray,
    ): ClipboardReceipt {
        if (bytes.isEmpty()) return unchanged(request, ClipboardReceipt.Empty)
        val saved = saveImage(fileName, bytes)
        history.recordClipboardImageAsync(
            direction = HistoryDirection.INCOMING,
            peerDeviceId = request.deviceId,
            peerDeviceName = peerName,
            fileName = saved.displayName,
            sizeBytes = saved.sizeBytes,
            mimeType = saved.mimeType,
            locationUri = saved.uri,
            uriAccess = HistoryUriAccess.PERSISTENT,
            diagnosticOpId = currentDiagnosticOpId(),
        )
        return receive(request, saved)
    }

    private suspend fun unchanged(request: ClipboardRequest, receipt: ClipboardReceipt): ClipboardReceipt {
        diagnostics.record(
            level = DiagnosticLevel.DEBUG,
            stage = DiagnosticStage.CLIPBOARD,
            event = "clipboard.remote.unchanged",
            opId = currentDiagnosticOpId(),
            deviceId = request.deviceId,
            fields = mapOf("reason" to if (receipt is ClipboardReceipt.Echo) "ECHO" else "EMPTY"),
        )
        return receipt
    }

    private suspend fun receive(request: ClipboardRequest, clip: RemoteClip): ClipboardReceipt.Received =
        ClipboardReceipt.Received(clip, clipboard.publish(clip, request.requestedAtMillis))
}
