package com.doraemon.windsend.ui.home

import android.content.res.Resources
import androidx.core.net.toUri
import com.doraemon.windsend.R
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import com.doraemon.windsend.runtime.CopyActionResult
import com.doraemon.windsend.runtime.PushActionResult
import com.doraemon.windsend.runtime.SyncActionResult
import com.doraemon.windsend.transfer.CompletedTransfer
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.transfer.TransferFormatting
import com.doraemon.windsend.transfer.TransferOutcome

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
                    val onlySkippedEmptyDirs = res.fileCount == 0 &&
                        res.createdDirectoryCount == 0 &&
                        res.skippedEmptyDirectoryCount > 0
                    val openTarget = when {
                        onlySkippedEmptyDirs -> null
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
                    val message = when {
                        onlySkippedEmptyDirs -> {
                            resources.getString(R.string.transfer_received_empty_dirs_skipped, outcome.deviceName)
                        }

                        res.fileCount == 0 && res.createdDirectoryCount > 0 -> {
                            resources.getString(R.string.transfer_received_dirs, outcome.deviceName)
                        }

                        completed.copiedSingleImageToClipboard && savedItems.size == 1 -> {
                            resources.getString(
                                R.string.transfer_received_single_image_copied,
                                savedItems.first().displayName,
                                TransferFormatting.formatBytes(res.totalBytes),
                            )
                        }

                        else -> resources.getQuantityString(
                            R.plurals.transfer_received_files_summary,
                            res.fileCount,
                            res.fileCount,
                            outcome.deviceName,
                            TransferFormatting.formatBytes(res.totalBytes),
                            TransferFormatting.formatSpeed(res.averageBytesPerSecond),
                        )
                    }
                    ActionFeedback(
                        id = 0L,
                        message = message,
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

    fun fromCopyResult(resources: Resources, result: CopyActionResult, opId: String): ActionFeedback? {
        return when (result) {
            is CopyActionResult.TextCopied -> when {
                result.text.isEmpty() -> ActionFeedback(
                    id = 0L,
                    message = resources.getString(R.string.device_copy_empty_text),
                )

                !result.copiedToClipboard -> ActionFeedback(
                    id = 0L,
                    message = resources.getString(R.string.device_copy_text_clipboard_failed),
                    diagnosticOpId = opId,
                    isError = true,
                )

                else -> ActionFeedback(
                    id = 0L,
                    message = resources.getString(
                        R.string.device_copy_text_success,
                        previewText(result.text),
                    ),
                    shareTarget = FeedbackShareTarget.Text(result.text),
                )
            }

            is CopyActionResult.ImageSaved -> {
                val msgRes = if (result.copiedToClipboard) {
                    R.string.device_copy_image_saved
                } else {
                    R.string.device_copy_image_saved_only
                }
                ActionFeedback(
                    id = 0L,
                    message = resources.getString(msgRes, result.saved.displayName),
                    openTarget = FeedbackOpenTarget.SingleFile(
                        uri = result.saved.uri,
                        mimeType = result.saved.mimeType,
                    ),
                    shareTarget = FeedbackShareTarget.Files(
                        uris = listOf(result.saved.uri),
                        mimeType = result.saved.mimeType,
                    ),
                )
            }

            // Inline DeviceCard progress strip immediately surfaces the active download.
            is CopyActionResult.DownloadStarted -> null
        }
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

    fun fromSyncResult(
        resources: Resources,
        device: DeviceProfile,
        result: SyncActionResult,
        opId: String,
    ): ActionFeedback {
        return when (result) {
            is SyncActionResult.TextReceived -> when {
                result.receivedText.isEmpty() -> ActionFeedback(
                    id = 0L,
                    message = resources.getString(R.string.device_sync_success_empty, device.name),
                )

                !result.copiedToClipboard -> ActionFeedback(
                    id = 0L,
                    message = resources.getString(R.string.device_sync_text_clipboard_failed, device.name),
                    diagnosticOpId = opId,
                    isError = true,
                )

                else -> ActionFeedback(
                    id = 0L,
                    message = resources.getString(
                        R.string.device_sync_success_with_text,
                        device.name,
                        previewText(result.receivedText),
                    ),
                    shareTarget = FeedbackShareTarget.Text(result.receivedText),
                )
            }

            is SyncActionResult.ImageReceived -> {
                val msgRes = if (result.copiedToClipboard) {
                    R.string.device_sync_image_saved_copied
                } else {
                    R.string.device_sync_image_saved
                }
                ActionFeedback(
                    id = 0L,
                    message = resources.getString(
                        msgRes,
                        device.name,
                        result.saved.displayName,
                    ),
                    openTarget = FeedbackOpenTarget.SingleFile(
                        uri = result.saved.uri,
                        mimeType = result.saved.mimeType,
                    ),
                    shareTarget = FeedbackShareTarget.Files(
                        uris = listOf(result.saved.uri),
                        mimeType = result.saved.mimeType,
                    ),
                )
            }
        }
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
