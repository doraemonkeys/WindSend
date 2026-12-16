package com.doraemon.windsend.shortcut

import android.content.res.Resources
import com.doraemon.windsend.R
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.runtime.ClipboardReceipt
import com.doraemon.windsend.transfer.CompletedTransfer
import com.doraemon.windsend.transfer.DownloadClipboardResult
import com.doraemon.windsend.transfer.TransferOutcome
import com.doraemon.windsend.transfer.onlySkippedEmptyDirs
import com.doraemon.windsend.transfer.summary

internal enum class ShortcutStatus { SUCCESS, FAILURE, NOTICE, EMPTY }

internal sealed class ShortcutResult(val status: ShortcutStatus) {
    data object Pushed : ShortcutResult(ShortcutStatus.SUCCESS)
    data object EmptyLocal : ShortcutResult(ShortcutStatus.EMPTY)
    data class Error(val cause: Exception) : ShortcutResult(ShortcutStatus.FAILURE)
    data class Received(val receipt: ClipboardReceipt) : ShortcutResult(
        when (receipt) {
            ClipboardReceipt.Empty -> ShortcutStatus.EMPTY
            is ClipboardReceipt.Received -> if (receipt.write == ClipboardWriteResult.WRITTEN) {
                ShortcutStatus.SUCCESS
            } else ShortcutStatus.NOTICE
            is ClipboardReceipt.Echo -> ShortcutStatus.NOTICE
        },
    )

    data class Files(val outcome: TransferOutcome.Success) : ShortcutResult(outcome.status())
    data class TransferFailed(val outcome: TransferOutcome.Failed) : ShortcutResult(ShortcutStatus.FAILURE)

    fun message(resources: Resources): String = when (this) {
        Pushed -> resources.getString(R.string.shortcut_pushed)
        EmptyLocal -> resources.getString(R.string.device_push_empty_clipboard)
        is Error -> UserErrorMessageMapper.formatThrowable(resources, cause)
        is Received -> resources.getString(receipt.messageId())
        is TransferFailed -> UserErrorMessageMapper.formatTransferFailure(resources, outcome)
        is Files -> when (val completed = outcome.completed) {
            is CompletedTransfer.Downloaded -> completed.summary(resources, outcome.deviceName)
            is CompletedTransfer.Uploaded -> completed.summary(resources, outcome.deviceName)
        }
    }
}

// A file already committed to storage must not be downloaded again to retry a clipboard write.
private fun TransferOutcome.Success.status(): ShortcutStatus {
    val download = completed as? CompletedTransfer.Downloaded ?: return ShortcutStatus.SUCCESS
    if (download.result.onlySkippedEmptyDirs) return ShortcutStatus.NOTICE
    return when (download.clipboard) {
        DownloadClipboardResult.FAILED, DownloadClipboardResult.NEWER_CLIP,
        DownloadClipboardResult.UNVERIFIED_CLIP -> ShortcutStatus.NOTICE
        else -> ShortcutStatus.SUCCESS
    }
}

// Desktop feedback should not display potentially sensitive clipboard text over the launcher.
private fun ClipboardReceipt.messageId(): Int = when (this) {
    ClipboardReceipt.Empty -> R.string.device_copy_empty
    is ClipboardReceipt.Echo -> R.string.shortcut_unchanged
    is ClipboardReceipt.Received -> {
        val image = clip is RemoteClip.File
        when (write) {
            ClipboardWriteResult.WRITTEN -> if (image) R.string.shortcut_saved_image else R.string.shortcut_copied
            ClipboardWriteResult.NEWER_CLIP ->
                if (image) R.string.received_image_newer_clip else R.string.received_text_newer_clip
            ClipboardWriteResult.UNVERIFIED_CLIP ->
                if (image) R.string.received_image_unverified_clip else R.string.received_text_unverified_clip
            ClipboardWriteResult.FAILED ->
                if (image) R.string.received_image_clipboard_failed else R.string.device_copy_text_clipboard_failed
        }
    }
}
