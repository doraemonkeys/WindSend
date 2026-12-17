package com.doraemon.windsend.ui.home

import android.content.res.Resources
import com.doraemon.windsend.R
import com.doraemon.windsend.clipboard.ClipboardReceipt
import com.doraemon.windsend.clipboard.clipboardPreview
import com.doraemon.windsend.feedback.ClipboardOrigin
import com.doraemon.windsend.feedback.FileActions
import com.doraemon.windsend.feedback.copyMessage
import com.doraemon.windsend.feedback.summaryMessageId
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.transfer.CompletedTransfer
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.transfer.TransferOutcome
import com.doraemon.windsend.transfer.summary
import com.doraemon.windsend.ui.feedback.ActionFeedback
import com.doraemon.windsend.ui.feedback.FeedbackContent
import com.doraemon.windsend.ui.feedback.toActionFeedback

internal data class FailureDetails(val title: String, val reason: String)

/**
 * Maps domain outcomes into concise, actionable [ActionFeedback] models so [HomeScreen] stays
 * focused on layout and interaction orchestration.
 */
internal object HomeFeedbackMapper {
    fun fromTransfer(
        transfer: FeedbackMessage.Transfer,
        summary: String,
    ): ActionFeedback {
        val download = transfer.outcome.completed as? CompletedTransfer.Downloaded
        return ActionFeedback(
            id = 0L,
            message = summary,
            isError = download?.clipboard?.failed == true,
            copyTarget = transfer.copyTarget,
            content = download?.let { FileActions.forDownload(it.result, transfer.directories) }?.let(FeedbackContent::Files),
        )
    }

    fun fromSavedCopy(message: FeedbackMessage.SavedCopy, summary: String) = ActionFeedback(
        id = 0L,
        message = summary,
        isError = message.receipt.outcome.failed,
        copyTarget = message.copyTarget,
        content = FeedbackContent.Files(FileActions.forSavedItem(message.receipt.source.item)),
    )

    fun fromPartialText(partial: FeedbackMessage.PartialText, summary: String) = ActionFeedback(
        id = 0L,
        message = summary,
        isError = true,
        content = FeedbackContent.History(partial.opId),
    )

    private fun cancelled(resources: Resources, outcome: TransferOutcome.Cancelled): ActionFeedback {
        val msgRes = if (outcome.direction == TransferDirection.DOWNLOAD) {
            R.string.transfer_download_cancelled
        } else {
            R.string.transfer_cancelled
        }
        val name = outcome.deviceName ?: resources.getString(R.string.transfer_target_device)
        return ActionFeedback(id = 0L, message = resources.getString(msgRes, name))
    }

    fun resolve(resources: Resources, entry: FeedbackEntry): ActionFeedback {
        val feedback = when (val message = entry.message) {
            FeedbackMessage.ReviewOnly -> return ActionFeedback(
                id = entry.id,
                message = resources.getString(R.string.feedback_earlier_results),
                isError = !entry.earlier?.failures.isNullOrEmpty(),
            )
            is FeedbackMessage.Ready -> message.feedback
            is FeedbackMessage.Transfer -> fromTransfer(message, message.outcome.summary(resources))
            is FeedbackMessage.SavedCopy -> fromSavedCopy(message, message.receipt.copyMessage(resources))
            is FeedbackMessage.Cancelled -> cancelled(resources, message.outcome)
            is FeedbackMessage.Clipboard -> fromReceipt(resources, message)
            is FeedbackMessage.Ping -> ActionFeedback(
                id = 0L,
                message = resources.getString(R.string.device_ping_success, message.peer),
            )
            is FeedbackMessage.Pushed -> ActionFeedback(
                id = 0L,
                message = resources.getString(R.string.device_push_success, message.peer),
            )
            is FeedbackMessage.PartialText ->
                fromPartialText(message, resources.getString(R.string.history_text_partial_action))
            FeedbackMessage.TextUnavailable -> ActionFeedback(
                id = 0L, message = resources.getString(R.string.history_text_unavailable), isError = true,
            )
            FeedbackMessage.EmptyClipboard -> ActionFeedback(
                id = 0L,
                message = resources.getString(R.string.device_push_empty_clipboard),
                isError = true,
            )
            is FeedbackMessage.Failed -> message.reason.toActionFeedback(resources, message.opId)
            is FailedCompletion -> fromFailure(resources, message)
        }
        val earlier = entry.earlier
        // The review button already counts failures. Keep the whole message area for the
        // latest result when there are no other outcomes to summarize.
        val summary = if (earlier == null || earlier.count == earlier.failures.size) feedback.message else {
            resources.getQuantityString(R.plurals.feedback_batch_more, earlier.count, feedback.message, earlier.count)
        }
        return feedback.copy(id = entry.id, message = summary)
    }

    fun failureDetails(resources: Resources, failure: FailedCompletion): FailureDetails {
        val peer = failure.peer?.takeIf { it.isNotBlank() } ?: resources.getString(R.string.transfer_target_device)
        val upload = failure.direction == TransferDirection.UPLOAD
        return when (failure) {
            is FailedCompletion.Files -> FailureDetails(
                title = resources.getString(
                    if (upload) R.string.transfer_result_upload_failed_title else R.string.transfer_result_download_failed_title,
                    peer,
                ),
                reason = UserErrorMessageMapper.formatTransferFailure(resources, failure.outcome),
            )
            is FailedCompletion.Clipboard -> FailureDetails(
                title = resources.getString(
                    R.string.clipboard_peer_result, peer,
                    resources.getString(if (upload) R.string.shortcut_upload_failed else R.string.shortcut_download_failed),
                ),
                reason = UserErrorMessageMapper.describeFailure(failure.error.reason).resolve(resources),
            )
        }
    }

    private fun fromFailure(resources: Resources, failure: FailedCompletion): ActionFeedback {
        val details = failureDetails(resources, failure)
        return ActionFeedback(
            id = 0L,
            message = resources.getString(R.string.feedback_failure_detail, details.title, details.reason),
            isError = true,
            diagnosticOpId = failure.diagnosticOpId,
        )
    }

    private fun fromReceipt(
        resources: Resources,
        feedback: FeedbackMessage.Clipboard,
    ): ActionFeedback {
        val swapPeer = (feedback.origin as? ClipboardOrigin.Swap)?.peer
        val mapped = when (val result = feedback.receipt) {
            ClipboardReceipt.Empty -> ActionFeedback(
                id = 0L,
                message = if (swapPeer == null) resources.getString(R.string.device_copy_empty)
                else resources.getString(R.string.device_sync_success_empty, swapPeer),
            )
            is ClipboardReceipt.Echo -> ActionFeedback(
                id = 0L,
                message = resources.getString(R.string.device_sync_same_text, result.text.clipboardPreview()),
                content = FeedbackContent.Text(result.text),
            )
            is ClipboardReceipt.Received -> receivedFeedback(resources, result, feedback)
            is ClipboardReceipt.TextReference -> ActionFeedback(
                id = 0L,
                message = resources.getString(result.summaryMessageId()),
                content = FeedbackContent.History(feedback.opId),
                copyTarget = feedback.copyTarget,
                isError = result.write == ClipboardWriteResult.FAILED,
            )
        }
        return (feedback.origin as? ClipboardOrigin.Shortcut)?.peer?.let { peer ->
            mapped.copy(message = resources.getString(R.string.clipboard_peer_result, peer, mapped.message))
        } ?: mapped
    }

    private fun receivedFeedback(
        resources: Resources,
        result: ClipboardReceipt.Received,
        feedback: FeedbackMessage.Clipboard,
    ): ActionFeedback {
        val clip = result.clip
        val swapPeer = (feedback.origin as? ClipboardOrigin.Swap)?.peer
        val failed = feedback.writeFailed
        val message = if (!result.copied) {
            resources.getString(result.summaryMessageId())
        } else when (clip) {
            is RemoteClip.Text -> if (swapPeer == null) {
                resources.getString(R.string.device_copy_text_success, clip.value.clipboardPreview())
            } else {
                resources.getString(R.string.device_sync_success_with_text, swapPeer, clip.value.clipboardPreview())
            }
            is RemoteClip.File -> if (swapPeer == null) {
                resources.getString(R.string.device_copy_image_saved, clip.displayName)
            } else {
                resources.getString(R.string.device_sync_image_saved_copied, swapPeer, clip.displayName)
            }
        }
        return ActionFeedback(
            id = 0L,
            message = message,
            isError = failed,
            diagnosticOpId = feedback.opId.takeIf { failed },
            content = when (clip) {
                is RemoteClip.File -> FeedbackContent.Files(FileActions.forImage(clip))
                // A rejected text parcel can exceed the share Intent limit as well.
                is RemoteClip.Text -> if (failed) null else FeedbackContent.Text(clip.value)
            },
            copyTarget = feedback.copyTarget,
        )
    }
}
