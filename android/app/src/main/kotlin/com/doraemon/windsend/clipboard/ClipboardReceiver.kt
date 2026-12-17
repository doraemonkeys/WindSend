package com.doraemon.windsend.clipboard

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.history.HistoryUriAccess
import com.doraemon.windsend.history.IncomingRecord
import com.doraemon.windsend.history.TransferHistoryRecorder
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.RemoteClipboard
import com.doraemon.windsend.transfer.OwnedTransfer

// Capture wall time at the gesture, before scheduling, resolving a local URI or retrying a peer.
// Android's ClipDescription timestamp is in the same clock domain.
data class ClipboardRequest(val deviceId: String, val requestedAtMillis: Long = System.currentTimeMillis())

// A caller presenting its own progress owns completion until it explicitly hands the transfer off.
sealed interface ClipboardActionResult {
    sealed interface Copy : ClipboardActionResult
    sealed interface Push : ClipboardActionResult
    data object EmptyLocal : Push
    data object Pushed : Push
    class Transfer internal constructor(internal val owner: OwnedTransfer) : Copy, Push
}

sealed interface ClipboardReceipt : ClipboardActionResult.Copy {
    data object Empty : ClipboardReceipt
    data class Echo(val text: String) : ClipboardReceipt
    sealed interface Delivery : ClipboardReceipt {
        val history: IncomingRecord?
        val write: ClipboardWriteResult
        val copied: Boolean get() = write == ClipboardWriteResult.WRITTEN
    }

    data class Received(
        val clip: RemoteClip,
        override val write: ClipboardWriteResult,
        override val history: IncomingRecord? = null,
    ) : Delivery

    // Recording is asynchronous. A preview identifies the reply but never proves a full body exists.
    data class TextReference(
        override val write: ClipboardWriteResult,
        val preview: String,
        override val history: IncomingRecord? = null,
    ) : Delivery
}

// A text preview and its actions belong to the history record. A saved image has
// independent Open and Share actions even after its copy offer is revoked.
internal val ClipboardReceipt.textHistory: IncomingRecord?
    get() = when (this) {
        is ClipboardReceipt.Received -> history.takeIf { clip is RemoteClip.Text }
        is ClipboardReceipt.TextReference -> history
        ClipboardReceipt.Empty, is ClipboardReceipt.Echo -> null
    }

// Bound the UTF-16 payload of each deferred receipt to 64 KiB. A large reply
// has already been submitted to history and must not be copied from a truncated preview.
private const val MAX_DEFERRED_TEXT_CHARS = 32 * 1024

private const val MAX_PREVIEW_CHARS = 40

internal fun String.clipboardPreview(): String {
    val end = when {
        length <= MAX_PREVIEW_CHARS -> length
        this[MAX_PREVIEW_CHARS - 1].isHighSurrogate() -> MAX_PREVIEW_CHARS - 1
        else -> MAX_PREVIEW_CHARS
    }
    val prefix = take(end).replace('\n', ' ').replace('\r', ' ').trim()
    return if (end < length) "$prefix…" else prefix
}

internal fun RemoteClip.deferredTextPreview(): String? =
    if (this is RemoteClip.Text && value.length > MAX_DEFERRED_TEXT_CHARS) value.clipboardPreview() else null

internal fun ClipboardReceipt.forRetention(): ClipboardReceipt {
    if (this !is ClipboardReceipt.Received) return this
    val preview = clip.deferredTextPreview() ?: return this
    return ClipboardReceipt.TextReference(write, preview, history)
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
        val record = history.recordTextAsync(
            direction = HistoryDirection.INCOMING,
            peerDeviceId = request.deviceId,
            peerDeviceName = peerName,
            text = text,
            diagnosticOpId = currentDiagnosticOpId(),
        )
        return receive(request, RemoteClip.Text(text), record)
    }

    suspend fun image(
        request: ClipboardRequest,
        peerName: String,
        fileName: String,
        bytes: ByteArray,
    ): ClipboardReceipt {
        if (bytes.isEmpty()) return unchanged(request, ClipboardReceipt.Empty)
        val saved = saveImage(fileName, bytes)
        val record = history.recordClipboardImageAsync(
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
        return receive(request, saved, record)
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

    private suspend fun receive(request: ClipboardRequest, clip: RemoteClip, record: IncomingRecord?): ClipboardReceipt.Received =
        ClipboardReceipt.Received(clip, clipboard.publish(clip, request.requestedAtMillis), record)
}
