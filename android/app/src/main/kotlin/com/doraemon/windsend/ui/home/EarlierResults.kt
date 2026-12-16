package com.doraemon.windsend.ui.home

import com.doraemon.windsend.clipboard.ClipboardOutcome
import com.doraemon.windsend.feedback.CopyOffer
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.transfer.TransferOutcome

// Only failed operations belong here. A completed download with a skipped clipboard write
// still owns its saved file, and must never be presented as a failed transfer.
internal sealed class FailedCompletion(
    val peer: String?,
    val direction: TransferDirection,
    opId: String?,
) : FeedbackMessage {
    val diagnosticOpId = opId?.trim()?.takeIf { it.isNotEmpty() }

    class Files(val outcome: TransferOutcome.Failed) :
        FailedCompletion(outcome.deviceName, outcome.direction, outcome.diagnosticOpId)

    class Clipboard(peer: String, val error: ClipboardOutcome.Error, opId: String) :
        FailedCompletion(peer, error.direction, opId)
}

internal data class EarlierResults(val count: Int, val failures: List<FailedCompletion>)

// Freeze the selection on tap. A timeout or another batch may replace the bar while
// the dialog is open, but must not move a different action under the user's finger.
internal class FeedbackReview private constructor(
    val failures: List<FailedCompletion>,
    val copies: List<CopyOffer>,
) {
    companion object {
        fun of(failures: List<FailedCompletion>, copies: List<CopyOffer>): FeedbackReview? =
            if (failures.isEmpty() && copies.isEmpty()) null else FeedbackReview(failures, copies)
    }
}
