package com.doraemon.windsend.clipboard

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.RemoteClipboard
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import com.doraemon.windsend.transfer.CompletedTransfer
import com.doraemon.windsend.transfer.DownloadClipboard
import com.doraemon.windsend.transfer.DownloadClipboardResult
import com.doraemon.windsend.transfer.TransferOutcome
import kotlinx.coroutines.CancellationException

internal sealed interface CopySource {
    sealed interface Reply : CopySource
    sealed interface Local : CopySource

    // A preview only identifies a deferred reply. It can never be published directly.
    data class HistoryText(val preview: String) : Reply
    data class ReceivedClip(val clip: RemoteClip) : Reply, Local

    class SavedFile private constructor(
        val item: SavedDownloadItem,
        private val transfer: TransferOutcome.Success,
        private val download: CompletedTransfer.Downloaded,
    ) : Local {
        fun withWrite(write: DownloadClipboardResult) =
            ClipboardOutcome.Files(transfer.copy(completed = download.copy(clipboard = write)))

        companion object {
            fun from(transfer: TransferOutcome): SavedFile? {
                if (transfer !is TransferOutcome.Success) return null
                val download = transfer.completed as? CompletedTransfer.Downloaded ?: return null
                // NOT_APPLICABLE also covers a folder containing one file. A bounded list alone
                // cannot establish that the original request was for a standalone file.
                if (!download.clipboard.needsCopy || download.result.fileCount != 1) return null
                val item = download.result.savedItems.singleOrNull() ?: return null
                return SavedFile(item, transfer, download)
            }
        }
    }
}

internal val ClipboardReceipt.copySource: CopySource.Reply?
    get() {
        if (this !is ClipboardReceipt.Delivery || !needsCopy) return null
        return when (this) {
            is ClipboardReceipt.Received -> CopySource.ReceivedClip(clip)
            is ClipboardReceipt.TextReference -> CopySource.HistoryText(preview)
        }
    }

// Only deferred home feedback uses history. A live shortcut still owns the original reply.
internal val ClipboardOutcome.localCopySource: CopySource.Local?
    get() = when (this) {
        is ClipboardOutcome.Received -> receipt.copySource as? CopySource.Local
        is ClipboardOutcome.Files -> CopySource.SavedFile.from(outcome)
        else -> null
    }

/** A tap authorizes one local write. Repeating a swap could change the peer's clipboard again. */
internal class LocalCopy(
    private val clipboard: RemoteClipboard,
    private val downloads: DownloadClipboard,
    private val diagnostics: DiagnosticRecorder,
) {
    suspend fun publish(source: CopySource.Local, requestedAtMillis: Long): ClipboardOutcome.LocalResult =
        when (source) {
            is CopySource.ReceivedClip -> publishClip(source, requestedAtMillis)
            is CopySource.SavedFile -> publishFile(source, requestedAtMillis)
        }

    suspend fun publishClip(source: CopySource.ReceivedClip, requestedAtMillis: Long): ClipboardOutcome.Received {
        val write = attempt("received", ClipboardWriteResult.FAILED) {
            clipboard.publish(source.clip, requestedAtMillis)
        }
        return ClipboardOutcome.Received(ClipboardReceipt.Received(source.clip, write))
    }

    suspend fun publishFile(source: CopySource.SavedFile, requestedAtMillis: Long): ClipboardOutcome.Files {
        val write = attempt("download", DownloadClipboardResult.FAILED) {
            downloads.publish(source.item, requestedAtMillis)
        }
        return source.withWrite(write)
    }

    private suspend fun <T : Enum<T>> attempt(kind: String, failed: T, write: suspend () -> T): T {
        var exception: Exception? = null
        val result = try {
            write()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            exception = error
            failed
        }
        diagnostics.record(
            level = if (result == failed) DiagnosticLevel.WARN else DiagnosticLevel.INFO,
            stage = DiagnosticStage.CLIPBOARD, event = "clipboard.recovery.publish", opId = currentDiagnosticOpId(),
            fields = buildMap {
                put("source", kind)
                put("outcome", result.name)
                exception?.let { put("errorType", it.javaClass.simpleName) }
            },
        )
        return result
    }
}
