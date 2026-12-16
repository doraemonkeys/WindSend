package com.doraemon.windsend.ui.history

import androidx.compose.runtime.saveable.SaverScope
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.history.HistoryContentType
import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.history.HistoryFileItem
import com.doraemon.windsend.history.TransferHistoryEntry
import com.doraemon.windsend.ui.history.HistoryInteraction.Browsing
import com.doraemon.windsend.ui.history.HistoryInteraction.Lookup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryInteractionsTest {
    private val diagnostics = DiagnosticRecorder()
    private val history = HistoryInteractions(diagnostics)
    private val first = entry(1)
    private val second = entry(2)
    private val image = HistoryFileItem(name = "sample.png")

    @Test
    fun notificationInvalidatesEveryPendingActionEvenBeforeLookupFinishes() = runTest {
        for (pending in listOf(
            HistoryInteraction.Delete(first.id),
            HistoryInteraction.Resend(first),
            HistoryInteraction.Cleanup(),
            HistoryInteraction.Clear(),
        )) {
            history.show(pending)
            val request = Lookup.Incoming("second")
            history.show(request)
            assertFalse(history.dismiss(pending))
            history.resolveIncoming(request) { second }
            assertFalse(history.dismiss(pending))
            assertSame(second, history.detail?.entry)
            assertTrue(history.dismiss(requireNotNull(history.detail)))
            assertSame(Browsing, history.current)
        }
    }

    @Test
    fun lateConfirmationCannotConsumeAnotherDialogForTheSameRecord() {
        val old = HistoryInteraction.Delete(first.id)
        val reopened = HistoryInteraction.Delete(first.id)
        history.show(old)
        history.show(reopened)
        assertFalse(history.dismiss(old))
        assertTrue(history.dismiss(reopened))
        assertFalse(history.dismiss(reopened))
    }

    @Test
    fun previewReturnsToItsSourceAndRefreshKeepsTheSameSheet() = runTest {
        history.preview(image)
        assertNull(history.detail)
        history.dismiss(history.current)
        assertSame(Browsing, history.current)

        history.openDetail(first)
        val sheet = requireNotNull(history.detail)
        history.preview(image)
        val preview = history.current
        assertFalse(history.dismiss(sheet))
        history.refreshDetail(sheet, listOf(first.copy(isPinned = true))) { error("Already in page") }
        assertSame(preview, history.current)
        assertTrue(history.dismiss(preview))
        assertSame(sheet, history.current)
        assertTrue(sheet.entry.isPinned)
    }

    @Test
    fun incomingResultReplacesPreviewAndItsParentTogether() = runTest {
        history.openDetail(first)
        val sheet = history.current
        history.preview(image)
        val preview = history.current
        val request = Lookup.Incoming("second")
        history.show(request)
        history.resolveIncoming(request) { second }
        assertFalse(history.dismiss(preview))
        assertFalse(history.dismiss(sheet))
        assertSame(second, history.detail?.entry)
        history.dismiss(history.current)
        assertSame(Browsing, history.current)
    }

    @Test
    fun newerNotificationWinsEvenIfTheFirstLookupReturnsLast() = runTest {
        val older = Lookup.Incoming("first")
        val newer = Lookup.Incoming("second")
        val delayed = CompletableDeferred<TransferHistoryEntry>()
        history.show(older)
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            history.resolveIncoming(older) { delayed.await() }
        }
        history.show(newer)
        history.resolveIncoming(newer) { opId ->
            assertEquals("second", opId)
            second
        }
        delayed.complete(first)
        job.join()
        assertSame(second, history.detail?.entry)
    }

    @Test
    fun manualSelectionSupersedesSuccessMissingAndFailedLookupsWithoutFeedback() = runTest {
        for (result in listOf(Result.success(first), Result.success(null), Result.failure(IllegalStateException()))) {
            val pending = Lookup.Incoming("first")
            history.show(pending)
            history.resolveIncoming(pending) {
                history.openDetail(second)
                result.getOrThrow()
            }
            assertSame(second, history.detail?.entry)
        }
    }

    @Test
    fun missingNotificationNeverFallsBackToAnEarlierDetail() = runTest {
        history.openDetail(first)
        val pending = Lookup.Incoming("removed")
        history.show(pending)
        var missing = false
        history.resolve(pending, { null }, { error("Wrong lookup") }, { missing = true }, { throw it })
        assertTrue(missing)
        assertSame(Browsing, history.current)
    }

    @Test
    fun lateRefreshCannotReopenDismissedOrReplaceReselectedDetail() = runTest {
        history.openDetail(first)
        history.refreshDetail(requireNotNull(history.detail), emptyList()) {
            history.dismiss(history.current)
            first
        }
        assertSame(Browsing, history.current)

        history.openDetail(first)
        val updated = first.copy(isPinned = true)
        history.refreshDetail(requireNotNull(history.detail), emptyList()) {
            history.openDetail(updated)
            null
        }
        assertSame(updated, history.detail?.entry)

        history.refreshDetail(requireNotNull(history.detail), emptyList()) {
            history.openDetail(second)
            first
        }
        assertSame(second, history.detail?.entry)
    }

    @Test
    fun staleRefreshErrorsDoNotReportFailureForTheNewDetail() = runTest {
        history.openDetail(first)
        history.refreshDetail(requireNotNull(history.detail), emptyList()) {
            history.openDetail(second)
            error("Previous record failed")
        }
        assertSame(second, history.detail?.entry)
    }

    @Test
    fun cancellationDuringRotationDoesNotConsumeTheRequestOrReportFailure() = runTest {
        val request = Lookup.Incoming("first")
        history.show(request)
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            history.resolveIncoming(request) { throw CancellationException("recreating") }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals("first", (rotate().current as Lookup.Incoming).opId)
    }

    @Test
    fun rotationResumesPendingNotificationAndRestoresResolvedDetailByIdOnly() = runTest {
        history.show(Lookup.Incoming("first"))
        val resumed = rotate()
        val pending = resumed.current as Lookup.Incoming
        assertEquals("first", pending.opId)
        resumed.resolveIncoming(pending) { first }
        val restored = rotate(resumed)
        val lookup = restored.current as Lookup.Restore
        restored.resolve(
            lookup, incoming = { error("Already consumed") },
            byId = { id ->
                assertEquals(first.id, id)
                first
            },
            onMissing = { error("Missing") }, onFailure = { throw it },
        )
        assertSame(first, restored.detail?.entry)
        restored.dismiss(restored.current)
        assertSame(Browsing, rotate(restored).current)
    }

    @Test
    fun rotationDoesNotRestorePendingConfirmationsOrResendTargets() {
        for (pending in listOf(
            HistoryInteraction.Delete(first.id),
            HistoryInteraction.Resend(first),
            HistoryInteraction.Cleanup(),
            HistoryInteraction.Clear(),
        )) {
            history.show(pending)
            assertSame(Browsing, rotate().current)
        }
    }

    private fun rotate(source: HistoryInteractions = history): HistoryInteractions {
        val saver = HistoryInteractions.saver(diagnostics)
        val saved = with(saver) { SaverScope { it is Long || it is String }.save(source) }
        return saved?.let(saver::restore) ?: HistoryInteractions(diagnostics)
    }

    private suspend fun HistoryInteractions.resolveIncoming(
        request: Lookup.Incoming,
        load: suspend (String) -> TransferHistoryEntry?,
    ) = resolve(
        request, incoming = load, byId = { error("Wrong lookup") },
        onMissing = { error("Unexpected missing feedback") }, onFailure = { throw it },
    )

    private fun entry(id: Long) = TransferHistoryEntry(
        id = id,
        createdAtEpochMs = id,
        direction = HistoryDirection.INCOMING,
        contentType = HistoryContentType.TEXT,
        peerDeviceId = "peer",
        peerDeviceName = "Desktop",
        dataSizeBytes = 4,
        isPinned = false,
        inlineText = "text",
    )
}
