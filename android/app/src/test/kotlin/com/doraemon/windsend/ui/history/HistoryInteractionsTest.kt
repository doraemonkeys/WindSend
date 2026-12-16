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
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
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
    fun openingNotificationRetiresEveryMenuBeforeLookupAndAfterClosingDetail() = runTest {
        val anchors = listOf(
            HistoryMenuAnchor.Entry(first.id),
            HistoryMenuAnchor.Toolbar,
            HistoryMenuAnchor.DeviceFilter,
        )
        for (anchor in anchors) {
            history.openMenu(anchor)
            val old = requireNotNull(history.menuAt(anchor))
            assertSame(Browsing, rotate().current)

            val request = Lookup.Incoming("second")
            history.show(request)
            assertNull(history.menuAt(anchor))
            history.selectMenuItem(old) { error("Old menu fired during lookup") }
            history.resolveIncoming(request) { second }
            assertSame(second, history.detail?.entry)
            assertFalse(history.dismiss(old))

            history.dismiss(requireNotNull(history.detail))
            assertSame(Browsing, history.current)
            assertNull(history.menuAt(anchor))
            history.selectMenuItem(old) { error("Old menu fired after returning to the list") }
        }
    }

    @Test
    fun menuSelectionBelongsToOneOpeningEvenWhenTheSameRowIsReopened() {
        val anchor = HistoryMenuAnchor.Entry(first.id)
        history.openMenu(anchor)
        val old = requireNotNull(history.menuAt(anchor))
        assertTrue(history.dismiss(old))
        history.openMenu(anchor)
        val reopened = requireNotNull(history.menuAt(anchor))

        assertFalse(history.dismiss(old))
        history.selectMenuItem(old) { error("Stale click") }
        val confirm = HistoryInteraction.Delete(first.id)
        history.selectMenuItem(reopened) { history.show(confirm) }
        history.selectMenuItem(reopened) { error("Duplicate click") }
        assertFalse(history.dismiss(reopened))
        assertSame(confirm, history.current)
    }

    @Test
    fun listRefreshKeepsTheMenuOnItsRowUntilAnotherSelection() = runTest {
        history.openMenu(HistoryMenuAnchor.Entry(first.id))
        val menu = requireNotNull(history.menuAt(HistoryMenuAnchor.Entry(first.id)))
        history.refreshDetail(null, listOf(second, first.copy(isPinned = true))) { error("No detail to load") }
        assertSame(menu, history.menuAt(HistoryMenuAnchor.Entry(first.id)))
        assertNull(history.menuAt(HistoryMenuAnchor.Entry(second.id)))

        history.openFromList(second)
        history.selectMenuItem(menu) { error("Old row action") }
        assertSame(second, history.detail?.entry)
    }

    @Test
    fun menuOpenedDuringLookupWinsAndConsumesItsSelectionOnce() = runTest {
        val request = Lookup.Incoming("first")
        history.show(request)
        history.resolveIncoming(request) {
            history.openMenu(HistoryMenuAnchor.DeviceFilter)
            first
        }

        val filter = requireNotNull(history.menuAt(HistoryMenuAnchor.DeviceFilter))
        var selections = 0
        repeat(2) { history.selectMenuItem(filter) { selections++ } }
        assertEquals(1, selections)
        assertSame(Browsing, history.current)
    }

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

        history.openFromList(first)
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
        history.openFromList(first)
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
    fun lateResultCannotConsumeAPendingLookupForTheSameOperation() = runTest {
        val original = Lookup.Incoming("first")
        val reopened = Lookup.Incoming(original.opId)
        history.show(original)
        history.resolveIncoming(original) {
            history.show(Lookup.Incoming("second"))
            history.show(reopened)
            first
        }

        assertSame(reopened, history.current)
        assertFalse(history.dismiss(original))
    }

    @Test
    fun lateResultCannotRollBackTheReopenedDetailForTheSameOperation() = runTest {
        val original = Lookup.Incoming("first")
        val delayed = CompletableDeferred<TransferHistoryEntry>()
        history.show(original)
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            history.resolveIncoming(original) { delayed.await() }
        }

        val other = Lookup.Incoming("second")
        history.show(other)
        history.resolveIncoming(other) { second }
        assertSame(second, history.detail?.entry)

        val reopened = Lookup.Incoming(original.opId)
        history.show(reopened)
        val pinned = first.copy(isPinned = true, pinOrder = 1.0)
        history.resolveIncoming(reopened) { pinned }
        val sheet = requireNotNull(history.detail)

        delayed.complete(first)
        job.join()
        assertSame(sheet, history.current)
        assertSame(pinned, sheet.entry)
    }

    @Test
    fun manualSelectionSupersedesSuccessMissingAndFailedLookupsWithoutFeedback() = runTest {
        for (result in listOf(Result.success(first), Result.success(null), Result.failure(IllegalStateException()))) {
            val pending = Lookup.Incoming("first")
            history.show(pending)
            history.resolveIncoming(pending) {
                history.openFromList(second)
                result.getOrThrow()
            }
            assertSame(second, history.detail?.entry)
        }
    }

    @Test
    fun missingNotificationNeverFallsBackToAnEarlierDetail() = runTest {
        history.openFromList(first)
        val pending = Lookup.Incoming("removed")
        history.show(pending)
        var missing = false
        history.resolve(pending, { null }, { error("Wrong lookup") }, { missing = true }, { throw it })
        assertTrue(missing)
        assertSame(Browsing, history.current)
    }

    @Test
    fun openingFromListDuringReloadGetsNewPinStateWithoutAnotherRead() = runTest {
        val row = first.copy(inlineText = null)
        val page = CompletableDeferred<List<TransferHistoryEntry>>()
        val reload = launch(start = CoroutineStart.UNDISPATCHED) {
            val atStart = history.detail
            history.refreshDetail(atStart, page.await()) { error("Already in page") }
        }

        history.openFromList(row)
        val sheet = requireNotNull(history.detail)
        val pinned = row.copy(isPinned = true, pinOrder = 3.0)
        page.complete(listOf(second, pinned))
        reload.join()

        assertSame(sheet, history.current)
        assertEquals(pinned, sheet.entry)
    }

    @Test
    fun switchedSelectionRechecksTheUnpinnedRowOutsideThePage() = runTest {
        history.openFromList(first)
        val atStart = history.detail
        history.openFromList(second.copy(isPinned = true, pinOrder = 1.0, inlineText = null))
        val sheet = requireNotNull(history.detail)

        history.refreshDetail(atStart, listOf(first)) { id ->
            assertEquals(second.id, id)
            second
        }

        assertSame(sheet, history.current)
        assertEquals(second, sheet.entry)
    }

    @Test
    fun confirmedDeletionClosesTheCurrentDetailAndItsPreview() = runTest {
        history.openFromList(first)
        val sheet = requireNotNull(history.detail)
        history.preview(image)

        history.refreshDetail(sheet, emptyList()) { id ->
            assertEquals(first.id, id)
            null
        }

        assertSame(Browsing, history.current)
    }

    @Test
    fun olderPageCannotRollBackANewLookupEvenForTheSameId() = runTest {
        history.openFromList(first)
        val atStart = history.detail
        val request = Lookup.Incoming("first")
        history.show(request)
        val newer = first.copy(isPinned = true, pinOrder = 1.0)
        history.resolveIncoming(request) { newer }

        history.refreshDetail(atStart, listOf(first)) { error("Already looked up") }
        history.refreshDetail(atStart, emptyList()) { error("Already looked up") }
        assertSame(newer, history.detail?.entry)
    }

    @Test
    fun subsequentPageUpdatesPinMetadataWithoutLosingTheInlineBody() = runTest {
        val request = Lookup.Incoming("first")
        history.show(request)
        history.resolveIncoming(request) { first }
        val sheet = requireNotNull(history.detail)
        val pinned = first.copy(isPinned = true, pinOrder = 2.0)

        history.refreshDetail(sheet, listOf(pinned.copy(inlineText = null))) { error("Already in page") }

        assertSame(sheet, history.current)
        assertEquals(pinned, sheet.entry)
    }

    @Test
    fun lateRefreshCannotReopenDismissedOrReplaceReselectedDetail() = runTest {
        history.openFromList(first)
        history.refreshDetail(requireNotNull(history.detail), emptyList()) {
            history.dismiss(history.current)
            first
        }
        assertSame(Browsing, history.current)

        history.openFromList(first)
        val updated = first.copy(isPinned = true)
        history.refreshDetail(requireNotNull(history.detail), emptyList()) {
            history.openFromList(updated)
            null
        }
        assertSame(updated, history.detail?.entry)

        history.refreshDetail(requireNotNull(history.detail), emptyList()) {
            history.openFromList(second)
            first
        }
        assertSame(second, history.detail?.entry)
    }

    @Test
    fun staleRefreshErrorsDoNotReportFailureForTheNewDetail() = runTest {
        history.openFromList(first)
        history.refreshDetail(requireNotNull(history.detail), emptyList()) {
            history.openFromList(second)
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
    fun rotationResumesOnlyTheReplacementNotificationAfterALateResult() = runTest {
        val original = Lookup.Incoming("first")
        val replacement = Lookup.Incoming("second")
        history.show(original)
        history.resolveIncoming(original) {
            history.show(replacement)
            first
        }
        assertSame(replacement, history.current)

        val pending = launch(start = CoroutineStart.UNDISPATCHED) {
            history.resolveIncoming(replacement) { awaitCancellation() }
        }
        assertTrue(pending.isActive)
        pending.cancelAndJoin()

        val resumed = rotate()
        resumed.resolveIncoming(resumed.current as Lookup.Incoming) { opId ->
            assertEquals(replacement.opId, opId)
            second
        }
        assertSame(second, resumed.detail?.entry)
    }

    @Test
    fun manualSelectionSupersedesRestoreResultsAndFeedback() = runTest {
        history.openFromList(first)
        for (result in listOf(Result.success(first), Result.success(null), Result.failure(IllegalStateException()))) {
            val restored = rotate()
            restored.resolve(
                request = restored.current as Lookup.Restore,
                incoming = { error("Already consumed") },
                byId = { id ->
                    assertEquals(first.id, id)
                    restored.openFromList(second)
                    result.getOrThrow()
                },
                onMissing = { error("Stale missing feedback") },
                onFailure = { throw it },
            )
            assertSame(second, restored.detail?.entry)
            assertEquals(second.id, (rotate(restored).current as Lookup.Restore).entryId)
        }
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
        textCharCount = 4,
    )
}
