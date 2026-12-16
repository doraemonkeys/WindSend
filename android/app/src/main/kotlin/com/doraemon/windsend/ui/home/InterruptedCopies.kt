package com.doraemon.windsend.ui.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.doraemon.windsend.clipboard.CopySource
import com.doraemon.windsend.clipboard.deferredTextPreview
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.io.SaveDirectoryConfig
import com.doraemon.windsend.ui.feedback.FeedbackCopyTarget

// Identity also protects against stale clicks after a retry of the same operation.
internal sealed class CopyOffer(val peer: String, val target: FeedbackCopyTarget) {
    class Reply(val origin: ClipboardOrigin, opId: String, val source: CopySource.Reply) :
        CopyOffer(origin.peer, FeedbackCopyTarget(opId, source))

    class Download(peer: String, opId: String, val source: CopySource.SavedFile, val directories: SaveDirectoryConfig) :
        CopyOffer(peer, FeedbackCopyTarget(opId, source))

    fun forReview(): CopyOffer = when (this) {
        is Download -> Download(peer, target.opId, source, directories)
        is Reply -> {
            val preview = (source as? CopySource.ReceivedClip)?.clip?.deferredTextPreview()
            Reply(origin, target.opId, preview?.let(CopySource::HistoryText) ?: source)
        }
    }
}

/** Only the current window session needs a fallback for replies not yet committed to history. */
internal class InterruptedCopies(private val diagnostics: DiagnosticRecorder) {
    var items by mutableStateOf(emptyList<CopyOffer>())
        private set

    fun keep(message: FeedbackMessage, reason: String): Boolean {
        val offer = (message as? FeedbackMessage.Receipt)?.offer ?: return false
        keep(offer, reason)
        return true
    }

    fun keep(offer: CopyOffer, reason: String) {
        val retained = offer.forReview()
        val opId = retained.target.opId
        val others = items.filterNot { it.target.opId == opId }
        items = listOf(retained) + others.take(MAX_INTERRUPTED_COPIES - 1)
        if (others.size == MAX_INTERRUPTED_COPIES) {
            diagnostics.record(
                level = DiagnosticLevel.INFO, stage = DiagnosticStage.UI,
                event = "ui.clipboard.copy_evicted", opId = others.last().target.opId,
                fields = mapOf("capacity" to MAX_INTERRUPTED_COPIES.toString()),
            )
        }
        diagnostics.record(
            level = DiagnosticLevel.DEBUG, stage = DiagnosticStage.UI,
            event = "ui.clipboard.copy_deferred", opId = opId,
            fields = mapOf(
                "reason" to reason, "pending" to items.size.toString(),
                "source" to when (retained.target.source) {
                    is CopySource.ReceivedClip -> "local"
                    is CopySource.HistoryText -> "history"
                    is CopySource.SavedFile -> "download"
                },
            ),
        )
    }

    fun take(item: CopyOffer): Boolean {
        if (items.none { it === item }) return false
        forget(item.target.opId)
        return true
    }

    fun forget(opId: String) {
        if (items.isNotEmpty()) items = items.filterNot { it.target.opId == opId }
    }

    fun clear() { items = emptyList() }

    private companion object {
        const val MAX_INTERRUPTED_COPIES = 8
    }
}
