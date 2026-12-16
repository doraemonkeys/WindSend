package com.doraemon.windsend.feedback

import android.content.res.Resources
import androidx.annotation.StringRes
import com.doraemon.windsend.R
import com.doraemon.windsend.clipboard.ClipboardOutcome
import com.doraemon.windsend.clipboard.ClipboardReceipt
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.UserErrorMessageMapper

// Launcher and notification surfaces can be visible outside the app. A receipt may
// select a label here, but its text, preview, and image name are never format arguments.
internal fun ClipboardOutcome.Immediate.summaryWithoutPreview(resources: Resources): String = when (this) {
    ClipboardOutcome.Pushed -> resources.getString(R.string.clipboard_pushed)
    ClipboardOutcome.EmptyLocal -> resources.getString(R.string.device_push_empty_clipboard)
    is ClipboardOutcome.Error -> UserErrorMessageMapper.describeFailure(reason).resolve(resources)
    is ClipboardOutcome.Received -> resources.getString(receipt.summaryMessageId())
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
