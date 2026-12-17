package com.doraemon.windsend.feedback

import com.doraemon.windsend.clipboard.CopySource
import com.doraemon.windsend.clipboard.LocalCopy
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.history.IncomingRecord
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.RemoteClipboard
import com.doraemon.windsend.transfer.DownloadClipboard
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CopyRecoveryDiagnosticsTest {
    private val diagnostics = DiagnosticRecorder()
    private val write = CompletableDeferred<ClipboardWriteResult>()
    private val recovery = CopyRecovery(
        diagnostics,
        LocalCopy(
            RemoteClipboard { _, _ -> write.await() },
            DownloadClipboard { _, _ -> error("unexpected download") },
            diagnostics,
        ),
        { error("unexpected history read") },
    )

    private fun offer(record: IncomingRecord) = CopyOffer.Reply(
        ClipboardOrigin.Copy("private-peer"), "operation",
        CopySource.ReceivedClip(RemoteClip.Text("private-body"), record),
    )

    @Test
    fun unrelatedResultsAndRepeatedHistoryCallbacksAreSilent() {
        diagnostics.minLevel = DiagnosticLevel.DEBUG
        assertFalse(recovery.defer(null, CopyDeferral.REPLACED))
        recovery.onPresented("ordinary")
        recovery.onHistoryCopied("ordinary")
        recovery.discard(IncomingRecord("ordinary"))
        assertTrue(diagnostics.recentEvents().isEmpty())
    }

    @Test
    fun refreshAndDeletionReportOnlyTheAffectedOfferWithoutLeakingItsBody() {
        val replaced = IncomingRecord("operation")
        val current = IncomingRecord("operation")
        var listenerUnderLock = false
        diagnostics.addChangeListener { if (Thread.holdsLock(recovery)) listenerUnderLock = true }.use {
            recovery.defer(offer(replaced), CopyDeferral.BACKGROUND)
            diagnostics.minLevel = DiagnosticLevel.DEBUG
            recovery.defer(offer(current), CopyDeferral.BATCH)
            replaced.revokeByUser()
            recovery.discard(replaced)
            assertEquals(1, recovery.items.size)
            current.revokeByUser()
            recovery.discard(current)
            recovery.discard(current)
            assertFalse(recovery.defer(offer(current), CopyDeferral.LATE))
        }
        assertFalse(listenerUnderLock)
        val events = diagnostics.recentEvents()
        assertTrue(events.all { it.opId == "operation" })
        val deferred = events.filter { it.event == "clipboard.recovery.deferred" }
        assertEquals(listOf("added", "updated"), deferred.map { it.fields["change"] })
        assertEquals(listOf(DiagnosticLevel.INFO, DiagnosticLevel.DEBUG), deferred.map { it.level })
        assertTrue(deferred.all { it.fields["source"] == "local" && it.fields["pending"] == "1" })
        val revoked = events.single { it.event == "clipboard.recovery.revoked" }
        assertEquals(DiagnosticLevel.INFO, revoked.level)
        assertEquals("pending", revoked.fields["from"])
        assertEquals("history_deleted", revoked.fields["reason"])
        assertTrue(recovery.items.isEmpty())
        assertFalse(diagnostics.exportBundleText().contains("private-"))
    }

    @Test
    fun deletingDuringPublicationDoesNotMisreportAnActualWriteAsSkipped() = runTest {
        diagnostics.minLevel = DiagnosticLevel.DEBUG
        val record = IncomingRecord("operation")
        recovery.defer(offer(record), CopyDeferral.REPLACED)
        recovery.start(this, recovery.items.single(), fromReview = true, onStart = {}) {
            error("withdrawn feedback")
        }
        testScheduler.runCurrent()
        record.revokeByUser()
        recovery.discard(record)
        write.complete(ClipboardWriteResult.WRITTEN)
        testScheduler.runCurrent()
        val events = diagnostics.recentEvents()
        assertTrue(events.all { it.opId == "operation" })
        assertEquals("WRITTEN", events.single { it.event == "clipboard.recovery.publish" }.fields["outcome"])
        val ignored = events.single { it.event == "clipboard.recovery.ignored" }
        assertEquals("result", ignored.fields["phase"])
        assertEquals("history_deleted", ignored.fields["reason"])
        assertTrue(events.none { it.event == "clipboard.recovery.skipped" })
        assertTrue(recovery.items.isEmpty())
    }

    @Test
    fun clearPendingRemovesOnlySelectedOffersAndRecordsUserDismissal() {
        val first = offer(IncomingRecord("first"))
        val second = CopyOffer.Reply(
            ClipboardOrigin.Copy("private-peer"), "second",
            CopySource.ReceivedClip(RemoteClip.Text("private-body"), IncomingRecord("second")),
        )
        recovery.defer(first, CopyDeferral.BACKGROUND)
        val shown = recovery.items
        recovery.defer(second, CopyDeferral.BACKGROUND)
        assertEquals(listOf("second", "operation"), recovery.items.map { it.target.opId })

        recovery.clearPending(shown)
        recovery.clearPending(shown)
        assertEquals(listOf("second"), recovery.items.map { it.target.opId })
        val removed = diagnostics.recentEvents().single { it.event == "clipboard.recovery.removed" }
        assertEquals("operation", removed.opId)
        assertEquals("user_cleared", removed.fields["reason"])
    }
}
