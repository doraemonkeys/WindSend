package com.doraemon.windsend.runtime

import android.content.res.Resources
import com.doraemon.windsend.R
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.UserErrorMessage
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.transfer.CompletedTransfer
import com.doraemon.windsend.transfer.DownloadClipboardResult
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.transfer.TransferOutcome
import com.doraemon.windsend.transfer.onlySkippedEmptyDirs
import com.doraemon.windsend.transfer.summary

internal enum class ClipboardStatus { SUCCESS, FAILURE, NOTICE, EMPTY }

internal sealed class ClipboardOutcome(val status: ClipboardStatus) {
    sealed class Immediate(status: ClipboardStatus) : ClipboardOutcome(status)
    data object Pushed : Immediate(ClipboardStatus.SUCCESS)
    data object EmptyLocal : Immediate(ClipboardStatus.EMPTY)
    data class Error(val direction: TransferDirection, val reason: UserErrorMessage) : Immediate(ClipboardStatus.FAILURE)
    data class Received(val receipt: ClipboardReceipt) : Immediate(
        when (receipt) {
            ClipboardReceipt.Empty -> ClipboardStatus.EMPTY
            is ClipboardReceipt.Delivery -> if (receipt.needsCopy) ClipboardStatus.NOTICE else ClipboardStatus.SUCCESS
            is ClipboardReceipt.Echo -> ClipboardStatus.NOTICE
        },
    )

    data class Files(val outcome: TransferOutcome.Success) : ClipboardOutcome(outcome.status())
    data class TransferFailed(val outcome: TransferOutcome.Failed) : ClipboardOutcome(ClipboardStatus.FAILURE)

    fun message(resources: Resources): String = when (this) {
        Pushed -> resources.getString(R.string.shortcut_pushed)
        EmptyLocal -> resources.getString(R.string.device_push_empty_clipboard)
        is Error -> reason.resolve(resources)
        is Received -> resources.getString(receipt.messageId())
        is TransferFailed -> UserErrorMessageMapper.formatTransferFailure(resources, outcome)
        is Files -> when (val completed = outcome.completed) {
            is CompletedTransfer.Downloaded -> completed.summary(resources, outcome.deviceName)
            is CompletedTransfer.Uploaded -> completed.summary(resources, outcome.deviceName)
        }
    }
}

// A file already committed to storage must not be downloaded again to retry a clipboard write.
private fun TransferOutcome.Success.status(): ClipboardStatus {
    val download = completed as? CompletedTransfer.Downloaded ?: return ClipboardStatus.SUCCESS
    if (download.result.onlySkippedEmptyDirs) return ClipboardStatus.NOTICE
    return when (download.clipboard) {
        DownloadClipboardResult.FAILED, DownloadClipboardResult.NEWER_CLIP,
        DownloadClipboardResult.UNVERIFIED_CLIP -> ClipboardStatus.NOTICE
        else -> ClipboardStatus.SUCCESS
    }
}

// Desktop feedback should not display potentially sensitive clipboard text over the launcher.
private fun ClipboardReceipt.messageId(): Int = when (this) {
    ClipboardReceipt.Empty -> R.string.device_copy_empty
    is ClipboardReceipt.Echo -> R.string.shortcut_unchanged
    is ClipboardReceipt.TextReference -> write.messageId(image = false)
    is ClipboardReceipt.Received -> write.messageId(clip is RemoteClip.File)
}

internal fun ClipboardWriteResult.messageId(image: Boolean): Int = when (this) {
    ClipboardWriteResult.WRITTEN -> if (image) R.string.shortcut_saved_image else R.string.shortcut_copied
    ClipboardWriteResult.NEWER_CLIP ->
        if (image) R.string.received_image_newer_clip else R.string.received_text_newer_clip
    ClipboardWriteResult.UNVERIFIED_CLIP ->
        if (image) R.string.received_image_unverified_clip else R.string.received_text_unverified_clip
    ClipboardWriteResult.FAILED ->
        if (image) R.string.received_image_clipboard_failed else R.string.device_copy_text_clipboard_failed
}
