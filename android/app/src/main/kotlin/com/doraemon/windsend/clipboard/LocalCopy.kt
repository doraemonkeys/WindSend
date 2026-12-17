package com.doraemon.windsend.clipboard

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.history.IncomingRecord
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
    val history: IncomingRecord?
    val isRevoked get() = history?.revokedByUser == true

    sealed interface Reply : CopySource
    sealed interface Local : CopySource

    // A preview only identifies a deferred reply. It can never be published directly.
    data class HistoryText(val preview: String, override val history: IncomingRecord? = null) : Reply
    data class ReceivedClip(val clip: RemoteClip, override val history: IncomingRecord? = null) : Reply, Local

    class SavedFile private constructor(
        val item: SavedDownloadItem,
        override val history: IncomingRecord?,
    ) : Local {
        companion object {
            fun from(transfer: TransferOutcome): SavedFile? {
                if (transfer !is TransferOutcome.Success) return null
                val download = transfer.completed as? CompletedTransfer.Downloaded ?: return null
                // NotApplicable also covers a folder containing one file. A bounded list alone
                // cannot establish that the original request was for a standalone file.
                if (!download.clipboard.copySkippedOrFailed || download.result.fileCount != 1) return null
                val item = download.result.savedItems.singleOrNull() ?: return null
                return SavedFile(item, download.history).takeUnless { it.isRevoked }
            }
        }
    }
}

internal val ClipboardReceipt.copySource: CopySource.Reply?
    get() {
        if (this !is ClipboardReceipt.Delivery || copied || history?.revokedByUser == true) return null
        return when (this) {
            is ClipboardReceipt.Received -> CopySource.ReceivedClip(clip, history)
            is ClipboardReceipt.TextReference -> CopySource.HistoryText(preview, history)
        }
    }

// Only deferred home feedback uses history. A live shortcut still owns the original reply.
internal val ClipboardOutcome.localCopySource: CopySource.Local?
    get() = when (this) {
        is ClipboardOutcome.Reply -> receipt.copySource as? CopySource.Local
        is ClipboardOutcome.Files -> CopySource.SavedFile.from(outcome)
        is ClipboardOutcome.SavedCopy -> retrySource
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

    suspend fun publishClip(source: CopySource.ReceivedClip, requestedAtMillis: Long): ClipboardOutcome.Reply {
        val write = attempt("received", ClipboardWriteResult.FAILED, { it == ClipboardWriteResult.FAILED }) {
            clipboard.publish(source.clip, requestedAtMillis)
        }
        return ClipboardOutcome.Reply(ClipboardReceipt.Received(source.clip, write, source.history))
    }

    suspend fun publishSavedItem(item: SavedDownloadItem, requestedAtMillis: Long): DownloadClipboardResult =
        attempt("download", DownloadClipboardResult.WRITE_FAILED, DownloadClipboardResult::failed) {
            downloads.publish(item, requestedAtMillis)
        }

    suspend fun publishFile(source: CopySource.SavedFile, requestedAtMillis: Long): ClipboardOutcome.SavedCopy {
        return ClipboardOutcome.SavedCopy(source, publishSavedItem(source.item, requestedAtMillis))
    }

    private suspend fun <T : Enum<T>> attempt(
        kind: String,
        fallback: T,
        isFailure: (T) -> Boolean,
        write: suspend () -> T,
    ): T {
        var exception: Exception? = null
        val result = try {
            write()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            exception = error
            fallback
        }
        diagnostics.record(
            level = if (isFailure(result)) DiagnosticLevel.WARN else DiagnosticLevel.INFO,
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
