package com.doraemon.windsend.feedback

import android.content.res.Resources
import androidx.annotation.StringRes
import com.doraemon.windsend.R
import com.doraemon.windsend.clipboard.ClipboardOutcome
import com.doraemon.windsend.clipboard.ClipboardReceipt
import com.doraemon.windsend.clipboard.clipboardPreview
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import com.doraemon.windsend.transfer.DownloadClipboardResult

// Returns the unlocked notification template + preview argument for any delivered receipt,
// including background receives where Android 10+ cannot verify clipboard focus (UNVERIFIED_CLIP);
// callers pair this with summaryWithoutPreview() as the lock-screen public version.
internal fun ClipboardOutcome.Immediate.notificationPreview(): Pair<Int, String>? {
    val reply = (this as? ClipboardOutcome.Reply)?.receipt as? ClipboardReceipt.Delivery ?: return null
    val (image, preview) = when (reply) {
        is ClipboardReceipt.Received -> when (val clip = reply.clip) {
            is RemoteClip.Text -> false to clip.value.clipboardPreview()
            is RemoteClip.File -> true to clip.displayName
        }
        is ClipboardReceipt.TextReference -> false to reply.preview
    }
    val arg = preview.takeIf { it.isNotBlank() } ?: return null
    val template = when (reply.write) {
        ClipboardWriteResult.WRITTEN ->
            if (image) R.string.device_copy_image_saved else R.string.device_copy_text_success
        ClipboardWriteResult.UNVERIFIED_CLIP ->
            if (image) R.string.notification_image_not_copied else R.string.notification_text_not_copied
        ClipboardWriteResult.NEWER_CLIP ->
            if (image) R.string.notification_image_newer_clip else R.string.notification_text_newer_clip
        ClipboardWriteResult.FAILED ->
            if (image) R.string.notification_image_copy_failed else R.string.notification_text_copy_failed
    }
    return template to arg
}

// Launcher and lock-screen surfaces can be visible outside the app. A receipt may
// select a label here, but its text, preview, and image name are never format arguments.
internal fun ClipboardOutcome.Immediate.summaryWithoutPreview(resources: Resources): String = when (this) {
    ClipboardOutcome.Pushed -> resources.getString(R.string.clipboard_pushed)
    ClipboardOutcome.EmptyLocal -> resources.getString(R.string.device_push_empty_clipboard)
    is ClipboardOutcome.Error -> UserErrorMessageMapper.describeFailure(reason).resolve(resources)
    is ClipboardOutcome.Reply -> resources.getString(receipt.summaryMessageId())
}

@StringRes
internal fun ClipboardReceipt.summaryMessageId(): Int = when (this) {
    ClipboardReceipt.Empty -> R.string.device_copy_empty
    is ClipboardReceipt.Echo -> R.string.clipboard_unchanged
    is ClipboardReceipt.Delivery -> {
        val image = this is ClipboardReceipt.Received && clip is RemoteClip.File
        when (write) {
            ClipboardWriteResult.WRITTEN -> if (image) R.string.clipboard_saved_image else R.string.clipboard_copied
            ClipboardWriteResult.NEWER_CLIP ->
                if (image) R.string.received_image_newer_clip else R.string.received_text_newer_clip
            ClipboardWriteResult.UNVERIFIED_CLIP ->
                if (image) R.string.received_image_unverified_clip else R.string.received_text_unverified_clip
            ClipboardWriteResult.FAILED ->
                if (image) R.string.received_image_clipboard_failed else R.string.device_copy_text_clipboard_failed
        }
    }
}

internal fun ClipboardOutcome.SavedCopy.copyMessage(resources: Resources): String =
    outcome.copyMessage(resources, source.item)

internal fun DownloadClipboardResult.copyMessage(resources: Resources, item: SavedDownloadItem): String =
    resources.getString(copyMessageId(item), item.displayName)

@StringRes
internal fun DownloadClipboardResult.copyMessageId(item: SavedDownloadItem): Int = when (this) {
    DownloadClipboardResult.TEXT -> R.string.history_copied_text
    DownloadClipboardResult.FILE -> if (item.mimeType.startsWith("image/", ignoreCase = true)) {
        R.string.history_copied_image
    } else {
        R.string.history_copied_file
    }
    DownloadClipboardResult.NEWER_CLIP -> R.string.history_kept_newer_clipboard
    DownloadClipboardResult.UNVERIFIED_CLIP -> R.string.download_copy_unverified
    DownloadClipboardResult.SOURCE_UNAVAILABLE -> R.string.download_copy_unavailable
    DownloadClipboardResult.CONTENT_READ_FAILED -> R.string.download_copy_read_failed
    DownloadClipboardResult.WRITE_FAILED -> R.string.sync_clipboard_write_failed
}
