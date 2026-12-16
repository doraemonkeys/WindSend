package com.doraemon.windsend.ui.home

import android.content.res.Resources
import androidx.core.net.toUri
import com.doraemon.windsend.R
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import com.doraemon.windsend.runtime.ClipboardReceipt
import com.doraemon.windsend.runtime.messageId
import com.doraemon.windsend.transfer.CompletedTransfer
import com.doraemon.windsend.transfer.DownloadClipboardResult
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.transfer.TransferOutcome
import com.doraemon.windsend.transfer.onlySkippedEmptyDirs
import com.doraemon.windsend.transfer.summary

/**
 * Maps domain outcomes into concise, actionable [ActionFeedback] models so [HomeScreen] stays
 * focused on layout and interaction orchestration.
 */
internal object HomeFeedbackMapper {
    private const val MAX_PREVIEW_CHARS: Int = 40
    private const val MAX_QUICK_SHARE_URIS: Int = 50

    fun fromTransferOutcome(
        resources: Resources,
        outcome: TransferOutcome,
        fileSaveTreeUri: String?,
        imageSaveTreeUri: String?,
    ): ActionFeedback {
        return when (outcome) {
            is TransferOutcome.Success -> when (val completed = outcome.completed) {
                is CompletedTransfer.Uploaded -> {
                    val message = completed.summary(resources, outcome.deviceName)
                    ActionFeedback(id = 0L, message = message)
                }

                is CompletedTransfer.Downloaded -> {
                    val res = completed.result
                    val savedItems = res.savedItems
                    val allImages = savedItems.isNotEmpty() &&
                        savedItems.all { it.bucket == DownloadTargetBucket.IMAGES }
                    val openTarget = when {
                        res.onlySkippedEmptyDirs -> null
                        res.fileCount == 1 && savedItems.size == 1 -> {
                            val item = savedItems.first()
                            FeedbackOpenTarget.SingleFile(
                                uri = item.locationUri.toUri(),
                                mimeType = item.mimeType,
                            )
                        }

                        else -> FeedbackOpenTarget.SavedDirectory(
                            customTreeUri = if (allImages) imageSaveTreeUri else fileSaveTreeUri,
                            isImagesBucket = allImages,
                        )
                    }
                    // Only offer one-tap multi-file share when the entire downloaded batch fits in
                    // a compact Binder Intent; larger folders still expose "Open folder".
                    val shareTarget = if (
                        savedItems.isNotEmpty() &&
                        res.fileCount <= MAX_QUICK_SHARE_URIS &&
                        savedItems.size == res.fileCount
                    ) {
                        val shareMime = when {
                            savedItems.size == 1 -> savedItems.first().mimeType
                            allImages -> "image/*"
                            else -> "*/*"
                        }
                        FeedbackShareTarget.Files(
                            uris = savedItems.map { it.locationUri.toUri() },
                            mimeType = shareMime,
                        )
                    } else {
                        null
                    }
                    ActionFeedback(
                        id = 0L,
                        message = completed.summary(resources, outcome.deviceName),
                        isError = completed.clipboard == DownloadClipboardResult.FAILED,
                        openTarget = openTarget,
                        shareTarget = shareTarget,
                    )
                }
            }

            is TransferOutcome.Cancelled -> {
                val msgRes = if (outcome.direction == TransferDirection.DOWNLOAD) {
                    R.string.transfer_download_cancelled
                } else {
                    R.string.transfer_cancelled
                }
                val name = outcome.deviceName ?: resources.getString(R.string.transfer_target_device)
                ActionFeedback(id = 0L, message = resources.getString(msgRes, name))
            }

            is TransferOutcome.Failed -> ActionFeedback(
                id = 0L,
                message = UserErrorMessageMapper.formatTransferFailure(resources, outcome),
                isError = true,
                diagnosticOpId = outcome.diagnosticOpId,
            )
        }
    }

    fun resolve(resources: Resources, entry: FeedbackEntry): ActionFeedback {
        val feedback = when (val message = entry.message) {
            is FeedbackMessage.Ready -> message.feedback
            is FeedbackMessage.Clipboard -> fromReceipt(resources, message)
            is FeedbackMessage.Ping -> ActionFeedback(
                id = 0L,
                message = resources.getString(R.string.device_ping_success, message.peer),
            )
            is FeedbackMessage.Pushed -> ActionFeedback(
                id = 0L,
                message = resources.getString(R.string.device_push_success, message.peer),
            )
            FeedbackMessage.TextUnavailable -> ActionFeedback(
                id = 0L, message = resources.getString(R.string.history_text_unavailable), isError = true,
            )
            FeedbackMessage.EmptyClipboard -> ActionFeedback(
                id = 0L,
                message = resources.getString(R.string.device_push_empty_clipboard),
                isError = true,
            )
            is FeedbackMessage.Failed -> fromError(resources, message.error, message.opId)
        }
        val earlier = entry.earlier ?: return feedback.copy(id = entry.id)
        val summary = if (earlier.failures == 0) {
            resources.getQuantityString(R.plurals.feedback_batch_more, earlier.count, feedback.message, earlier.count)
        } else {
            resources.getQuantityString(
                R.plurals.feedback_batch_failures, earlier.count, feedback.message, earlier.count, earlier.failures,
            )
        }
        return feedback.copy(id = entry.id, message = summary)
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
                message = resources.getString(R.string.device_sync_same_text, previewText(result.text)),
                shareTarget = FeedbackShareTarget.Text(result.text),
            )
            is ClipboardReceipt.Received -> receivedFeedback(resources, result, feedback)
            is ClipboardReceipt.StoredText -> ActionFeedback(
                id = 0L,
                message = resources.getString(result.write.messageId(image = false)),
                openTarget = FeedbackOpenTarget.History(feedback.opId),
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
        val failed = feedback.failed
        val message = when (clip) {
            is RemoteClip.Text -> when (result.write) {
                ClipboardWriteResult.WRITTEN -> if (swapPeer == null) {
                    resources.getString(R.string.device_copy_text_success, previewText(clip.value))
                } else {
                    resources.getString(R.string.device_sync_success_with_text, swapPeer, previewText(clip.value))
                }
                else -> resources.getString(result.write.messageId(image = false))
            }
            is RemoteClip.File -> when (result.write) {
                ClipboardWriteResult.WRITTEN -> if (swapPeer == null) {
                    resources.getString(R.string.device_copy_image_saved, clip.displayName)
                } else {
                    resources.getString(R.string.device_sync_image_saved_copied, swapPeer, clip.displayName)
                }
                else -> resources.getString(result.write.messageId(image = true))
            }
        }
        val image = (clip as? RemoteClip.File)?.let { FeedbackOpenTarget.SingleFile(it.uri.toUri(), it.mimeType) }
        return ActionFeedback(
            id = 0L,
            message = message,
            isError = failed,
            diagnosticOpId = feedback.opId.takeIf { failed },
            openTarget = image,
            shareTarget = when {
                image != null -> FeedbackShareTarget.Files(listOf(image.uri), image.mimeType)
                // A rejected text parcel can exceed the share Intent limit as well.
                clip is RemoteClip.Text && !failed -> FeedbackShareTarget.Text(clip.value)
                else -> null
            },
            copyTarget = feedback.copyTarget,
        )
    }

    fun fromError(
        resources: Resources,
        err: Throwable,
        diagnosticOpId: String? = null,
    ): ActionFeedback {
        return ActionFeedback(
            id = 0L,
            message = UserErrorMessageMapper.formatThrowable(resources, err),
            isError = true,
            diagnosticOpId = diagnosticOpId,
        )
    }

    private fun previewText(text: String): String {
        val singleLine = text.replace('\n', ' ').trim()
        return if (singleLine.length > MAX_PREVIEW_CHARS) {
            singleLine.substring(0, MAX_PREVIEW_CHARS) + "…"
        } else {
            singleLine
        }
    }
}
