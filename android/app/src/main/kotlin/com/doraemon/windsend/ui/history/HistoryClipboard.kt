package com.doraemon.windsend.ui.history

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.history.HistoryContentType
import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.history.HistoryTextContent
import com.doraemon.windsend.history.TransferHistoryEntry
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import com.doraemon.windsend.transfer.DownloadClipboardResult
import kotlinx.coroutines.withContext

internal enum class HistoryCopyResult { WRITTEN, FAILED, SOURCE_UNAVAILABLE }

internal class HistoryClipboard(
    private val diagnostics: DiagnosticRecorder,
    private val onIncomingCopied: (String) -> Unit,
) {
    fun copyText(
        entry: TransferHistoryEntry,
        content: HistoryTextContent.Readable,
        write: (text: String, opId: String) -> Boolean,
    ): Boolean {
        val opId = entry.sourceOpId ?: diagnostics.nextOperationId()
        val copied = write(content.text, opId)
        val result = if (copied) HistoryCopyResult.WRITTEN else HistoryCopyResult.FAILED
        entry.finish(opId, result, content is HistoryTextContent.Complete)
        return copied
    }

    suspend fun copyImage(
        entry: TransferHistoryEntry,
        write: suspend () -> HistoryCopyResult,
    ): HistoryCopyResult {
        val opId = entry.sourceOpId ?: diagnostics.nextOperationId()
        val result = withContext(DiagnosticOperationContext(opId)) { write() }
        entry.finish(opId, result, entry.contentType == HistoryContentType.IMAGE)
        return result
    }

    suspend fun copyDownload(
        target: HistoryDownloadCopy,
        write: suspend (String, SavedDownloadItem) -> DownloadClipboardResult?,
    ): DownloadClipboardResult? {
        // LocalCopy already records the precise download outcome under the claim's ID.
        val incoming = target.incomingOpId?.takeIf(String::isNotBlank)
        val result = write(incoming ?: diagnostics.nextOperationId(), target.item) ?: return null
        if (result.copied && incoming != null) onIncomingCopied(incoming)
        return result
    }

    private val TransferHistoryEntry.sourceOpId get() = diagnosticOpId?.takeIf(String::isNotBlank)

    private fun TransferHistoryEntry.finish(opId: String, result: HistoryCopyResult, wholeEntry: Boolean) {
        val copied = result == HistoryCopyResult.WRITTEN
        val level = if (copied) DiagnosticLevel.DEBUG else DiagnosticLevel.WARN
        if (level.priority >= diagnostics.minLevel.priority) {
            diagnostics.record(
                level = level, stage = DiagnosticStage.CLIPBOARD, event = "clipboard.history.copy", opId = opId,
                fields = mapOf(
                    "entryId" to id.toString(), "direction" to direction.name, "type" to contentType.name,
                    "wholeEntry" to wholeEntry.toString(), "outcome" to result.name,
                ),
            )
        }
        // A swap shares one trace across both rows. A fragment or a batch member
        // also belongs to that trace without satisfying the original copy offer.
        if (copied && wholeEntry && direction == HistoryDirection.INCOMING) sourceOpId?.let(onIncomingCopied)
    }
}
