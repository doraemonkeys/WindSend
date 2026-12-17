package com.doraemon.windsend.history

import com.doraemon.windsend.clipboard.ClipboardOutcome
import com.doraemon.windsend.clipboard.ClipboardReceiver
import com.doraemon.windsend.clipboard.ClipboardRequest
import com.doraemon.windsend.clipboard.CopySource
import com.doraemon.windsend.clipboard.LocalCopy
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.feedback.AppCompletion
import com.doraemon.windsend.feedback.CompletionRouter
import com.doraemon.windsend.feedback.CopyDeferral
import com.doraemon.windsend.feedback.CopyRecovery
import com.doraemon.windsend.feedback.NotificationPostResult
import com.doraemon.windsend.feedback.copyOffer
import com.doraemon.windsend.io.SaveDirectoryConfig
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.RemoteClipboard
import com.doraemon.windsend.protocol.PathType
import com.doraemon.windsend.protocol.RouteTransferInfo
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transfer.DownloadPlan
import com.doraemon.windsend.protocol.transfer.DownloadResult
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import com.doraemon.windsend.transfer.CompletedTransfer
import com.doraemon.windsend.transfer.DownloadClipboard
import com.doraemon.windsend.transfer.DownloadClipboardResult
import com.doraemon.windsend.transfer.TransferCompletionEvent
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.transfer.TransferHistoryMapper
import com.doraemon.windsend.transfer.TransferId
import com.doraemon.windsend.transfer.TransferOutcome
import com.doraemon.windsend.ui.home.FeedbackMessage
import com.doraemon.windsend.ui.home.FeedbackSession
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IncomingCopyRecoveryTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val rows = InMemoryHistoryStore()
    private val largeText = "x".repeat(HistoryTextSpillStore.DEFAULT_INLINE_MAX_BYTES + 1)
    private val image = RemoteClip.File("content://saved/image", "image/png", "image.png", 1L)
    private val file = SavedDownloadItem(
        "note.bin", "note.bin", 42L, DownloadTargetBucket.FILES, "content://saved/note", "application/octet-stream",
    )

    @Test
    fun deleteAndClearInvalidateOnlyRemovedRowsAndPinnedCopiesStillWork() = withSession {
        text("short")
        text("large", largeText)
        receiveImage()
        download()
        val stale = offer("short")
        assertTrue(offer("large").target.source is CopySource.HistoryText)
        assertTrue(history.setPinned(row("large").id, true))
        assertTrue(history.setPinned(row("file").id, true))

        assertTrue(history.deleteEntry(row("short").id))
        assertEquals(listOf("file", "image", "large"), pending)
        assertEquals(1, history.clearHistory(includePinned = false))
        assertEquals(listOf("file", "large"), pending)
        assertEquals(file, row("file").standaloneDownload)
        home.copyInterrupted(stale)
        runPending()
        assertTrue(clipWrites.isEmpty())
        assertTrue(fileWrites.isEmpty())

        copy("large")
        copy("file")
        assertEquals(listOf(RemoteClip.Text(largeText)), clipWrites)
        assertEquals(listOf(file), fileWrites)
        assertTrue(pending.isEmpty())
    }

    @Test
    fun failedAsyncInsertsKeepLocalCopiesEvenAcrossAFullClear() = withSession(
        store = object : TransferHistoryStore by rows {
            override fun insert(record: NewHistoryRecord): Long {
                if (record.diagnosticOpId == "next") return rows.insert(record)
                throw IOException("insert failed")
            }
        },
    ) {
        text("short")
        receiveImage()
        download()
        text("large", largeText)
        // Offers must be ready before the first insert runs, even on the failure path.
        assertEquals(listOf("large", "file", "image", "short"), pending)
        assertTrue(failedWrites().isEmpty())
        runPending()
        assertEquals(listOf("short", "image", "file", "large"), failedWrites())
        assertEquals(0L, history.changeVersion.value)
        // A later successful insert shares the write queue but owns only its own offer.
        text("next")
        assertEquals(1, history.clearHistory(includePinned = true))
        assertEquals(listOf("large", "file", "image", "short"), pending)

        copy("large")
        assertEquals(FeedbackMessage.TextUnavailable, home.feedback?.message)
        copy("short")
        copy("image")
        copy("file")
        assertEquals(listOf(RemoteClip.Text("short"), image), clipWrites)
        assertEquals(listOf(file), fileWrites)
        assertTrue(pending.isEmpty())
    }

    @Test
    fun clearingPinnedHistoryAfterDrainCannotRecreateOffersFromDelayedResults() = withSession(
        notification = NotificationPostResult.NOTIFICATIONS_DISABLED,
    ) {
        text("deleted-before-drain")
        text("short")
        receiveImage()
        download()
        assertTrue(history.setPinned(row("file").id, true))
        assertTrue(history.deleteEntry(row("deleted-before-drain").id))
        val delayed = router.drain()
        assertEquals(listOf("short", "image", "file"), delayed.map { it.opId })
        val stale = offer("file")
        assertEquals(3, history.clearHistory(includePinned = true))
        assertTrue(pending.isEmpty())

        home.showCompletions(delayed, SaveDirectoryConfig())
        val latest = home.feedback?.message as FeedbackMessage.Transfer
        assertEquals("file", latest.opId)
        assertNull(latest.copyTarget)
        home.expire(home.feedback)
        home.copyInterrupted(stale)
        runPending()
        assertTrue(pending.isEmpty())
        assertTrue(fileWrites.isEmpty())
        assertTrue(clipWrites.isEmpty())
    }

    @Test
    fun deletionWhileReadingSpilledTextPreventsTheLateClipboardWrite() = withSession {
        val read = CompletableDeferred<HistoryTextContent>()
        val release = CompletableDeferred<Unit>()
        afterRead = { content ->
            read.complete(content)
            release.await()
        }
        text("large", largeText)
        copy("large")
        assertTrue(read.isCompleted)
        assertEquals(HistoryTextContent.Complete(largeText), read.await())
        assertTrue(history.deleteEntry(row("large").id))
        home.post(FeedbackMessage.Ping("newer"))
        val latest = checkNotNull(home.feedback)
        release.complete(Unit)
        runPending()
        assertSame(latest, home.feedback)
        assertTrue(pending.isEmpty())
        assertTrue(clipWrites.isEmpty())
    }

    @Test
    fun clearDuringFilePublicationCannotRequeueALateFailureOverNewFeedback() = withSession {
        val result = CompletableDeferred<DownloadClipboardResult>()
        publishFile = { result.await() }
        download()
        copy("file")
        assertEquals(listOf(file), fileWrites)
        assertEquals(1, history.clearHistory(includePinned = true))
        home.post(FeedbackMessage.Ping("newer"))
        val latest = checkNotNull(home.feedback)
        result.complete(DownloadClipboardResult.WRITE_FAILED)
        runPending()
        assertSame(latest, home.feedback)
        assertTrue(pending.isEmpty())
    }

    private fun withSession(
        store: TransferHistoryStore = rows,
        notification: NotificationPostResult = NotificationPostResult.POSTED,
        test: suspend Session.() -> Unit,
    ) = runTest {
        val session = Session(this, store, notification)
        try {
            session.test()
        } finally {
            session.home.close()
        }
    }

    private inner class Session(
        private val scope: TestScope,
        store: TransferHistoryStore,
        notification: NotificationPostResult,
    ) {
        private val dispatcher = StandardTestDispatcher(scope.testScheduler)
        private val diagnostics = DiagnosticRecorder()
        val clipWrites = mutableListOf<RemoteClip>()
        val fileWrites = mutableListOf<SavedDownloadItem>()
        var afterRead: suspend (HistoryTextContent) -> Unit = {}
        var publishFile: suspend () -> DownloadClipboardResult = { DownloadClipboardResult.FILE }

        private val localCopy = LocalCopy(
            RemoteClipboard { clip, _ ->
                clipWrites += clip
                ClipboardWriteResult.WRITTEN
            },
            DownloadClipboard { item, _ ->
                fileWrites += item
                publishFile()
            },
            diagnostics,
        )
        private val recovery = CopyRecovery(diagnostics, localCopy, ::readText)
        val router = CompletionRouter(
            isMainActivityResumed = { false },
            postBackgroundNotification = { notification },
            diagnostics = diagnostics,
            onBackgroundCopy = { recovery.defer(it.copyOffer(), CopyDeferral.BACKGROUND) },
        )
        val home = FeedbackSession(diagnostics, recovery, dispatcher)
        val history = TransferHistoryRepository(
            store, HistoryTextSpillStore(tempFolder.newFolder()), scope, { HistoryRetentionPolicy(0, 0) },
            diagnostics, ioDispatcher = dispatcher, writeDispatcher = dispatcher,
            onIncomingDeleted = { record ->
                recovery.discard(record)
                router.discard(record)
            },
        )
        private val receiver = ClipboardReceiver(
            RemoteClipboard { _, _ -> ClipboardWriteResult.NEWER_CLIP }, lazyOf(history), diagnostics,
        ) { _, _ -> image }

        private suspend fun readText(id: String): HistoryTextContent = history.loadIncomingText(id).also { afterRead(it) }

        val pending get() = home.interruptedCopies.map { it.target.opId }
        fun failedWrites() = diagnostics.recentEvents().filter { it.event == "history.write.failed" }.map { it.opId }
        fun offer(id: String) = home.interruptedCopies.single { it.target.opId == id }
        suspend fun row(id: String) = checkNotNull(history.incomingResult(id))
        fun runPending() = scope.testScheduler.runCurrent()

        fun copy(id: String) {
            home.copyInterrupted(offer(id))
            runPending()
        }

        suspend fun text(id: String, value: String = id) {
            val receipt = withContext(DiagnosticOperationContext(id)) {
                receiver.text(ClipboardRequest("dev"), "PC", value)
            }
            router.route(AppCompletion.Clipboard(id, "PC", ClipboardOutcome.Reply(receipt)))
        }

        suspend fun receiveImage() {
            val receipt = withContext(DiagnosticOperationContext("image")) {
                receiver.image(ClipboardRequest("dev"), "PC", image.displayName, byteArrayOf(1))
            }
            router.route(AppCompletion.Clipboard("image", "PC", ClipboardOutcome.Reply(receipt)))
        }

        fun download() {
            val plan = DownloadPlan.fromServerItems(listOf(RouteTransferInfo("/note.bin", file.sizeBytes, PathType.FILE)))
            val result = DownloadResult(
                fileCount = 1, createdDirectoryCount = 0, totalBytes = file.sizeBytes, elapsedMs = 1,
                averageBytesPerSecond = 1, peakConnections = 1, reusedSessions = 0,
                connectionMode = ConnectionMode.DIRECT, savedItems = listOf(file),
            )
            val mapped = TransferHistoryMapper.fromDownloadResult(plan, result)
            val record = history.recordFileTransferAsync(
                HistoryDirection.INCOMING, "dev", "PC", mapped.items, file.sizeBytes, diagnosticOpId = "file",
            )
            val completed = CompletedTransfer.Downloaded(result, DownloadClipboardResult.WRITE_FAILED, record)
            val outcome = TransferOutcome.Success("dev", "PC", TransferDirection.DOWNLOAD, completed, "file")
            router.route(AppCompletion.Files(TransferCompletionEvent(TransferId("transfer"), outcome)))
        }
    }
}
