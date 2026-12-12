package com.doraemon.windsend.ui.home

import android.content.res.Resources
import androidx.core.net.toUri
import com.doraemon.windsend.R
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import com.doraemon.windsend.runtime.ClipboardReceipt
import com.doraemon.windsend.runtime.CopyActionResult
import com.doraemon.windsend.runtime.PushActionResult
import com.doraemon.windsend.transfer.CompletedTransfer
import com.doraemon.windsend.transfer.DownloadClipboardResult
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.transfer.TransferFormatting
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
                    val res = completed.result
                    val message = if (res.fileCount == 0 && res.emptyDirCount > 0) {
                        resources.getString(R.string.transfer_sent_dirs, outcome.deviceName)
                    } else {
                        resources.getQuantityString(
                            R.plurals.transfer_sent_files_summary,
                            res.fileCount,
                            res.fileCount,
                            outcome.deviceName,
                            TransferFormatting.formatBytes(res.totalBytes),
                            TransferFormatting.formatSpeed(res.averageBytesPerSecond),
                        )
                    }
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

    fun fromCopyResult(resources: Resources, result: CopyActionResult, opId: String): ActionFeedback? =
        when (result) {
            // The card's progress strip already surfaces an active download.
            CopyActionResult.DownloadStarted -> null
            is ClipboardReceipt -> fromReceipt(resources, result, opId)
        }

    fun fromPushResult(
        resources: Resources,
        device: DeviceProfile,
        result: PushActionResult,
    ): ActionFeedback? {
        return when (result) {
            PushActionResult.EmptyClipboard -> ActionFeedback(
                id = 0L,
                message = resources.getString(R.string.device_push_empty_clipboard),
                isError = true,
            )

            is PushActionResult.TextPushed -> ActionFeedback(
                id = 0L,
                message = resources.getString(R.string.device_push_success, device.name),
            )

            // Inline DeviceCard progress strip surfaces clipboard image/file upload.
            is PushActionResult.TransferStarted -> null
        }
    }

    fun fromReceipt(
        resources: Resources,
        result: ClipboardReceipt,
        opId: String,
        swapPeer: String? = null,
    ): ActionFeedback {
        return when (result) {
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
            is ClipboardReceipt.Received -> receivedFeedback(resources, result, opId, swapPeer)
        }
    }

    private fun receivedFeedback(
        resources: Resources,
        result: ClipboardReceipt.Received,
        opId: String,
        swapPeer: String?,
    ): ActionFeedback {
        val clip = result.clip
        val failed = result.write == ClipboardWriteResult.FAILED
        val message = when (clip) {
            is RemoteClip.Text -> when (result.write) {
                ClipboardWriteResult.WRITTEN -> if (swapPeer == null) {
                    resources.getString(R.string.device_copy_text_success, previewText(clip.value))
                } else {
                    resources.getString(R.string.device_sync_success_with_text, swapPeer, previewText(clip.value))
                }
                ClipboardWriteResult.NEWER_CLIP -> resources.getString(R.string.received_text_newer_clip)
                ClipboardWriteResult.UNVERIFIED_CLIP -> resources.getString(R.string.received_text_unverified_clip)
                ClipboardWriteResult.FAILED -> resources.getString(R.string.device_copy_text_clipboard_failed)
            }
            is RemoteClip.File -> when (result.write) {
                ClipboardWriteResult.WRITTEN -> if (swapPeer == null) {
                    resources.getString(R.string.device_copy_image_saved, clip.displayName)
                } else {
                    resources.getString(R.string.device_sync_image_saved_copied, swapPeer, clip.displayName)
                }
                ClipboardWriteResult.NEWER_CLIP -> resources.getString(R.string.received_image_newer_clip)
                ClipboardWriteResult.UNVERIFIED_CLIP -> resources.getString(R.string.received_image_unverified_clip)
                ClipboardWriteResult.FAILED -> resources.getString(R.string.received_image_clipboard_failed)
            }
        }
        val image = (clip as? RemoteClip.File)?.let { FeedbackOpenTarget.SingleFile(it.uri.toUri(), it.mimeType) }
        return ActionFeedback(
            id = 0L,
            message = message,
            isError = failed,
            diagnosticOpId = opId.takeIf { failed },
            openTarget = image,
            shareTarget = when {
                image != null -> FeedbackShareTarget.Files(listOf(image.uri), image.mimeType)
                // A rejected text parcel can exceed the share Intent limit as well.
                clip is RemoteClip.Text && !failed -> FeedbackShareTarget.Text(clip.value)
                else -> null
            },
            copyTarget = result.recoveryTarget(opId),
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
