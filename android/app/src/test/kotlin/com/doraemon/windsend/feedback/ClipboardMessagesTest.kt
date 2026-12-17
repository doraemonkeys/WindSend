package com.doraemon.windsend.feedback

import com.doraemon.windsend.R
import com.doraemon.windsend.clipboard.ClipboardOutcome
import com.doraemon.windsend.clipboard.ClipboardReceipt
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ClipboardMessagesTest {
    @Test
    fun externalSurfacesUseTheSameLabelForFullTextAndPreviewOnlyReceipts() {
        val labels = mapOf(
            ClipboardWriteResult.WRITTEN to R.string.clipboard_copied,
            ClipboardWriteResult.NEWER_CLIP to R.string.received_text_newer_clip,
            ClipboardWriteResult.UNVERIFIED_CLIP to R.string.received_text_unverified_clip,
            ClipboardWriteResult.FAILED to R.string.device_copy_text_clipboard_failed,
        )
        for (write in ClipboardWriteResult.entries) {
            val text = ClipboardReceipt.Received(RemoteClip.Text("private text"), write)
            val reference = ClipboardReceipt.TextReference(write, "private…")
            assertEquals(labels.getValue(write), text.summaryMessageId())
            assertEquals(text.summaryMessageId(), reference.summaryMessageId())
        }
        assertEquals(R.string.clipboard_unchanged, ClipboardReceipt.Echo("private text").summaryMessageId())
        assertEquals(R.string.device_copy_empty, ClipboardReceipt.Empty.summaryMessageId())
    }

    @Test
    fun savedImageLabelsDistinguishClipboardWritesWithoutAFileName() {
        val image = RemoteClip.File("content://saved/3", "image/png", "private.png", 10)
        val labels = mapOf(
            ClipboardWriteResult.WRITTEN to R.string.clipboard_saved_image,
            ClipboardWriteResult.NEWER_CLIP to R.string.received_image_newer_clip,
            ClipboardWriteResult.UNVERIFIED_CLIP to R.string.received_image_unverified_clip,
            ClipboardWriteResult.FAILED to R.string.received_image_clipboard_failed,
        )
        for (write in ClipboardWriteResult.entries) {
            assertEquals(labels.getValue(write), ClipboardReceipt.Received(image, write).summaryMessageId())
        }
    }

    @Test
    fun unlockedNotificationsIncludePreviewAndFileNameAcrossAllDeliveryResults() {
        val textTemplates = mapOf(
            ClipboardWriteResult.WRITTEN to R.string.device_copy_text_success,
            ClipboardWriteResult.UNVERIFIED_CLIP to R.string.notification_text_not_copied,
            ClipboardWriteResult.NEWER_CLIP to R.string.notification_text_newer_clip,
            ClipboardWriteResult.FAILED to R.string.notification_text_copy_failed,
        )
        val imageTemplates = mapOf(
            ClipboardWriteResult.WRITTEN to R.string.device_copy_image_saved,
            ClipboardWriteResult.UNVERIFIED_CLIP to R.string.notification_image_not_copied,
            ClipboardWriteResult.NEWER_CLIP to R.string.notification_image_newer_clip,
            ClipboardWriteResult.FAILED to R.string.notification_image_copy_failed,
        )
        for (write in ClipboardWriteResult.entries) {
            val text = ClipboardOutcome.Reply(ClipboardReceipt.Received(RemoteClip.Text("hello world"), write))
            assertEquals(textTemplates.getValue(write) to "hello world", text.notificationPreview())

            val ref = ClipboardOutcome.Reply(ClipboardReceipt.TextReference(write, "snippet…"))
            assertEquals(textTemplates.getValue(write) to "snippet…", ref.notificationPreview())

            val image = ClipboardOutcome.Reply(
                ClipboardReceipt.Received(RemoteClip.File("content://saved/3", "image/png", "photo.png", 10), write),
            )
            assertEquals(imageTemplates.getValue(write) to "photo.png", image.notificationPreview())
        }

        val blankText = ClipboardOutcome.Reply(ClipboardReceipt.Received(RemoteClip.Text("   \n  "), ClipboardWriteResult.WRITTEN))
        assertNull(blankText.notificationPreview())
        val blankRef = ClipboardOutcome.Reply(ClipboardReceipt.TextReference(ClipboardWriteResult.UNVERIFIED_CLIP, "   "))
        assertNull(blankRef.notificationPreview())
        val blankImage = ClipboardOutcome.Reply(
            ClipboardReceipt.Received(RemoteClip.File("content://saved/3", "image/png", " ", 10), ClipboardWriteResult.UNVERIFIED_CLIP),
        )
        assertNull(blankImage.notificationPreview())
        assertNull(ClipboardOutcome.Pushed.notificationPreview())
        assertNull(ClipboardOutcome.EmptyLocal.notificationPreview())
        assertNull(ClipboardOutcome.Reply(ClipboardReceipt.Empty).notificationPreview())
        assertNull(ClipboardOutcome.Reply(ClipboardReceipt.Echo("same")).notificationPreview())
    }
}
