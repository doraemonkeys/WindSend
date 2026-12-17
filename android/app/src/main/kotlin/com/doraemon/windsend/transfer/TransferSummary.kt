package com.doraemon.windsend.transfer

import android.content.res.Resources
import com.doraemon.windsend.R

internal val ActiveTransferState.preparationLabel: Int
    get() = when {
        startKind == TransferStartKind.CLIPBOARD_REQUEST && direction == TransferDirection.UPLOAD -> R.string.shortcut_uploading
        startKind == TransferStartKind.CLIPBOARD_REQUEST -> R.string.shortcut_downloading
        direction == TransferDirection.DOWNLOAD -> R.string.transfer_preparing_download
        else -> R.string.transfer_preparing
    }

internal fun TransferOutcome.Success.summary(resources: Resources): String =
    when (val transfer = completed) {
        is CompletedTransfer.Downloaded -> transfer.summary(resources, deviceName)
        is CompletedTransfer.Uploaded -> transfer.summary(resources, deviceName)
    }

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

// Notifications and foreground feedback must agree on what a subsequent Push will send.
internal fun CompletedTransfer.Downloaded.summary(resources: Resources, deviceName: String): String {
    val message = when (clipboard) {
        DownloadClipboardResult.TEXT -> R.string.transfer_received_text_copied
        DownloadClipboardResult.FILE -> R.string.transfer_received_file_copied
        DownloadClipboardResult.NEWER_CLIP -> R.string.transfer_received_newer_clip
        DownloadClipboardResult.UNVERIFIED_CLIP -> R.string.transfer_received_unverified_clip
        DownloadClipboardResult.SOURCE_UNAVAILABLE -> R.string.download_copy_unavailable
        DownloadClipboardResult.CONTENT_READ_FAILED -> R.string.download_copy_read_failed
        DownloadClipboardResult.WRITE_FAILED -> R.string.transfer_received_clipboard_failed
        DownloadPublication.NotApplicable -> null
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
        else -> fileCountSummary(resources, deviceName)
    }
}

// Standalone downloads embed the file name in summary(); provide a filename-free lock-screen body.
internal val CompletedTransfer.Downloaded.redactsOnLockScreen: Boolean
    get() = clipboard != DownloadPublication.NotApplicable

internal fun CompletedTransfer.Downloaded.publicSummary(resources: Resources, deviceName: String): String? =
    if (redactsOnLockScreen) fileCountSummary(resources, deviceName) else null

private fun CompletedTransfer.Downloaded.fileCountSummary(resources: Resources, deviceName: String): String =
    resources.getQuantityString(
        R.plurals.transfer_received_files_summary,
        result.fileCount,
        result.fileCount,
        deviceName,
        TransferFormatting.formatBytes(result.totalBytes),
        TransferFormatting.formatSpeed(result.averageBytesPerSecond),
    )
