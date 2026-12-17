package com.doraemon.windsend.ui.home

import com.doraemon.windsend.clipboard.ClipboardOutcome
import com.doraemon.windsend.clipboard.ClipboardReceipt
import com.doraemon.windsend.clipboard.CopySource
import com.doraemon.windsend.clipboard.LocalCopy
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.feedback.AppCompletion
import com.doraemon.windsend.feedback.CompletionRouter
import com.doraemon.windsend.feedback.CopyDeferral
import com.doraemon.windsend.feedback.CopyRecovery
import com.doraemon.windsend.feedback.CopyTarget
import com.doraemon.windsend.feedback.FileOpenTarget
import com.doraemon.windsend.feedback.FileShareTarget
import com.doraemon.windsend.feedback.NotificationPostResult
import com.doraemon.windsend.feedback.copyOffer
import com.doraemon.windsend.history.HistoryTextContent
import com.doraemon.windsend.history.IncomingRecord
import com.doraemon.windsend.io.SaveDirectoryConfig
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.OperationFailure
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.RemoteClipboard
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transfer.DownloadResult
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import com.doraemon.windsend.transfer.CompletedTransfer
import com.doraemon.windsend.transfer.DownloadClipboard
import com.doraemon.windsend.transfer.DownloadClipboardResult
import com.doraemon.windsend.transfer.DownloadPublication
import com.doraemon.windsend.transfer.TransferCompletionEvent
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.transfer.TransferId
import com.doraemon.windsend.transfer.TransferOutcome
import com.doraemon.windsend.ui.feedback.ActionFeedback
import com.doraemon.windsend.ui.feedback.FeedbackContent
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedbackSessionTest {
    private val peer = DeviceProfile("id", "Desktop", "127.0.0.1", secretKeyHex = "key", trustedCertificatePem = "cert")
    private val diagnostics = DiagnosticRecorder()
    private var now = 100L

    private fun session(
        clipboard: RemoteClipboard = RemoteClipboard { _, _ -> error("unexpected publish") },
        downloads: DownloadClipboard = DownloadClipboard { _, _ -> error("unexpected file publish") },
        readIncomingText: suspend (String) -> HistoryTextContent = { error("unexpected history read") },
    ) = FeedbackSession(
        diagnostics,
        CopyRecovery(diagnostics, LocalCopy(clipboard, downloads, diagnostics), readIncomingText) { now },
        Dispatchers.Unconfined,
    )

    private fun FeedbackSession.showClipboardCompletion(completion: AppCompletion.Clipboard) {
        showCompletions(listOf(completion), SaveDirectoryConfig())
    }

    @Test
    fun batchOffersUnseenCopiesForReviewWithoutPostingIntermediateBars() {
        val results = session()
        val archived = ClipboardOutcome.Reply(ClipboardReceipt.TextReference(ClipboardWriteResult.NEWER_CLIP, "preview"))
        val batch = listOf(
            AppCompletion.Clipboard("a", peer.name, archived),
            AppCompletion.Clipboard(
                "b", "Office", ClipboardOutcome.Error(
                    TransferDirection.DOWNLOAD, OperationFailure.from(IOException("offline")),
                ),
            ),
            AppCompletion.Clipboard("c", peer.name, archived),
            AppCompletion.Clipboard("d", peer.name, ClipboardOutcome.Pushed),
        )
        results.showCompletions(batch, SaveDirectoryConfig())
        assertEquals(FeedbackMessage.Pushed(peer.name), results.feedback?.message)
        assertEquals(3, results.feedback?.earlier?.count)
        val review = checkNotNull(results.review)
        val failed = review.failures.single() as FailedCompletion.Clipboard
        assertEquals("Office", failed.peer)
        assertEquals(TransferDirection.DOWNLOAD, failed.direction)
        assertEquals("b", failed.diagnosticOpId)
        assertEquals(OperationFailure.Classified(DiagnosticErrorKind.IO_SOURCE), failed.error.reason)
        assertEquals(listOf("c", "a"), review.copies.map { it.target.opId })
        assertEquals(1L, results.feedback?.id)
        results.dismiss(results.feedback)
        assertNull(results.feedback)
        assertEquals(listOf("c", "a"), results.interruptedCopies.map { it.target.opId })
        results.close()
    }

    private fun file(id: String, outcome: TransferOutcome) =
        AppCompletion.Files(TransferCompletionEvent(TransferId(id), outcome))

    private val saved = SavedDownloadItem(
        "note.txt", "note.txt", 42L, DownloadTargetBucket.FILES, "content://saved/note", "text/plain",
    )
    private val download = DownloadResult(
        fileCount = 1, createdDirectoryCount = 0, totalBytes = saved.sizeBytes, elapsedMs = 1,
        averageBytesPerSecond = 1, peakConnections = 1, reusedSessions = 0,
        connectionMode = ConnectionMode.DIRECT, savedItems = listOf(saved),
    )

    private fun downloaded(
        write: DownloadPublication,
        opId: String? = "download",
        result: DownloadResult = download,
        history: IncomingRecord? = null,
    ) = TransferOutcome.Success(
        peer.id, peer.name, TransferDirection.DOWNLOAD, CompletedTransfer.Downloaded(result, write, history), opId,
    )

    private fun FeedbackSession.savedCopyOutcome() = (feedback?.message as FeedbackMessage.SavedCopy).receipt.outcome

    private fun FeedbackSession.fileFeedback(): ActionFeedback {
        val mapped = when (val message = feedback?.message) {
            is FeedbackMessage.Transfer -> HomeFeedbackMapper.fromTransfer(message, "transfer")
            is FeedbackMessage.SavedCopy -> HomeFeedbackMapper.fromSavedCopy(message, "copy")
            else -> error("Missing file feedback")
        }
        val actions = (mapped.content as FeedbackContent.Files).actions
        assertEquals(FileOpenTarget.SingleFile(saved.locationUri, saved.mimeType), actions.open)
        assertEquals(FileShareTarget(listOf(saved.locationUri), saved.mimeType), actions.share)
        return mapped
    }

    @Test
    fun backgroundCopyStaysAvailableAfterNotificationAndActionOrTimeoutClearsForegroundBar() {
        verifyBackgroundCopy(FeedbackSession::expire)
        verifyBackgroundCopy(FeedbackSession::onActionLaunched)
    }

    private fun verifyBackgroundCopy(leaveFeedback: FeedbackSession.(FeedbackEntry?) -> Unit) {
        for (status in NotificationPostResult.entries) {
            val published = mutableListOf<SavedDownloadItem>()
            val recovery = CopyRecovery(
                diagnostics, LocalCopy(
                    RemoteClipboard { _, _ -> error("unexpected clip") },
                    DownloadClipboard { item, _ -> published += item; DownloadClipboardResult.FILE },
                    diagnostics,
                ), { error("unexpected history read") },
            )
            val router = CompletionRouter(
                { false }, { status }, diagnostics,
                onBackgroundCopy = { recovery.defer(it.copyOffer(), CopyDeferral.BACKGROUND) },
            )
            router.route(file("id", downloaded(DownloadClipboardResult.NEWER_CLIP)))
            val results = FeedbackSession(diagnostics, recovery, Dispatchers.Unconfined)
            val batch = router.drain()
            assertEquals(status == NotificationPostResult.POSTED, batch.isEmpty())
            results.showCompletions(batch, SaveDirectoryConfig())
            if (status == NotificationPostResult.POSTED) {
                assertNull(results.feedback)
                results.close()
                val next = FeedbackSession(diagnostics, recovery, Dispatchers.Unconfined)
                assertNull(next.feedback)
                assertTrue(published.isEmpty())
                val choice = next.interruptedCopies.single()
                repeat(2) { next.copyInterrupted(choice) }
                assertEquals(listOf(saved), published)
                assertTrue(next.interruptedCopies.isEmpty())
                next.close()
            } else {
                assertTrue(results.interruptedCopies.isEmpty())
                results.leaveFeedback(checkNotNull(results.feedback))
                assertNull(results.feedback)
                assertTrue(results.interruptedCopies.isEmpty())
                results.close()
            }
        }
    }

    @Test
    fun notificationFallbackReplacementKeepsOfferWhileTimeoutDismissesCleanly() {
        val local = LocalCopy(
            RemoteClipboard { _, _ -> error("unexpected clip") },
            DownloadClipboard { _, _ -> DownloadClipboardResult.FILE },
            diagnostics,
        )
        val recovery = CopyRecovery(diagnostics, local, { error("unexpected history read") })
        val results = FeedbackSession(diagnostics, recovery, Dispatchers.Unconfined)
        val router = CompletionRouter(
            { false }, { NotificationPostResult.NOTIFICATIONS_DISABLED }, diagnostics,
            onBackgroundCopy = { recovery.defer(it.copyOffer(), CopyDeferral.BACKGROUND) },
        )
        val id = "transfer-without-parent"
        router.route(file(id, downloaded(DownloadClipboardResult.NEWER_CLIP, opId = " ")))
        results.showCompletions(router.drain(), SaveDirectoryConfig())
        results.postFeedback(ActionFeedback(0L, "next"))
        val before = diagnostics.recentEvents()
        assertTrue(before.all { it.opId == id })
        assertEquals(
            listOf(
                "clipboard.recovery.deferred" to "background",
                "completion.routed" to "notifications_disabled",
                "clipboard.recovery.removed" to "current",
                "clipboard.recovery.deferred" to "replaced",
            ),
            before.map { it.event to it.fields["reason"] },
        )
        val choice = results.interruptedCopies.single()
        repeat(2) { results.copyInterrupted(choice) }
        val copy = diagnostics.recentEvents().drop(before.size)
        assertEquals(listOf("clipboard.recovery.started", "clipboard.recovery.publish"), copy.map { it.event })
        assertTrue(copy.all { it.opId == id })
        assertEquals("review", copy.first().fields["entry"])
        assertEquals("FILE", copy.last().fields["outcome"])
        val log = diagnostics.exportBundleText()
        assertTrue(listOf("note.txt", "content://saved/note", peer.name).none { it in log })
        results.close()
    }

    @Test
    fun historySharesTheHomeClaimButOnlySuccessConsumesTheOffer() = runBlocking {
        val localCopy = LocalCopy(
            RemoteClipboard { _, _ -> error("unexpected clip") },
            DownloadClipboard { _, _ -> error("duplicate home write") },
            diagnostics,
        )
        val recovery = CopyRecovery(diagnostics, localCopy, { error("unexpected lookup") }) { now }
        val results = FeedbackSession(diagnostics, recovery, Dispatchers.Unconfined)
        val completion = file("id", downloaded(DownloadClipboardResult.NEWER_CLIP))
        recovery.defer(completion.copyOffer(), CopyDeferral.BACKGROUND)
        val choice = results.interruptedCopies.single()
        val id = choice.target.opId
        val failed = recovery.withCopyClaim(id) { at ->
            assertEquals(now, at)
            assertEquals(id, currentDiagnosticOpId())
            assertNull(recovery.withCopyClaim(id) { error("duplicate history write") })
            results.copyInterrupted(choice)
            DownloadClipboardResult.WRITE_FAILED
        }
        assertEquals(DownloadClipboardResult.WRITE_FAILED, failed)
        assertSame(choice, results.interruptedCopies.single())
        assertTrue(diagnostics.recentEvents().none { it.event == "clipboard.recovery.removed" })
        val written = recovery.withCopyClaim(id) { DownloadClipboardResult.FILE }
        assertEquals(DownloadClipboardResult.FILE, written)
        results.onHistoryCopied(id)
        assertTrue(results.interruptedCopies.isEmpty())
        assertEquals(DownloadClipboardResult.FILE, recovery.withCopyClaim(id) { DownloadClipboardResult.FILE })
        results.onHistoryCopied(id)
        val removed = diagnostics.recentEvents().single { it.event == "clipboard.recovery.removed" }
        assertEquals(id, removed.opId)
        assertEquals("history_copy", removed.fields["reason"])
        results.close()
    }

    @Test
    fun lateLaunchCannotRestoreAnAlreadyCopiedDownloadOrCloseItsUpdatedBar() {
        val results = session(downloads = DownloadClipboard { _, _ -> DownloadClipboardResult.FILE })
        results.showCompletions(listOf(file("id", downloaded(DownloadClipboardResult.WRITE_FAILED))), SaveDirectoryConfig())
        val original = checkNotNull(results.feedback)
        results.copyReceived(checkNotNull(results.fileFeedback().copyTarget))
        val copied = checkNotNull(results.feedback)
        results.onActionLaunched(original)
        assertSame(copied, results.feedback)
        results.onActionLaunched(copied)
        assertNull(results.feedback)
        assertTrue(results.interruptedCopies.isEmpty())
        results.close()
    }

    @Test
    fun deletedRowsCannotReappearFromDelayedBatchesOrInFlightReads() {
        val read = CompletableDeferred<HistoryTextContent>()
        var writes = 0
        val results = session(
            clipboard = RemoteClipboard { _, _ -> writes++; ClipboardWriteResult.WRITTEN },
            readIncomingText = { read.await() },
        )
        val record = IncomingRecord("delayed")
        val receipt = ClipboardReceipt.TextReference(ClipboardWriteResult.FAILED, "large", record)
        val completion = AppCompletion.Clipboard("delayed", "PC", ClipboardOutcome.Reply(receipt))
        results.showClipboardCompletion(completion)
        results.postFeedback(ActionFeedback(0L, "interrupted"))
        results.dismiss(results.feedback)
        val selected = results.interruptedCopies.single()
        results.copyInterrupted(selected)
        record.revokeByUser()
        read.complete(HistoryTextContent.Complete("stale"))
        assertNull(results.feedback)
        results.showCompletions(
            listOf(completion, AppCompletion.Clipboard("latest", "peer", ClipboardOutcome.Pushed)), SaveDirectoryConfig(),
        )
        results.copyInterrupted(selected)
        assertTrue(results.interruptedCopies.isEmpty())
        assertEquals(0, writes)
        assertEquals(FeedbackMessage.Pushed("peer"), results.feedback?.message)
        results.close()
    }

    @Test
    fun deletedImmediateRepliesAreWithdrawnWithoutEvictingAnUnrelatedResult() {
        val results = session()
        val record = IncomingRecord("received")
        val reply = ClipboardReceipt.Received(RemoteClip.Text("local"), ClipboardWriteResult.FAILED, record)
        val message = AppCompletion.Clipboard("received", "PC", ClipboardOutcome.Reply(reply))
        val router = CompletionRouter({ true }, { error("unexpected notification") }, diagnostics)
        results.showClipboardCompletion(message)
        val button = checkNotNull((results.feedback?.message as FeedbackMessage.Clipboard).copyTarget)
        router.route(message)
        record.revokeByUser()
        router.discard(record)
        router.route(message)
        assertTrue(router.drain().isEmpty())
        assertNull(results.feedback)
        results.copyReceived(button)
        results.postFeedback(ActionFeedback(0L, "newer"))
        val latest = results.feedback
        results.showClipboardCompletion(message)
        assertSame(latest, results.feedback)
        assertTrue(results.interruptedCopies.isEmpty())
        results.close()
    }

    @Test
    fun revokingADownloadKeepsFileActionsAndBatchDiagnosticsAcrossRetries() {
        for (retry in listOf(false, true)) {
            var writes = 0
            val results = session(downloads = DownloadClipboard { _, _ ->
                writes++
                DownloadClipboardResult.WRITE_FAILED
            })
            val record = IncomingRecord("download")
            val transfer = downloaded(DownloadClipboardResult.NEWER_CLIP, history = record)
            results.showCompletions(
                listOf(file("earlier", uploadFailure), file("saved", transfer)), SaveDirectoryConfig(),
            )
            if (retry) results.copyReceived(checkNotNull(results.fileFeedback().copyTarget))
            val entry = checkNotNull(results.feedback)
            val stale = checkNotNull(results.fileFeedback().copyTarget)
            record.revokeByUser()

            assertSame(entry, results.feedback)
            assertNull(results.fileFeedback().copyTarget)
            assertEquals(2, results.fileFeedback().actionCount(false))
            assertEquals("upload", results.review?.failures?.single()?.diagnosticOpId)
            results.copyReceived(stale)
            assertEquals(if (retry) 1 else 0, writes)
            results.onActionLaunched(entry)
            assertNull(results.feedback)
            assertTrue(results.interruptedCopies.isEmpty())
            results.close()
        }
    }

    @Test
    fun deletionBetweenATapAndDispatchCannotPublishTheSavedFile() {
        diagnostics.minLevel = DiagnosticLevel.DEBUG
        var writes = 0
        val dispatcher = StandardTestDispatcher()
        val localCopy = LocalCopy(
            RemoteClipboard { _, _ -> error("unexpected clip") },
            DownloadClipboard { _, _ -> writes++; DownloadClipboardResult.FILE },
            diagnostics,
        )
        val recovery = CopyRecovery(diagnostics, localCopy, { error("unexpected lookup") })
        val results = FeedbackSession(diagnostics, recovery, dispatcher)
        val record = IncomingRecord("download")
        val transfer = downloaded(DownloadClipboardResult.NEWER_CLIP, history = record)
        results.showCompletions(listOf(file("saved", transfer)), SaveDirectoryConfig())
        results.copyReceived(checkNotNull(results.fileFeedback().copyTarget))
        record.revokeByUser()
        recovery.discard(record)
        dispatcher.scheduler.runCurrent()
        assertEquals(0, writes)
        val events = diagnostics.recentEvents()
        assertTrue(events.all { it.opId == "download" })
        assertEquals("in_flight", events.single { it.event == "clipboard.recovery.revoked" }.fields["from"])
        val ignored = events.single { it.event == "clipboard.recovery.ignored" }
        assertEquals("history_deleted", ignored.fields["reason"])
        assertEquals("before_write", ignored.fields["phase"])
        assertTrue(events.none { it.event == "clipboard.recovery.publish" })
        assertNull(results.fileFeedback().copyTarget)
        results.close()
    }

    @Test
    fun revokedFilesAndImagesRemainPassiveResultsWithoutDisplacingLiveCopyOffers() {
        val record = IncomingRecord("download")
        val image = IncomingRecord("image")
        val file = file("saved", downloaded(DownloadClipboardResult.WRITE_FAILED, history = record))
        val receipt = ClipboardReceipt.Received(
            RemoteClip.File("content://photo", "image/png", "photo.png", 12L), ClipboardWriteResult.FAILED, image,
        )
        val photo = AppCompletion.Clipboard("image", peer.name, ClipboardOutcome.Reply(receipt))
        val router = CompletionRouter({ true }, { error("unexpected notification") }, diagnostics, maxPendingEvents = 2)
        router.route(file)
        router.route(photo)
        record.revokeByUser()
        image.revokeByUser()
        router.discard(record)
        router.discard(image)
        val results = session()
        assertEquals(listOf(file, photo), router.drain())
        for (completion in listOf(file, photo)) {
            assertNull(completion.copyOffer())
            router.route(completion)
            results.showCompletions(router.drain(), SaveDirectoryConfig())
            val message = results.feedback?.message as FeedbackMessage.Receipt
            assertNull(message.copyTarget)
            results.expire(results.feedback)
            assertTrue(results.interruptedCopies.isEmpty())
        }
        val live = photo.copy(opId = "live", result = ClipboardOutcome.Reply(receipt.copy(history = null)))
        val latest = AppCompletion.Clipboard("latest", peer.name, ClipboardOutcome.Pushed)
        router.route(live)
        router.route(file)
        router.route(latest)
        assertEquals(listOf(live, latest), router.drain())
        results.close()
    }

    @Test
    fun revokingTheLatestTextKeepsOnlyTheBatchReviewUntilDismissal() {
        val results = session()
        val record = IncomingRecord("latest")
        val reply = ClipboardReceipt.Received(RemoteClip.Text("private"), ClipboardWriteResult.NEWER_CLIP, record)
        val batch = listOf(
            file("earlier", uploadFailure),
            file("saved", downloaded(DownloadClipboardResult.NEWER_CLIP)),
            AppCompletion.Clipboard("latest", peer.name, ClipboardOutcome.Reply(reply)),
        )
        results.showCompletions(batch, SaveDirectoryConfig())
        val entry = checkNotNull(results.feedback)
        record.revokeByUser()
        assertSame(entry, results.feedback)
        assertSame(FeedbackMessage.ReviewOnly, entry.message)
        assertEquals("upload", results.review?.failures?.single()?.diagnosticOpId)
        assertEquals("download", results.review?.copies?.single()?.target?.opId)
        results.expire(entry)
        assertNull(results.feedback)
        assertNull(results.review)
        assertEquals("download", results.interruptedCopies.single().target.opId)
        results.close()
    }

    @Test
    fun revokingPartialTextWithdrawsTheHistoryLinkAfterAnExplicitRead() {
        val results = session(readIncomingText = { HistoryTextContent.Partial("fragment") })
        val record = IncomingRecord("partial")
        val receipt = ClipboardReceipt.TextReference(ClipboardWriteResult.FAILED, "preview", record)
        results.showClipboardCompletion(AppCompletion.Clipboard("partial", peer.name, ClipboardOutcome.Reply(receipt)))
        results.copyReceived(checkNotNull((results.feedback?.message as FeedbackMessage.Clipboard).copyTarget))
        assertEquals(FeedbackMessage.PartialText("partial", record), results.feedback?.message)
        record.revokeByUser()
        assertNull(results.feedback)
        assertTrue(results.interruptedCopies.isEmpty())
        results.close()
    }

    @Test
    fun onlyUnwrittenStandaloneDownloadsAreProtectedInThePendingQueue() {
        val results = session()
        val unavailable = listOf(
            downloaded(DownloadPublication.NotApplicable, result = download.copy(createdDirectoryCount = 1)),
            downloaded(DownloadClipboardResult.TEXT),
            downloaded(DownloadClipboardResult.FILE),
            downloaded(DownloadClipboardResult.WRITE_FAILED, result = download.copy(fileCount = 2)),
            downloaded(DownloadClipboardResult.WRITE_FAILED, result = download.copy(savedItems = emptyList())),
        )
        for (outcome in unavailable) {
            val passive = file("passive", outcome)
            val pending = file("pending", downloaded(DownloadClipboardResult.NEWER_CLIP, "pending"))
            val latest = AppCompletion.Clipboard("latest", peer.name, ClipboardOutcome.Pushed)
            val router = CompletionRouter(
                { false }, { NotificationPostResult.NOTIFICATIONS_DISABLED }, diagnostics, maxPendingEvents = 2,
            )
            router.route(pending)
            router.route(passive)
            router.route(latest)
            assertEquals(listOf(pending, latest), router.drain())
            results.showCompletions(listOf(passive), SaveDirectoryConfig())
            assertNull((results.feedback?.message as FeedbackMessage.Transfer).copyTarget)
        }
        assertTrue(results.interruptedCopies.isEmpty())
        results.close()
    }

    @Test
    fun savedDownloadOffersLocalCopyBesideOpenAndShareUntilTheWriteSucceeds() {
        val writes = mutableListOf<Pair<SavedDownloadItem, Long>>()
        val results = session(downloads = DownloadClipboard { item, at ->
            assertEquals("download", currentDiagnosticOpId())
            writes += item to at
            when (writes.size) {
                1 -> DownloadClipboardResult.SOURCE_UNAVAILABLE
                2 -> DownloadClipboardResult.NEWER_CLIP
                else -> DownloadClipboardResult.TEXT
            }
        })
        results.showCompletions(
            listOf(file("transfer", downloaded(DownloadClipboardResult.UNVERIFIED_CLIP))), SaveDirectoryConfig(),
        )
        val first = results.fileFeedback()
        assertEquals(3, first.actionCount(false))
        assertTrue(writes.isEmpty())
        val stale = checkNotNull(first.copyTarget)
        assertEquals(saved, (stale.source as CopySource.SavedFile).item)
        val tap = ++now
        results.copyReceived(stale)
        val failed = results.fileFeedback()
        assertTrue(failed.isError)
        assertEquals(DownloadClipboardResult.SOURCE_UNAVAILABLE, results.savedCopyOutcome())
        results.copyReceived(stale)
        assertEquals(1, writes.size)
        val retry = ++now
        results.copyReceived(checkNotNull(failed.copyTarget))
        assertEquals(DownloadClipboardResult.NEWER_CLIP, results.savedCopyOutcome())
        val finalTap = ++now
        results.copyReceived(checkNotNull(results.fileFeedback().copyTarget))
        assertEquals(listOf(saved to tap, saved to retry, saved to finalTap), writes)
        assertEquals(DownloadClipboardResult.TEXT, results.savedCopyOutcome())
        assertNull(results.fileFeedback().copyTarget)
        assertEquals(2, results.fileFeedback().actionCount(false))
        assertTrue(results.interruptedCopies.isEmpty())
        results.close()
    }

    @Test
    fun batchedDownloadRequiresSelectionAndNeverDisplacesNewerFeedbackOnLateCompletion() {
        val result = CompletableDeferred<DownloadClipboardResult>()
        var calls = 0
        val results = session(downloads = DownloadClipboard { item, at ->
            assertSame(saved, item)
            assertEquals(now, at)
            calls++
            result.await()
        })
        val blocked = downloaded(DownloadClipboardResult.NEWER_CLIP)
        results.showCompletions(listOf(
            file("transfer", blocked),
            AppCompletion.Clipboard("latest", peer.name, ClipboardOutcome.Pushed),
        ), SaveDirectoryConfig())
        val review = checkNotNull(results.review)
        assertTrue(review.failures.isEmpty())
        val choice = review.copies.single()
        assertEquals("download", choice.target.opId)
        assertEquals(peer.name, choice.peer)
        assertEquals(0, calls)
        now++
        repeat(2) { results.copyInterrupted(choice) }
        results.postFeedback(ActionFeedback(0L, "newer"))
        val latest = results.feedback
        result.complete(DownloadClipboardResult.WRITE_FAILED)
        assertEquals(1, calls)
        assertSame(latest, results.feedback)
        val retained = results.interruptedCopies.single()
        assertEquals(saved, (retained.target.source as CopySource.SavedFile).item)
        results.onHistoryCopied("download")
        results.copyInterrupted(retained)
        assertEquals(1, calls)
        assertTrue(results.interruptedCopies.isEmpty())
        results.close()
    }

    @Test
    fun duplicateFileTapsAndDismissalDuringPublicationCannotReplayTheBar() {
        diagnostics.minLevel = DiagnosticLevel.DEBUG
        val write = CompletableDeferred<DownloadClipboardResult>()
        var calls = 0
        val results = session(downloads = DownloadClipboard { _, _ -> calls++; write.await() })
        val blocked = file("transfer", downloaded(DownloadClipboardResult.WRITE_FAILED, opId = null))
        results.showCompletions(listOf(blocked), SaveDirectoryConfig())
        val copy = checkNotNull(results.fileFeedback().copyTarget)
        assertEquals("transfer", copy.opId)
        repeat(2) { results.copyReceived(copy) }
        results.dismiss(results.feedback)
        write.complete(DownloadClipboardResult.FILE)
        assertEquals(1, calls)
        val ignored = diagnostics.recentEvents().single { it.event == "ui.feedback.copy_result_ignored" }
        assertEquals("transfer", ignored.opId)
        assertEquals("feedback_changed", ignored.fields["reason"])
        assertNull(results.feedback)
        assertTrue(results.interruptedCopies.isEmpty())
        results.showCompletions(listOf(blocked), SaveDirectoryConfig())
        results.postFeedback(ActionFeedback(0L, "next"))
        assertEquals("transfer", results.interruptedCopies.single().target.opId)
        results.close()
    }

    private val uploadFailure = TransferOutcome.Failed(
        "id", "Office", TransferDirection.UPLOAD, errorKind = DiagnosticErrorKind.TIMEOUT, diagnosticOpId = "upload",
    )

    private val clipboardError = ClipboardOutcome.Error(
        TransferDirection.UPLOAD, OperationFailure.from(IOException()),
    )

    @Test
    fun earlierFailuresKeepTheirOwnDiagnosticsAndTheLatestFileNeedsARealSavedItemToRecover() {
        val results = session()
        val missing = downloaded(DownloadClipboardResult.WRITE_FAILED, result = download.copy(savedItems = emptyList()))
        val batch = listOf(
            file("a", uploadFailure),
            AppCompletion.Clipboard("shortcut", "Desk", clipboardError),
            file("b", uploadFailure.copy(direction = TransferDirection.DOWNLOAD, diagnosticOpId = "download")),
            file("c", uploadFailure.copy(deviceName = null, diagnosticOpId = " ")),
            file("d", TransferOutcome.Cancelled("id", "Office", TransferDirection.DOWNLOAD)),
            file("e", missing),
        )
        val directories = SaveDirectoryConfig(fileTreeUri = "content://saved")
        results.showCompletions(batch, directories)
        val current = results.feedback?.message as FeedbackMessage.Transfer
        assertSame(missing, current.outcome)
        assertEquals(directories, current.directories)
        assertNull(current.copyTarget)
        val review = checkNotNull(results.review)
        assertTrue(review.copies.isEmpty())
        assertEquals(listOf("Office", "Desk", "Office", null), review.failures.map { it.peer })
        assertEquals(listOf("upload", "shortcut", "download", null), review.failures.map { it.diagnosticOpId })
        val failed = review.failures[2] as FailedCompletion.Files
        assertEquals(TransferDirection.DOWNLOAD, failed.direction)
        assertEquals(DiagnosticErrorKind.TIMEOUT, failed.outcome.errorKind)
        results.expire(results.feedback)
        assertNull(results.review)
        results.postFeedback(ActionFeedback(0L, "another result"))
        assertNull(results.review)
        assertEquals("shortcut", review.failures[1].diagnosticOpId)
        results.close()
    }

    @Test
    fun latestFailureKeepsItsOwnPeerAndIsNeverRepeatedInTheEarlierList() {
        val results = session()
        val latest = AppCompletion.Clipboard("new", "Home", clipboardError)
        results.showCompletions(listOf(file("old", uploadFailure), latest), SaveDirectoryConfig())
        val failure = results.feedback?.message as FailedCompletion.Clipboard
        assertEquals("Home", failure.peer)
        assertEquals(TransferDirection.UPLOAD, failure.direction)
        assertEquals("new", failure.diagnosticOpId)
        val selection = checkNotNull(results.review)
        results.showClipboardCompletion(latest)
        assertNull(results.review)
        assertEquals("upload", selection.failures.single().diagnosticOpId)
        results.close()
    }

    @Test
    fun failedClipboardWriteRemainsACopyChoiceAndDoesNotInflateFailureCounts() {
        val results = session()
        val received = ClipboardOutcome.Reply(
            ClipboardReceipt.Received(RemoteClip.Text("reply"), ClipboardWriteResult.FAILED),
        )
        val latest = AppCompletion.Clipboard("latest", "Laptop", received)
        results.showCompletions(
            listOf(
                AppCompletion.Clipboard("empty", "Desk", ClipboardOutcome.EmptyLocal),
                AppCompletion.Clipboard("earlier", "Office", received),
                file("transfer", uploadFailure),
                latest,
            ),
            SaveDirectoryConfig(),
        )
        val review = checkNotNull(results.review)
        assertEquals("upload", review.failures.single().diagnosticOpId)
        assertEquals("earlier", review.copies.single().target.opId)
        assertEquals("latest", (results.feedback?.message as FeedbackMessage.Clipboard).copyTarget?.opId)
        results.onHistoryCopied("earlier")
        assertTrue(checkNotNull(results.review).copies.isEmpty())
        assertEquals("upload", results.review?.failures?.single()?.diagnosticOpId)
        results.dismiss(results.feedback)
        assertNull(results.review)
        results.close()
    }

    @Test
    fun updatingCurrentDownloadPreservesTheBatchUntilItIsReplaced() {
        for (write in listOf(DownloadClipboardResult.FILE, DownloadClipboardResult.WRITE_FAILED)) {
            val results = session(downloads = DownloadClipboard { _, _ -> write })
            results.showCompletions(
                listOf(
                    file("a", uploadFailure),
                    file("b", downloaded(DownloadClipboardResult.WRITE_FAILED, "earlier")),
                    file("c", downloaded(DownloadClipboardResult.NEWER_CLIP)),
                ),
                SaveDirectoryConfig(),
            )
            val original = checkNotNull(results.feedback)
            results.copyReceived(checkNotNull(results.fileFeedback().copyTarget))
            results.expire(original)
            assertSame(original.earlier, results.feedback?.earlier)
            assertEquals("upload", results.review?.failures?.single()?.diagnosticOpId)
            assertEquals("earlier", results.review?.copies?.single()?.target?.opId)
            assertEquals(write == DownloadClipboardResult.WRITE_FAILED, results.fileFeedback().copyTarget != null)
            results.postFeedback(ActionFeedback(0L, "unrelated"))
            assertTrue(results.review?.failures.isNullOrEmpty())
            results.close()
        }
    }

    @Test
    fun selectingAnEarlierCopyKeepsBothEarlierAndLatestFailuresUntilTheBatchIsDismissed() {
        val results = session(downloads = DownloadClipboard { _, _ -> DownloadClipboardResult.FILE })
        results.showCompletions(
            listOf(
                file("a", uploadFailure),
                file("b", downloaded(DownloadClipboardResult.NEWER_CLIP)),
                AppCompletion.Clipboard("latest", "peer", clipboardError),
            ),
            SaveDirectoryConfig(),
        )
        results.copyInterrupted(checkNotNull(results.review).copies.single())
        assertEquals(listOf("upload", "latest"), results.review?.failures?.map { it.diagnosticOpId })
        assertTrue(results.interruptedCopies.isEmpty())
        assertNull(results.fileFeedback().copyTarget)
        results.dismiss(results.feedback)
        assertNull(results.review)
        results.close()
    }

    @Test
    fun menuCopyReportsSuccessAfterAnUnrelatedBarTimesOut() {
        val read = CompletableDeferred<HistoryTextContent>()
        val writes = mutableListOf<RemoteClip>()
        val results = session(
            readIncomingText = { read.await() },
            clipboard = RemoteClipboard { clip, _ -> writes += clip; ClipboardWriteResult.WRITTEN },
        )
        val reply = ClipboardOutcome.Reply(ClipboardReceipt.TextReference(ClipboardWriteResult.NEWER_CLIP, "preview"))
        results.showClipboardCompletion(AppCompletion.Clipboard("saved", peer.name, reply))
        results.postFeedback(ActionFeedback(0L, "interrupted"))
        results.postFeedback(ActionFeedback(0L, "unrelated"))
        val unrelated = checkNotNull(results.feedback)
        assertNull(results.review)

        results.copyInterrupted(results.interruptedCopies.single())
        results.expire(unrelated)
        assertNull(results.feedback)
        read.complete(HistoryTextContent.Complete("full text"))

        assertEquals(listOf(RemoteClip.Text("full text")), writes)
        val message = results.feedback?.message as? FeedbackMessage.Clipboard
        assertEquals("saved", message?.opId)
        assertNull(message?.copyTarget)
        assertTrue(results.interruptedCopies.isEmpty())
        results.close()
    }

    @Test
    fun selectedCopyReportsUnavailableTextWithoutReopeningItsDismissedBatch() {
        val read = CompletableDeferred<HistoryTextContent>()
        val results = session(readIncomingText = { read.await() })
        val reply = ClipboardOutcome.Reply(ClipboardReceipt.TextReference(ClipboardWriteResult.FAILED, "preview"))
        results.showCompletions(
            listOf(
                AppCompletion.Clipboard("saved", peer.name, reply),
                file("failed", uploadFailure),
                AppCompletion.Clipboard("latest", peer.name, ClipboardOutcome.Pushed),
            ),
            SaveDirectoryConfig(),
        )
        val batch = checkNotNull(results.feedback)
        val review = checkNotNull(results.review)
        assertEquals("upload", review.failures.single().diagnosticOpId)

        results.copyInterrupted(review.copies.single())
        results.dismiss(batch)
        read.complete(HistoryTextContent.Unavailable)

        assertEquals(FeedbackMessage.TextUnavailable, results.feedback?.message)
        assertNull(results.feedback?.earlier)
        assertNull(results.review)
        assertTrue(results.interruptedCopies.isEmpty())
        results.close()
    }

    @Test
    fun inFlightRecoveryCannotDismissOrReplaceANewerResult() {
        val read = CompletableDeferred<HistoryTextContent>()
        var reads = 0
        val results = session(
            readIncomingText = { reads++; read.await() },
            clipboard = RemoteClipboard { _, _ -> ClipboardWriteResult.NEWER_CLIP },
        )
        val archived = ClipboardOutcome.Reply(ClipboardReceipt.TextReference(ClipboardWriteResult.UNVERIFIED_CLIP, "preview"))
        results.showClipboardCompletion(AppCompletion.Clipboard("a", peer.name, archived))
        val target = checkNotNull((results.feedback?.message as FeedbackMessage.Clipboard).copyTarget)
        repeat(2) { results.copyReceived(target) }
        results.postFeedback(ActionFeedback(0L, "newer"))
        val latest = results.feedback
        read.complete(HistoryTextContent.Complete("text"))
        assertEquals(1, reads)
        assertSame(latest, results.feedback)
        results.dismiss(latest)
        assertNull(results.feedback)
        assertEquals("a", results.interruptedCopies.single().target.opId)
        results.close()
    }

    @Test
    fun backgroundReceiptOffersTheSavedClipWithoutAutomaticallyReplacingTheClipboard() {
        val writes = mutableListOf<Pair<RemoteClip, Long>>()
        val results = session(clipboard = RemoteClipboard { clip, at ->
            writes += clip to at
            ClipboardWriteResult.WRITTEN
        })
        val clip = RemoteClip.Text("saved")
        val receipt = ClipboardReceipt.Received(clip, ClipboardWriteResult.UNVERIFIED_CLIP)
        results.showClipboardCompletion(AppCompletion.Clipboard("shortcut", peer.name, ClipboardOutcome.Reply(receipt)))
        val message = results.feedback?.message as FeedbackMessage.Clipboard
        assertEquals("shortcut", message.opId)
        assertTrue(writes.isEmpty())

        now++
        results.copyReceived(checkNotNull(message.copyTarget))
        assertEquals(listOf(clip to now), writes)
        assertNull((results.feedback?.message as FeedbackMessage.Clipboard).copyTarget)
        results.close()
    }

    @Test
    fun newestTransferReplacesOldHintAndClosingItNeverReplaysInterruptedCopies() {
        val results = session()
        results.postFeedback(ActionFeedback(0L, "clipboard empty"))
        results.postFeedback(ActionFeedback(0L, "file failed", isError = true))
        assertEquals("file failed", (results.feedback?.message as FeedbackMessage.Ready).feedback.message)
        results.dismiss(results.feedback)
        assertNull(results.feedback)

        val receipt = ClipboardReceipt.Received(RemoteClip.Text("saved"), ClipboardWriteResult.NEWER_CLIP)
        results.showClipboardCompletion(AppCompletion.Clipboard("a", peer.name, ClipboardOutcome.Reply(receipt)))
        val skipped = checkNotNull(results.feedback)
        results.postFeedback(ActionFeedback(0L, "latest download"))
        val newest = results.feedback
        results.dismiss(skipped)
        assertSame(newest, results.feedback)
        assertEquals(1, results.review?.copies?.size)
        results.dismiss(newest)
        assertNull(results.feedback)
        assertEquals("a", results.interruptedCopies.single().target.opId)
        results.postFeedback(ActionFeedback(0L, "unrelated"))
        assertNull(results.review)
        results.expire(results.feedback)
        assertNull(results.feedback)
        results.close()
    }

    @Test
    fun recoveryReadsHistoryOnlyOnExplicitTapAndKeepsTapTimeAcrossDiskIo() {
        val reads = mutableListOf<String>()
        val writes = mutableListOf<Pair<RemoteClip, Long>>()
        val results = session(
            readIncomingText = { id ->
                reads += id
                now++
                when (id) {
                    "saved" -> HistoryTextContent.Complete("exact text")
                    "partial" -> HistoryTextContent.Partial("fragment")
                    else -> HistoryTextContent.Unavailable
                }
            },
            clipboard = RemoteClipboard { clip, at -> writes += clip to at; ClipboardWriteResult.WRITTEN },
        )
        val archived = ClipboardOutcome.Reply(ClipboardReceipt.TextReference(ClipboardWriteResult.UNVERIFIED_CLIP, "preview"))
        fun request(id: String) {
            results.showClipboardCompletion(AppCompletion.Clipboard(id, "Laptop", archived))
            val copy = (results.feedback?.message as FeedbackMessage.Clipboard).copyTarget
            assertEquals(CopyTarget(id, CopySource.HistoryText("preview")), copy)
            assertTrue(id !in reads)
            results.copyReceived(checkNotNull(copy))
        }
        val gesture = now
        request("saved")
        request("partial")
        val partial = results.feedback?.message as FeedbackMessage.PartialText
        assertEquals("partial", partial.opId)
        val feedback = HomeFeedbackMapper.fromPartialText(partial, "Only part of the text is available")
        assertEquals(FeedbackContent.History("partial"), feedback.content)
        assertNull(feedback.copyTarget)
        assertEquals(1, feedback.actionCount(canOpenDiagnostics = true))
        assertTrue(feedback.isError)
        request("expired")
        assertEquals(listOf("saved", "partial", "expired"), reads)
        assertEquals(listOf(RemoteClip.Text("exact text") to gesture), writes)
        assertEquals(FeedbackMessage.TextUnavailable, results.feedback?.message)
        val skipped = diagnostics.recentEvents().filter { it.event == "clipboard.recovery.skipped" }
        assertEquals(listOf("partial", "expired"), skipped.map { it.opId })
        assertEquals(listOf("partial_text", "text_unavailable"), skipped.map { it.fields["reason"] })
        val log = diagnostics.exportBundleText()
        assertTrue(listOf("exact text", "fragment", "preview").none { it in log })
        results.close()
    }

    @Test
    fun interruptedFragmentOpensOnlyItsOwnHistoryAndNeverOverridesNewerFeedback() {
        val pending = CompletableDeferred<HistoryTextContent>()
        val reads = mutableListOf<String>()
        val writes = mutableListOf<RemoteClip>()
        val results = session(
            readIncomingText = { id ->
                reads += id
                if (id == "slow") pending.await() else HistoryTextContent.Partial("only a fragment")
            },
            clipboard = RemoteClipboard { clip, _ -> writes += clip; ClipboardWriteResult.WRITTEN },
        )
        val reply = ClipboardOutcome.Reply(ClipboardReceipt.TextReference(ClipboardWriteResult.FAILED, "preview"))
        fun selectInterrupted(id: String) {
            results.showClipboardCompletion(AppCompletion.Clipboard(id, peer.name, reply))
            results.postFeedback(ActionFeedback(0L, "replacement"))
            val item = results.interruptedCopies.single()
            repeat(2) { results.copyInterrupted(item) }
        }
        selectInterrupted("slow")
        selectInterrupted("selected")
        val latest = checkNotNull(results.feedback)
        assertEquals(FeedbackMessage.PartialText("selected", null), latest.message)
        pending.complete(HistoryTextContent.Partial("late fragment"))
        assertSame(latest, results.feedback)
        assertEquals(listOf("slow", "selected"), reads)
        assertTrue(writes.isEmpty())
        assertTrue(results.interruptedCopies.isEmpty())
        results.close()
    }

    @Test
    fun closeTimeoutAndActionLaunchDismissWithoutPollutingPendingCopiesAndClearEmptiesQueue() {
        val results = session()
        val pending = ClipboardOutcome.Reply(ClipboardReceipt.Received(
            RemoteClip.File("content://saved", "image/png", "photo.png", 12L),
            ClipboardWriteResult.FAILED,
        ))
        results.showClipboardCompletion(AppCompletion.Clipboard("a", "Laptop", pending))
        results.expire(results.feedback)
        assertNull(results.feedback)
        assertTrue(results.interruptedCopies.isEmpty())

        results.showClipboardCompletion(AppCompletion.Clipboard("b", "PC", pending))
        results.onActionLaunched(results.feedback)
        assertNull(results.feedback)
        assertTrue(results.interruptedCopies.isEmpty())

        results.showClipboardCompletion(AppCompletion.Clipboard("c", "Laptop", pending))
        results.postFeedback(ActionFeedback(0L, "replaced"))
        val shown = results.interruptedCopies
        assertEquals(listOf("c"), shown.map { it.target.opId })

        results.showClipboardCompletion(AppCompletion.Clipboard("d", "PC", pending))
        results.dismiss(results.feedback)
        assertNull(results.feedback)
        assertEquals(listOf("c"), results.interruptedCopies.map { it.target.opId })

        // Clearing a snapshot only removes the items shown in that dialog, leaving later offers intact.
        results.showClipboardCompletion(AppCompletion.Clipboard("e", "PC", pending))
        results.postFeedback(ActionFeedback(0L, "replaced-again"))
        results.clearInterruptedCopies(shown)
        assertEquals(listOf("e"), results.interruptedCopies.map { it.target.opId })
        results.clearInterruptedCopies(results.interruptedCopies)
        assertTrue(results.interruptedCopies.isEmpty())

        // Closing the window while an uncopied bar is visible must not leave a ghost pending copy.
        results.showClipboardCompletion(AppCompletion.Clipboard("f", "PC", pending))
        results.close()
        assertTrue(results.interruptedCopies.isEmpty())
    }

    @Test
    fun lateUnsuccessfulCopyAfterDismissalNeverResurrectsFeedback() {
        val read = CompletableDeferred<HistoryTextContent>()
        val results = session(
            readIncomingText = { read.await() },
            clipboard = RemoteClipboard { _, _ -> ClipboardWriteResult.NEWER_CLIP },
        )
        val saved = ClipboardOutcome.Reply(ClipboardReceipt.TextReference(ClipboardWriteResult.FAILED, "first…"))
        results.showClipboardCompletion(AppCompletion.Clipboard("a", "Office", saved))
        val target = checkNotNull((results.feedback?.message as FeedbackMessage.Clipboard).copyTarget)
        results.copyReceived(target)
        results.dismiss(results.feedback)
        read.complete(HistoryTextContent.Complete("first reply"))
        assertNull(results.feedback)
        assertEquals("a", results.interruptedCopies.single().target.opId)
        results.close()
    }

    @Test
    fun boundedChoicesRejectEvictedOrReplacedSelectionsEvenWhenTheOperationIdMatches() {
        val results = session()
        val pending = ClipboardOutcome.Reply(ClipboardReceipt.TextReference(ClipboardWriteResult.FAILED, "preview"))
        fun offer(id: String) {
            results.showClipboardCompletion(AppCompletion.Clipboard(id, "Device", pending))
            results.postFeedback(ActionFeedback(0L, "replaced"))
            results.dismiss(results.feedback)
        }
        offer("a")
        val stale = results.interruptedCopies.single()
        offer("a")
        assertEquals(1, results.interruptedCopies.size)
        results.copyInterrupted(stale)
        val old = results.interruptedCopies.single()
        repeat(8) { offer(it.toString()) }
        results.copyInterrupted(old)
        assertEquals((7 downTo 0).map { it.toString() }, results.interruptedCopies.map { it.target.opId })
        val eviction = diagnostics.recentEvents().single { it.event == "clipboard.recovery.evicted" }
        assertEquals("a", eviction.opId)
        assertEquals("8", eviction.fields["capacity"])
        assertTrue("preview" !in eviction.toString())
        assertNull(results.feedback)
        results.close()
    }

    @Test
    fun historyCopyRetiresOnlyTheMatchingOfferWithoutChangingAnotherResultsLifetime() {
        val results = session()
        val pending = ClipboardOutcome.Reply(ClipboardReceipt.TextReference(ClipboardWriteResult.FAILED, "preview"))
        results.showClipboardCompletion(AppCompletion.Clipboard("first", "Laptop", pending))
        results.showClipboardCompletion(AppCompletion.Clipboard("second", "Work", pending))
        val active = results.feedback
        assertEquals(1, results.review?.copies?.size)
        val stale = results.interruptedCopies.single()
        results.onHistoryCopied("first")
        results.copyInterrupted(stale)
        assertTrue(results.interruptedCopies.isEmpty())
        assertNull(results.review)
        assertSame(active, results.feedback)
        results.onHistoryCopied("second")
        results.expire(active)
        assertNull(results.feedback)
        assertTrue(results.interruptedCopies.isEmpty())
        results.close()
    }
}
