package com.doraemon.windsend.transfer

import android.content.res.Resources
import com.doraemon.windsend.R
import com.doraemon.windsend.protocol.transfer.DownloadResult

internal fun CompletedTransfer.Uploaded.summary(resources: Resources, deviceName: String): String {
    if (result.fileCount == 0 && result.emptyDirCount > 0) {
        return resources.getString(R.string.transfer_sent_dirs, deviceName)
    }
    return resources.getQuantityString(
        R.plurals.transfer_sent_files_summary,
        result.fileCount,
        result.fileCount,
        deviceName,
        TransferFormatting.formatBytes(result.totalBytes),
        TransferFormatting.formatSpeed(result.averageBytesPerSecond),
    )
}

internal val DownloadResult.onlySkippedEmptyDirs: Boolean
    get() = fileCount == 0 && createdDirectoryCount == 0 && skippedEmptyDirectoryCount > 0

// Notifications and foreground feedback must agree on what a subsequent Push will send.
internal fun CompletedTransfer.Downloaded.summary(resources: Resources, deviceName: String): String {
    val message = when (clipboard) {
        DownloadClipboardResult.TEXT -> R.string.transfer_received_text_copied
        DownloadClipboardResult.FILE -> R.string.transfer_received_file_copied
        DownloadClipboardResult.NEWER_CLIP -> R.string.transfer_received_newer_clip
        DownloadClipboardResult.UNVERIFIED_CLIP -> R.string.transfer_received_unverified_clip
        DownloadClipboardResult.FAILED -> R.string.transfer_received_clipboard_failed
        DownloadClipboardResult.NOT_APPLICABLE -> null
    }
    if (message != null) {
        return resources.getString(
            message,
            result.savedItems.singleOrNull()?.displayName.orEmpty(),
            TransferFormatting.formatBytes(result.totalBytes),
        )
    }
    return when {
        result.onlySkippedEmptyDirs -> resources.getString(R.string.transfer_received_empty_dirs_skipped, deviceName)
        result.fileCount == 0 && result.createdDirectoryCount > 0 ->
            resources.getString(R.string.transfer_received_dirs, deviceName)
        else -> resources.getQuantityString(
            R.plurals.transfer_received_files_summary,
            result.fileCount,
            result.fileCount,
            deviceName,
            TransferFormatting.formatBytes(result.totalBytes),
            TransferFormatting.formatSpeed(result.averageBytesPerSecond),
        )
    }
}
