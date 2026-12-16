package com.doraemon.windsend.ui.home

import com.doraemon.windsend.clipboard.ClipboardReceipt
import com.doraemon.windsend.clipboard.CopySource
import com.doraemon.windsend.feedback.ClipboardOrigin
import com.doraemon.windsend.feedback.CopyTarget
import com.doraemon.windsend.feedback.FileActions
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.ui.feedback.ActionFeedback
import com.doraemon.windsend.ui.feedback.FeedbackContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionFeedbackTest {
    private val image = RemoteClip.File("content://saved", "image/png", "pic", 1)

    @Test
    fun onlyFreeSpaceAboveTheFabCanHostFeedback() {
        fun fits(bottom: Int, lastVisible: Boolean = true) = hasFeedbackSpace(
            lastCardVisible = lastVisible,
            lastCardBottom = bottom,
            viewportEnd = 900,
            bottomPadding = 110,
            requiredHeight = 150,
        )

        assertTrue(fits(300))
        assertTrue(fits(640))
        assertFalse(fits(641))
        assertFalse(fits(900))
        assertFalse(fits(300, lastVisible = false))
    }

    @Test
    fun allUnwrittenReceiptsOfferLocalRecoveryWithoutAnotherRemoteExchange() {
        for (clip in listOf(RemoteClip.Text("remote"), image)) {
            for (write in ClipboardWriteResult.entries) {
                val recovery = FeedbackMessage.Clipboard(
                    ClipboardReceipt.Received(clip, write), "op", ClipboardOrigin.Copy("Desktop"),
                ).copyTarget
                val skipped = write != ClipboardWriteResult.WRITTEN
                assertEquals(if (skipped) CopyTarget("op", CopySource.ReceivedClip(clip)) else null, recovery)
                assertEquals(skipped, ActionFeedback(1, "result", copyTarget = recovery).hasVisibleActions(false))
            }
        }
    }

    @Test
    fun narrowFeedbackReservesSpaceForEveryAvailableAction() {
        val feedback = ActionFeedback(
            id = 1, message = "saved", isError = true, diagnosticOpId = "latest",
            copyTarget = CopyTarget("latest", CopySource.ReceivedClip(image)),
            content = FeedbackContent.Files(FileActions.forImage(image)),
        )
        assertEquals(4, feedback.actionCount(canOpenDiagnostics = true))
        assertEquals(3, feedback.actionCount(canOpenDiagnostics = false))
    }

    @Test
    fun clipboardFailureKeepsSavedFileActionsAndDiagnosticsRespectTheCurrentRoute() {
        val error = ActionFeedback(id = 1, message = "failed", isError = true)
        val saved = error.copy(content = FeedbackContent.Files(FileActions.forImage(image)))
        val failed = error.copy(diagnosticOpId = "failed-op")

        assertTrue(saved.hasVisibleActions(canOpenDiagnostics = false))
        assertEquals(2, saved.actionCount(canOpenDiagnostics = false))
        assertEquals(1, error.copy(content = FeedbackContent.History("op")).actionCount(false))
        assertEquals(1, error.copy(content = FeedbackContent.Text("text")).actionCount(false))
        assertTrue(failed.hasVisibleActions(canOpenDiagnostics = true))
        assertFalse(failed.hasVisibleActions(canOpenDiagnostics = false))
        assertFalse(error.hasVisibleActions(canOpenDiagnostics = true))
    }
}
