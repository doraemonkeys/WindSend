package com.doraemon.windsend.ui.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.runtime.deferredTextPreview
import com.doraemon.windsend.ui.feedback.FeedbackCopyTarget

// Identity also protects against stale clicks after a retry of the same operation.
internal class InterruptedCopy(val origin: ClipboardOrigin, val target: FeedbackCopyTarget)

/** Only the current window session needs a fallback for replies not yet committed to history. */
internal class InterruptedCopies(private val diagnostics: DiagnosticRecorder) {
    var items by mutableStateOf(emptyList<InterruptedCopy>())
        private set

    fun keep(message: FeedbackMessage, reason: String): Boolean {
        val received = message as? FeedbackMessage.Clipboard ?: return false
        keep(received.origin, received.copyTarget ?: return false, reason)
        return true
    }

    fun keep(origin: ClipboardOrigin, target: FeedbackCopyTarget, reason: String) {
        val opId = target.opId
        val preview = (target as? FeedbackCopyTarget.Available)?.clip?.deferredTextPreview()
        val retained = if (preview == null) target else FeedbackCopyTarget.HistoryText(opId, preview)
        val others = items.filterNot { it.target.opId == opId }
        items = listOf(InterruptedCopy(origin, retained)) + others.take(MAX_INTERRUPTED_COPIES - 1)
        diagnostics.record(
            level = DiagnosticLevel.DEBUG, stage = DiagnosticStage.UI,
            event = "ui.clipboard.copy_deferred", opId = opId,
            fields = mapOf(
                "reason" to reason, "pending" to items.size.toString(),
                "source" to if (retained is FeedbackCopyTarget.HistoryText) "history" else "local",
            ),
        )
    }

    fun take(item: InterruptedCopy): Boolean {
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
