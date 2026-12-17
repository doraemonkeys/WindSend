package com.doraemon.windsend.ui.history

import androidx.compose.runtime.saveable.SaverScope
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.history.HistoryContentType
import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.history.HistoryFileItem
import com.doraemon.windsend.history.TransferHistoryEntry
import com.doraemon.windsend.ui.history.HistoryEntrySource.Row
import com.doraemon.windsend.ui.history.HistoryInteraction.Browsing
import com.doraemon.windsend.ui.history.HistoryInteraction.Confirmation
import com.doraemon.windsend.ui.history.HistoryInteraction.Delete
import com.doraemon.windsend.ui.history.HistoryInteraction.Lookup
import com.doraemon.windsend.ui.history.HistoryInteraction.Resend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.completeWith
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
    private val confirmationFactories: List<(HistoryEntrySource) -> Confirmation> = listOf(::Delete, ::Resend)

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
        val confirm = Delete(Row(first))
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
            Delete(Row(first)),
            Resend(Row(first)),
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
    fun cancellingRowActionsStaysOnTheListWithoutOpeningADetail() {
        for (create in confirmationFactories) {
            val dialog = create(Row(first))
            history.show(dialog)
            assertNull(history.detail)
            assertTrue(history.dismiss(dialog))
            assertSame(Browsing, history.current)
            history.confirm(dialog) { error("Cancelled row action") }
        }
    }

    @Test
    fun cancellingDetailActionsKeepsTheSameSheetAndItsRefreshedEntry() = runTest {
        val lookup = Lookup.Incoming("first")
        history.show(lookup)
        history.resolveIncoming(lookup) { first }
        val sheet = requireNotNull(history.detail)
        for (create in confirmationFactories) {
            val dialog = create(sheet)
            history.show(dialog)
            assertSame(sheet, history.detail)
            assertFalse(history.dismiss(sheet))
            val updated = sheet.entry.copy(isPinned = !sheet.entry.isPinned)
            history.refreshDetail(sheet, listOf(updated.copy(inlineText = null))) { error("Already in page") }
            assertSame(dialog, history.current)
            assertTrue(history.dismiss(dialog))
            assertSame(sheet, history.current)
            assertEquals(updated, sheet.entry)
            history.confirm(dialog) { error("Late confirmation after cancellation") }
        }
    }

    @Test
    fun confirmationClosesTheSheetBeforeDispatchAndCommitsOnlyOnce() {
        fun verify(dialog: Confirmation) {
            history.show(dialog)
            var calls = 0
            repeat(2) {
                history.confirm(dialog) { entry ->
                    assertSame(Browsing, history.current)
                    assertSame(first, entry)
                    calls++
                }
            }
            assertEquals(1, calls)
            assertFalse(history.dismiss(dialog))
            assertNull(history.detail)
        }

        for (create in confirmationFactories) {
            verify(create(Row(first)))
            history.openFromList(first)
            verify(create(requireNotNull(history.detail)))
        }
    }

    @Test
    fun lateConfirmationCannotConsumeAnotherDialogForTheSameRecord() {
        history.openFromList(first)
        val sheet = requireNotNull(history.detail)
        for (create in confirmationFactories) {
            val old = create(sheet)
            history.show(old)
            assertTrue(history.dismiss(old))
            val reopened = create(sheet)
            history.show(reopened)
            assertFalse(history.dismiss(old))
            history.confirm(old) { error("Stale confirmation") }
            assertSame(reopened, history.current)
            assertTrue(history.dismiss(reopened))
            assertSame(sheet, history.current)
        }
    }

    @Test
    fun incomingRequestRetiresChildAndParentEvenWhenTheSameEntryReopens() = runTest {
        for (create in confirmationFactories) {
            history.openFromList(first)
            val old = requireNotNull(history.detail)
            val dialog = create(old)
            history.show(dialog)
            val request = Lookup.Incoming("first")
            history.show(request)
            assertFalse(history.dismiss(dialog))
            history.confirm(dialog) { error("Late confirmation during lookup") }
            history.resolveIncoming(request) { first }
            val reopened = requireNotNull(history.detail)
            history.show(create(old))
            assertFalse(history.dismiss(old))
            history.confirm(dialog) { error("Confirmation belongs to an older opening") }
            assertSame(reopened, history.current)
        }
    }

    @Test
    fun disappearanceRetiresConfirmationButLateRefreshCannotDismissAReplacement() = runTest {
        for (create in confirmationFactories) {
            history.openFromList(first)
            val sheet = requireNotNull(history.detail)
            val dialog = create(sheet)
            history.show(dialog)
            history.refreshDetail(sheet, emptyList()) { null }
            assertSame(Browsing, history.current)
            history.confirm(dialog) { error("Record no longer exists") }

            history.openFromList(first)
            val next = requireNotNull(history.detail)
            history.show(create(next))
            history.refreshDetail(next, emptyList()) {
                val incoming = Lookup.Incoming("second")
                history.show(incoming)
                history.resolveIncoming(incoming) { second }
                null
            }
            assertSame(second, history.detail?.entry)
        }
    }

    @Test
    fun suspendedRefreshAndOldCallbacksCannotConsumeANewConfirmationForTheSameEntry() = runTest {
        val pinned = first.copy(isPinned = true, pinOrder = 1.0)
        val outcomes = listOf(Result.success(first), Result.success(null), Result.failure(IllegalStateException()))
        for (create in confirmationFactories) {
            for (outcome in outcomes) {
                history.openFromList(first)
                val original = requireNotNull(history.detail)
                val stale = create(original)
                history.show(stale)
                val read = CompletableDeferred<TransferHistoryEntry?>()
                val refresh = launch(start = CoroutineStart.UNDISPATCHED) {
                    history.refreshDetail(original, emptyList()) { id ->
                        assertEquals(first.id, id)
                        read.await()
                    }
                }
                assertTrue(refresh.isActive)

                // A notification can reopen the same ID while an off-page read is still in flight.
                val request = Lookup.Incoming("first")
                history.show(request)
                history.resolveIncoming(request) { pinned }
                val replacement = create(requireNotNull(history.detail))
                history.show(replacement)
                read.completeWith(outcome)
                refresh.join()

                assertFalse(history.dismiss(stale))
                history.confirm(stale) { error("Old dialog committed against the new opening") }
                assertSame(replacement, history.current)
                assertSame(pinned, replacement.entry)
                var committed: TransferHistoryEntry? = null
                history.confirm(replacement) { committed = it }
                assertSame(pinned, committed)
                assertSame(Browsing, history.current)
            }
        }
    }

    @Test
    fun rotationUnderConfirmationRestoresOnlyTheReadOnlySheet() {
        history.openFromList(first)
        val sheet = requireNotNull(history.detail)
        for (create in confirmationFactories) {
            val dialog = create(sheet)
            history.show(dialog)
            val restored = rotate()
            assertEquals(first.id, (restored.current as Lookup.Restore).entryId)
            restored.confirm(dialog) { error("Recreation restored an armed action") }
            assertTrue(history.dismiss(dialog))
        }
    }

    @Test
    fun previewReturnsToItsSourceAndRefreshKeepsTheSameSheet() = runTest {
        history.preview(first, image)
        assertNull(history.detail)
        history.dismiss(history.current)
        assertSame(Browsing, history.current)

        history.openFromList(first)
        val sheet = requireNotNull(history.detail)
        history.preview(first, image)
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
        history.preview(first, image)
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
        history.preview(first, image)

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
            Delete(Row(first)),
            Resend(Row(first)),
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
