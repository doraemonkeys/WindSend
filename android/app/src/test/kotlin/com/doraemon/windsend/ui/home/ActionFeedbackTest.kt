package com.doraemon.windsend.ui.home

import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.runtime.ClipboardReceipt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionFeedbackTest {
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
    fun onlySkippedWritesOfferLocalCopyWithoutAnotherRemoteExchange() {
        for (clip in listOf(RemoteClip.Text("remote"), RemoteClip.File("content://saved", "image/png", "pic", 1))) {
            for (write in ClipboardWriteResult.entries) {
                val recovery = ClipboardReceipt.Received(clip, write).recoveryTarget("op")
                val skipped = write == ClipboardWriteResult.NEWER_CLIP || write == ClipboardWriteResult.UNVERIFIED_CLIP
                assertEquals(if (skipped) FeedbackCopyTarget(clip, "op") else null, recovery)
                assertEquals(skipped, ActionFeedback(1, "result", copyTarget = recovery).hasVisibleActions(false))
            }
        }
    }

    @Test
    fun clipboardFailureKeepsSavedFileActionsAndDiagnosticsRespectTheCurrentRoute() {
        val error = ActionFeedback(id = 1, message = "failed", isError = true)
        val saved = error.copy(shareTarget = FeedbackShareTarget.Files(emptyList(), "image/png"))
        val failed = error.copy(diagnosticOpId = "failed-op")

        assertTrue(saved.hasVisibleActions(canOpenDiagnostics = false))
        assertTrue(failed.hasVisibleActions(canOpenDiagnostics = true))
        assertFalse(failed.hasVisibleActions(canOpenDiagnostics = false))
        assertFalse(error.hasVisibleActions(canOpenDiagnostics = true))
    }
}
