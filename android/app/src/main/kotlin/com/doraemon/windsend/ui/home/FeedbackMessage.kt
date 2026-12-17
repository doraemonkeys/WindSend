package com.doraemon.windsend.ui.home

import com.doraemon.windsend.clipboard.ClipboardOutcome
import com.doraemon.windsend.clipboard.ClipboardReceipt
import com.doraemon.windsend.clipboard.CopySource
import com.doraemon.windsend.clipboard.copySource
import com.doraemon.windsend.feedback.ClipboardOrigin
import com.doraemon.windsend.feedback.CopyOffer
import com.doraemon.windsend.io.SaveDirectoryConfig
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.OperationFailure
import com.doraemon.windsend.transfer.TransferOutcome
import com.doraemon.windsend.ui.feedback.ActionFeedback

// A reply can arrive between windows. Resolve strings only in the composition displaying it.
internal sealed interface FeedbackMessage {
    sealed interface Receipt : FeedbackMessage {
        val opId: String
        val offer: CopyOffer?
        val copyTarget get() = offer?.target
    }

    // A change of language should reformat the result without retargeting the Open button.
    data class Transfer(
        val outcome: TransferOutcome.Success,
        override val opId: String,
        val directories: SaveDirectoryConfig,
    ) : Receipt {
        override val offer = CopySource.SavedFile.from(outcome)?.let {
            CopyOffer.Download(outcome.deviceName, opId, it)
        }
    }
    class SavedCopy(
        val receipt: ClipboardOutcome.SavedCopy,
        override val opId: String,
        peer: String,
    ) : Receipt {
        override val offer = receipt.retrySource?.let { CopyOffer.Download(peer, opId, it) }
    }
    data class Cancelled(val outcome: TransferOutcome.Cancelled) : FeedbackMessage
    // A fragment may be several MiB. Only the detail view needs its body, on explicit request.
    data class PartialText(val opId: String) : FeedbackMessage
    data object TextUnavailable : FeedbackMessage
    data class Ready(val feedback: ActionFeedback) : FeedbackMessage
    data class Clipboard(
        val receipt: ClipboardReceipt,
        override val opId: String,
        val origin: ClipboardOrigin,
    ) : Receipt {
        override val offer = receipt.copySource?.let { CopyOffer.Reply(origin, opId, it) }
        val writeFailed = receipt is ClipboardReceipt.Delivery && receipt.write == ClipboardWriteResult.FAILED
    }
    data class Pushed(val peer: String) : FeedbackMessage
    data object EmptyClipboard : FeedbackMessage
    data class Ping(val peer: String) : FeedbackMessage
    data class Failed(val reason: OperationFailure, val opId: String) : FeedbackMessage
}

internal data class FeedbackEntry(
    val id: Long,
    val message: FeedbackMessage,
    val earlier: EarlierResults? = null,
    val interruptedIds: Set<String> = emptySet(),
)
