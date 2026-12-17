package com.doraemon.windsend.ui.history

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.history.HistoryContentType
import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.history.HistoryTextContent
import com.doraemon.windsend.history.TransferHistoryEntry
import com.doraemon.windsend.platform.recordClipboardWriteFailure
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryClipboardTest {
    private val diagnostics = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.DEBUG)
    private val consumed = mutableListOf<String>()
    private val clipboard = HistoryClipboard(diagnostics, consumed::add)
    private val incoming = TransferHistoryEntry(
        id = 7, createdAtEpochMs = 1, direction = HistoryDirection.INCOMING,
        contentType = HistoryContentType.TEXT, peerDeviceId = "peer", peerDeviceName = "private peer",
        dataSizeBytes = 12, isPinned = false, diagnosticOpId = "swap",
    )
    private val full = HistoryTextContent.Complete("private body")

    @Test
    fun failedWriteKeepsOriginalTraceWithoutExportingProviderMessages() {
        assertFalse(clipboard.copyText(incoming, full) { text, opId ->
            val failure = IllegalStateException("Failed copying $text", SecurityException("private cause"))
            diagnostics.recordClipboardWriteFailure(opId, "text", text.length, failure)
            false
        })
        val events = diagnostics.recentEvents()
        assertEquals(2, events.size)
        assertTrue(events.all { it.opId == "swap" && it.level == DiagnosticLevel.WARN })
        val write = events.single { it.event == "clipboard.write.failed" }
        assertEquals("IllegalStateException", write.fields["errorType"])
        assertEquals("SecurityException", write.fields["causeType"])
        assertEquals(full.text.length.toString(), write.fields["charLength"])
        assertEquals("FAILED", events.single { it.event == "clipboard.history.copy" }.fields["outcome"])
        assertTrue(consumed.isEmpty())
        assertFalse(events.toString().contains("private"))
        assertFalse(diagnostics.exportBundleText().contains("private"))
    }

    @Test
    fun sameSwapIdDoesNotAuthorizeConsumingTheOtherDirectionOrAPartialCopy() {
        val sent = incoming.copy(id = 6, direction = HistoryDirection.OUTGOING)
        val write = { _: String, opId: String ->
            assertEquals("swap", opId)
            true
        }
        assertTrue(clipboard.copyText(sent, full, write))
        assertTrue(clipboard.copyText(incoming, HistoryTextContent.Partial("private"), write))
        assertTrue(consumed.isEmpty())
        assertTrue(clipboard.copyText(incoming, full, write))
        assertEquals(listOf("swap"), consumed)
        assertFalse(diagnostics.exportBundleText().contains("private"))
    }

    @Test
    fun imagePublicationInheritsOnlyItsOwnTraceAndConsumesOnlyAWholeReceivedImage() = runTest {
        val image = incoming.copy(contentType = HistoryContentType.IMAGE)
        withContext(DiagnosticOperationContext("caller")) {
            suspend fun copy(entry: TransferHistoryEntry, outcome: HistoryCopyResult) {
                assertEquals(outcome, clipboard.copyImage(entry) {
                    assertEquals("swap", currentDiagnosticOpId())
                    outcome
                })
                assertEquals("caller", currentDiagnosticOpId())
            }
            copy(image, HistoryCopyResult.SOURCE_UNAVAILABLE)
            copy(image, HistoryCopyResult.FAILED)
            copy(image.copy(contentType = HistoryContentType.BATCH), HistoryCopyResult.WRITTEN)
            copy(image.copy(direction = HistoryDirection.OUTGOING), HistoryCopyResult.WRITTEN)
            assertTrue(consumed.isEmpty())
            copy(image, HistoryCopyResult.WRITTEN)
        }
        assertEquals(listOf("swap"), consumed)
        assertTrue(diagnostics.recentEvents().all { it.opId == "swap" })
    }

    @Test
    fun missingIdsGetLocalTracesWithoutInventingRecoveryOwnership() = runTest {
        val ids = mutableSetOf<String>()
        clipboard.copyText(incoming.copy(diagnosticOpId = null), full) { _, opId -> ids.add(opId) }
        clipboard.copyImage(incoming.copy(contentType = HistoryContentType.IMAGE, diagnosticOpId = " ")) {
            ids.add(checkNotNull(currentDiagnosticOpId()))
            HistoryCopyResult.WRITTEN
        }
        assertEquals(2, ids.size)
        assertTrue(ids.all(String::isNotBlank))
        assertEquals(ids, diagnostics.recentEvents().map { it.opId }.toSet())
        assertTrue(consumed.isEmpty())
    }
}
