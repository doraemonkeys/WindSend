package com.doraemon.windsend.ui.diagnostics

import com.doraemon.windsend.diagnostics.DiagnosticEvent
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticStage
import org.junit.Assert.assertEquals
import org.junit.Test

class DiagnosticLogSourceTest {
    @Test
    fun selectsCurrentSessionWhenDeepLinkOpIdIsInMemoryAndDiskHistoryAfterProcessDeath() {
        val inMemory = listOf(
            DiagnosticEvent(
                tsEpochMs = 1_000L,
                level = DiagnosticLevel.ERROR,
                stage = DiagnosticStage.TRANSFER,
                event = "transfer.upload.failed",
                opId = "op-warm-1",
            ),
        )

        assertEquals(
            DiagnosticLogSource.CURRENT_SESSION,
            resolveInitialDiagnosticSource(initialQuery = "", currentSessionEvents = emptyList()),
        )
        assertEquals(
            DiagnosticLogSource.CURRENT_SESSION,
            resolveInitialDiagnosticSource(initialQuery = "op-warm-1", currentSessionEvents = inMemory),
        )
        assertEquals(
            DiagnosticLogSource.DISK_HISTORY,
            resolveInitialDiagnosticSource(initialQuery = "op-before-death-9", currentSessionEvents = inMemory),
        )
    }
}
