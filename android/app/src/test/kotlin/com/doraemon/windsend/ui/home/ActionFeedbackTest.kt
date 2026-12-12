package com.doraemon.windsend.ui.home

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
