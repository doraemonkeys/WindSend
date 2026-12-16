package com.doraemon.windsend.ui.home

import com.doraemon.windsend.clipboard.ClipboardActionResult
import com.doraemon.windsend.clipboard.ClipboardOutcome
import com.doraemon.windsend.clipboard.ClipboardReceipt
import com.doraemon.windsend.clipboard.ClipboardReceiver
import com.doraemon.windsend.clipboard.ClipboardRequest
import com.doraemon.windsend.clipboard.CopySource
import com.doraemon.windsend.clipboard.LocalCopy
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.feedback.AppCompletion
import com.doraemon.windsend.feedback.CompletionRouter
import com.doraemon.windsend.feedback.FileOpenTarget
import com.doraemon.windsend.feedback.FileShareTarget
import com.doraemon.windsend.feedback.NotificationPostResult
import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.history.HistoryTextContent
import com.doraemon.windsend.history.TransferHistoryRecorder
import com.doraemon.windsend.io.SaveDirectoryConfig
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.OperationFailure
import com.doraemon.windsend.platform.PrimaryClipMetadata
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.RemoteClipboard
import com.doraemon.windsend.platform.publishIfCurrent
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transfer.DownloadResult
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import com.doraemon.windsend.transfer.CompletedTransfer
import com.doraemon.windsend.transfer.DownloadClipboard
import com.doraemon.windsend.transfer.DownloadClipboardResult
import com.doraemon.windsend.transfer.OwnedTransfer
import com.doraemon.windsend.transfer.TransferCompletionEvent
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.transfer.TransferHandle
import com.doraemon.windsend.transfer.TransferId
import com.doraemon.windsend.transfer.TransferOutcome
import com.doraemon.windsend.ui.feedback.ActionFeedback
import com.doraemon.windsend.ui.feedback.FeedbackContent
import com.doraemon.windsend.ui.feedback.FeedbackCopyTarget
import java.io.IOException
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MainActionSessionTest {
    private val peer = DeviceProfile("id", "Desktop", "127.0.0.1", secretKeyHex = "key", trustedCertificatePem = "cert")
    private val diagnostics = DiagnosticRecorder()
    private var now = 100L

    private fun session(
        copy: suspend (ClipboardRequest) -> ClipboardActionResult.Copy = { error("unexpected copy") },
        push: suspend (String) -> ClipboardActionResult.Push = { error("unexpected push") },
        swap: suspend (ClipboardRequest) -> ClipboardReceipt = { error("unexpected swap") },
        ping: suspend (String) -> Unit = { error("unexpected ping") },
        clipboard: RemoteClipboard = RemoteClipboard { _, _ -> error("unexpected publish") },
        downloads: DownloadClipboard = DownloadClipboard { _, _ -> error("unexpected file publish") },
        readIncomingText: suspend (String) -> HistoryTextContent = { error("unexpected history read") },
    ) = MainActionSession(
        diagnostics, copy, push, swap, ping, LocalCopy(clipboard, downloads, diagnostics), readIncomingText, Dispatchers.Unconfined,
    ) { now }

    @Test
    fun copyAndBothSwapGesturesKeepTheirOriginalRequestThroughReattachment() {
        for (action in listOf(HomeAction.COPY, HomeAction.SWAP, HomeAction.PULL_SWAP)) {
            val sent = mutableListOf<ClipboardRequest>()
            val reply = CompletableDeferred<ClipboardReceipt>()
            var context: DiagnosticOperationContext? = null
            val receive: suspend (ClipboardRequest) -> ClipboardReceipt = {
                sent += it
                context = coroutineContext[DiagnosticOperationContext]
                reply.await()
            }
            val actions = session(copy = receive, swap = receive)
            val started = now
            actions.start(peer, action)
            now++
            assertEquals(action, actions.runningAction(peer.id))
            actions.start(peer, HomeAction.PULL_SWAP)
            actions.start(peer, HomeAction.PUSH)
            assertNull(actions.feedback)
            reply.complete(ClipboardReceipt.Empty)

            val opId = checkNotNull(context).opId
            assertEquals("home_tap", context?.requestTiming?.entry)
            assertEquals(listOf(ClipboardRequest(peer.id, started)), sent)
            assertNull(actions.runningAction(peer.id))
            val origin = if (action == HomeAction.COPY) ClipboardOrigin.Copy(peer.name) else ClipboardOrigin.Swap(peer.name)
            assertEquals(FeedbackMessage.Clipboard(ClipboardReceipt.Empty, opId, origin), actions.feedback?.message)
            assertEquals(
                listOf("ui.device_action.complete", "ui.device_action.start"),
                diagnostics.recentEvents(query = opId).map { it.event }.sorted(),
            )
            actions.close()
        }
    }

    private fun MainActionSession.showClipboardCompletion(completion: AppCompletion.Clipboard) {
        showCompletions(listOf(completion), SaveDirectoryConfig())
    }

    @Test
    fun batchOffersUnseenCopiesForReviewWithoutPostingIntermediateBars() {
        val actions = session()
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
        actions.showCompletions(batch, SaveDirectoryConfig())
        assertEquals(FeedbackMessage.Pushed(peer.name), actions.feedback?.message)
        assertEquals(3, actions.feedback?.earlier?.count)
        val review = checkNotNull(actions.review)
        val failed = review.failures.single() as FailedCompletion.Clipboard
        assertEquals("Office", failed.peer)
        assertEquals(TransferDirection.DOWNLOAD, failed.direction)
        assertEquals("b", failed.diagnosticOpId)
        assertEquals(OperationFailure.Classified(DiagnosticErrorKind.IO_SOURCE), failed.error.reason)
        assertEquals(listOf("c", "a"), review.copies.map { it.target.opId })
        assertEquals(1L, actions.feedback?.id)
        actions.dismiss(actions.feedback)
        assertNull(actions.feedback)
        assertEquals(listOf("c", "a"), actions.interruptedCopies.map { it.target.opId })
        actions.close()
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
        write: DownloadClipboardResult,
        opId: String? = "download",
        result: DownloadResult = download,
    ) = TransferOutcome.Success(
        peer.id, peer.name, TransferDirection.DOWNLOAD, CompletedTransfer.Downloaded(result, write), opId,
    )

    private fun MainActionSession.fileFeedback(): ActionFeedback {
        val transfer = feedback?.message as FeedbackMessage.Transfer
        val mapped = HomeFeedbackMapper.fromTransfer(transfer, "summary")
        val actions = (mapped.content as FeedbackContent.Files).actions
        assertEquals(FileOpenTarget.SingleFile(saved.locationUri, saved.mimeType), actions.open)
        assertEquals(FileShareTarget(listOf(saved.locationUri), saved.mimeType), actions.share)
        return mapped
    }

    @Test
    fun onlyUnwrittenStandaloneDownloadsAreProtectedInThePendingQueue() {
        val actions = session()
        val unavailable = listOf(
            downloaded(DownloadClipboardResult.NOT_APPLICABLE, result = download.copy(createdDirectoryCount = 1)),
            downloaded(DownloadClipboardResult.TEXT),
            downloaded(DownloadClipboardResult.FILE),
            downloaded(DownloadClipboardResult.FAILED, result = download.copy(fileCount = 2)),
            downloaded(DownloadClipboardResult.FAILED, result = download.copy(savedItems = emptyList())),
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
            actions.showCompletions(listOf(passive), SaveDirectoryConfig())
            assertNull((actions.feedback?.message as FeedbackMessage.Transfer).copyTarget)
        }
        assertTrue(actions.interruptedCopies.isEmpty())
        actions.close()
    }

    @Test
    fun savedDownloadOffersLocalCopyBesideOpenAndShareUntilTheWriteSucceeds() {
        val writes = mutableListOf<Pair<SavedDownloadItem, Long>>()
        val actions = session(downloads = DownloadClipboard { item, at ->
            assertEquals("download", currentDiagnosticOpId())
            writes += item to at
            when (writes.size) {
                1 -> throw SecurityException("permission revoked")
                2 -> DownloadClipboardResult.NEWER_CLIP
                else -> DownloadClipboardResult.TEXT
            }
        })
        actions.showCompletions(
            listOf(file("transfer", downloaded(DownloadClipboardResult.UNVERIFIED_CLIP))), SaveDirectoryConfig(),
        )
        val first = actions.fileFeedback()
        assertEquals(3, first.actionCount(false))
        assertTrue(writes.isEmpty())
        val stale = checkNotNull(first.copyTarget)
        assertEquals(saved, (stale.source as CopySource.SavedFile).item)
        val tap = ++now
        actions.copyReceived(stale)
        val failed = actions.fileFeedback()
        assertTrue(failed.isError)
        assertEquals(downloaded(DownloadClipboardResult.FAILED), (actions.feedback?.message as FeedbackMessage.Transfer).outcome)
        actions.copyReceived(stale)
        assertEquals(1, writes.size)
        val retry = ++now
        actions.copyReceived(checkNotNull(failed.copyTarget))
        assertEquals(downloaded(DownloadClipboardResult.NEWER_CLIP), (actions.feedback?.message as FeedbackMessage.Transfer).outcome)
        val finalTap = ++now
        actions.copyReceived(checkNotNull(actions.fileFeedback().copyTarget))
        assertEquals(listOf(saved to tap, saved to retry, saved to finalTap), writes)
        assertEquals(downloaded(DownloadClipboardResult.TEXT), (actions.feedback?.message as FeedbackMessage.Transfer).outcome)
        assertNull(actions.fileFeedback().copyTarget)
        assertEquals(2, actions.fileFeedback().actionCount(false))
        assertTrue(actions.interruptedCopies.isEmpty())
        actions.close()
    }

    @Test
    fun batchedDownloadRequiresSelectionAndNeverDisplacesNewerFeedbackOnLateCompletion() {
        val result = CompletableDeferred<DownloadClipboardResult>()
        var calls = 0
        val actions = session(downloads = DownloadClipboard { item, at ->
            assertSame(saved, item)
            assertEquals(now, at)
            calls++
            result.await()
        })
        val blocked = downloaded(DownloadClipboardResult.NEWER_CLIP)
        actions.showCompletions(listOf(
            file("transfer", blocked),
            AppCompletion.Clipboard("latest", peer.name, ClipboardOutcome.Pushed),
        ), SaveDirectoryConfig())
        val review = checkNotNull(actions.review)
        assertTrue(review.failures.isEmpty())
        val choice = review.copies.single()
        assertEquals("download", choice.target.opId)
        assertEquals(peer.name, choice.peer)
        assertEquals(0, calls)
        now++
        repeat(2) { actions.copyInterrupted(choice) }
        actions.postFeedback(ActionFeedback(0L, "newer"))
        val latest = actions.feedback
        result.complete(DownloadClipboardResult.FAILED)
        assertEquals(1, calls)
        assertSame(latest, actions.feedback)
        val retained = actions.interruptedCopies.single()
        assertEquals(saved, (retained.target.source as CopySource.SavedFile).item)
        actions.onHistoryCopied("download")
        actions.copyInterrupted(retained)
        assertEquals(1, calls)
        assertTrue(actions.interruptedCopies.isEmpty())
        actions.close()
    }

    @Test
    fun duplicateFileTapsAndDismissalDuringPublicationCannotReplayTheBar() {
        val write = CompletableDeferred<DownloadClipboardResult>()
        var calls = 0
        val actions = session(downloads = DownloadClipboard { _, _ -> calls++; write.await() })
        val blocked = file("transfer", downloaded(DownloadClipboardResult.FAILED, opId = null))
        actions.showCompletions(listOf(blocked), SaveDirectoryConfig())
        val copy = checkNotNull(actions.fileFeedback().copyTarget)
        assertEquals("transfer", copy.opId)
        repeat(2) { actions.copyReceived(copy) }
        actions.dismiss(actions.feedback)
        write.complete(DownloadClipboardResult.FILE)
        assertEquals(1, calls)
        assertNull(actions.feedback)
        assertTrue(actions.interruptedCopies.isEmpty())
        actions.showCompletions(listOf(blocked), SaveDirectoryConfig())
        actions.expire(actions.feedback)
        assertEquals("transfer", actions.interruptedCopies.single().target.opId)
        actions.close()
    }

    private val uploadFailure = TransferOutcome.Failed(
        "id", "Office", TransferDirection.UPLOAD, errorKind = DiagnosticErrorKind.TIMEOUT, diagnosticOpId = "upload",
    )

    private val clipboardError = ClipboardOutcome.Error(
        TransferDirection.UPLOAD, OperationFailure.from(IOException()),
    )

    @Test
    fun earlierFailuresKeepTheirOwnDiagnosticsAndTheLatestFileNeedsARealSavedItemToRecover() {
        val actions = session()
        val missing = downloaded(DownloadClipboardResult.FAILED, result = download.copy(savedItems = emptyList()))
        val batch = listOf(
            file("a", uploadFailure),
            AppCompletion.Clipboard("shortcut", "Desk", clipboardError),
            file("b", uploadFailure.copy(direction = TransferDirection.DOWNLOAD, diagnosticOpId = "download")),
            file("c", uploadFailure.copy(deviceName = null, diagnosticOpId = " ")),
            file("d", TransferOutcome.Cancelled("id", "Office", TransferDirection.DOWNLOAD)),
            file("e", missing),
        )
        val directories = SaveDirectoryConfig(fileTreeUri = "content://saved")
        actions.showCompletions(batch, directories)
        val current = actions.feedback?.message as FeedbackMessage.Transfer
        assertSame(missing, current.outcome)
        assertEquals(directories, current.directories)
        assertNull(current.copyTarget)
        val review = checkNotNull(actions.review)
        assertTrue(review.copies.isEmpty())
        assertEquals(listOf("Office", "Desk", "Office", null), review.failures.map { it.peer })
        assertEquals(listOf("upload", "shortcut", "download", null), review.failures.map { it.diagnosticOpId })
        val failed = review.failures[2] as FailedCompletion.Files
        assertEquals(TransferDirection.DOWNLOAD, failed.direction)
        assertEquals(DiagnosticErrorKind.TIMEOUT, failed.outcome.errorKind)
        actions.expire(actions.feedback)
        assertNull(actions.review)
        actions.postFeedback(ActionFeedback(0L, "another result"))
        assertNull(actions.review)
        assertEquals("shortcut", review.failures[1].diagnosticOpId)
        actions.close()
    }

    @Test
    fun latestFailureKeepsItsOwnPeerAndIsNeverRepeatedInTheEarlierList() {
        val actions = session()
        val latest = AppCompletion.Clipboard("new", "Home", clipboardError)
        actions.showCompletions(listOf(file("old", uploadFailure), latest), SaveDirectoryConfig())
        val failure = actions.feedback?.message as FailedCompletion.Clipboard
        assertEquals("Home", failure.peer)
        assertEquals(TransferDirection.UPLOAD, failure.direction)
        assertEquals("new", failure.diagnosticOpId)
        val selection = checkNotNull(actions.review)
        actions.showClipboardCompletion(latest)
        assertNull(actions.review)
        assertEquals("upload", selection.failures.single().diagnosticOpId)
        actions.close()
    }

    @Test
    fun failedClipboardWriteRemainsACopyChoiceAndDoesNotInflateFailureCounts() {
        val actions = session()
        val received = ClipboardOutcome.Reply(
            ClipboardReceipt.Received(RemoteClip.Text("reply"), ClipboardWriteResult.FAILED),
        )
        val latest = AppCompletion.Clipboard("latest", "Laptop", received)
        actions.showCompletions(
            listOf(
                AppCompletion.Clipboard("empty", "Desk", ClipboardOutcome.EmptyLocal),
                AppCompletion.Clipboard("earlier", "Office", received),
                file("transfer", uploadFailure),
                latest,
            ),
            SaveDirectoryConfig(),
        )
        val review = checkNotNull(actions.review)
        assertEquals("upload", review.failures.single().diagnosticOpId)
        assertEquals("earlier", review.copies.single().target.opId)
        assertEquals("latest", (actions.feedback?.message as FeedbackMessage.Clipboard).copyTarget?.opId)
        actions.onHistoryCopied("earlier")
        assertTrue(checkNotNull(actions.review).copies.isEmpty())
        assertEquals("upload", actions.review?.failures?.single()?.diagnosticOpId)
        actions.dismiss(actions.feedback)
        assertNull(actions.review)
        actions.close()
    }

    @Test
    fun inFlightRecoveryCannotDismissOrReplaceANewerResult() {
        val read = CompletableDeferred<HistoryTextContent>()
        var reads = 0
        val actions = session(
            readIncomingText = { reads++; read.await() },
            clipboard = RemoteClipboard { _, _ -> ClipboardWriteResult.NEWER_CLIP },
        )
        val archived = ClipboardOutcome.Reply(ClipboardReceipt.TextReference(ClipboardWriteResult.UNVERIFIED_CLIP, "preview"))
        actions.showClipboardCompletion(AppCompletion.Clipboard("a", peer.name, archived))
        val target = checkNotNull((actions.feedback?.message as FeedbackMessage.Clipboard).copyTarget)
        repeat(2) { actions.copyReceived(target) }
        actions.postFeedback(ActionFeedback(0L, "newer"))
        val latest = actions.feedback
        read.complete(HistoryTextContent.Complete("text"))
        assertEquals(1, reads)
        assertSame(latest, actions.feedback)
        actions.dismiss(latest)
        assertNull(actions.feedback)
        assertEquals("a", actions.interruptedCopies.single().target.opId)
        actions.close()
    }

    @Test
    fun backgroundReceiptOffersTheSavedClipWithoutAutomaticallyReplacingTheClipboard() {
        val writes = mutableListOf<Pair<RemoteClip, Long>>()
        val actions = session(clipboard = RemoteClipboard { clip, at ->
            writes += clip to at
            ClipboardWriteResult.WRITTEN
        })
        val clip = RemoteClip.Text("saved")
        val receipt = ClipboardReceipt.Received(clip, ClipboardWriteResult.UNVERIFIED_CLIP)
        actions.showClipboardCompletion(AppCompletion.Clipboard("shortcut", peer.name, ClipboardOutcome.Reply(receipt)))
        val message = actions.feedback?.message as FeedbackMessage.Clipboard
        assertEquals("shortcut", message.opId)
        assertTrue(writes.isEmpty())

        now++
        actions.copyReceived(checkNotNull(message.copyTarget))
        assertEquals(listOf(clip to now), writes)
        assertNull((actions.feedback?.message as FeedbackMessage.Clipboard).copyTarget)
        actions.close()
    }

    @Test
    fun newerLocalCopyDuringSwapSurvivesAndRecoveryUsesOnlyTheRecordedReply() {
        val recorded = mutableListOf<Pair<String, String?>>()
        val writes = mutableListOf<Pair<RemoteClip, Long>>()
        val history = object : TransferHistoryRecorder by TransferHistoryRecorder.NoOp {
            override fun recordTextAsync(
                direction: HistoryDirection,
                peerDeviceId: String,
                peerDeviceName: String,
                text: String,
                diagnosticOpId: String?,
            ) {
                if (direction == HistoryDirection.INCOMING) recorded += text to diagnosticOpId
            }
        }
        val localCopyTime = now + 1
        val clipboard = RemoteClipboard { clip, requestedAt ->
            PrimaryClipMetadata.Timestamped(localCopyTime).publishIfCurrent(requestedAt) {
                writes += clip to requestedAt
                true
            }
        }
        val receiver = ClipboardReceiver(clipboard, lazyOf(history), diagnostics) { _, _ -> error("unexpected image") }
        val reply = CompletableDeferred<String>()
        var calls = 0
        val actions = session(
            swap = { request ->
                calls++
                receiver.text(request, peer.name, reply.await(), sentText = "local")
            },
            clipboard = clipboard,
        )
        actions.start(peer, HomeAction.PULL_SWAP)
        now = localCopyTime + 1
        reply.complete("remote")
        val skipped = checkNotNull(actions.feedback)
        val message = skipped.message as FeedbackMessage.Clipboard
        val clip = RemoteClip.Text("remote")
        assertEquals(ClipboardReceipt.Received(clip, ClipboardWriteResult.NEWER_CLIP), message.receipt)
        assertEquals(listOf("remote" to message.opId), recorded)
        assertTrue(writes.isEmpty())

        val target = checkNotNull(message.copyTarget)
        actions.copyReceived(target)
        actions.copyReceived(target)
        actions.dismiss(skipped)
        assertEquals(1, calls)
        assertEquals(listOf(clip to now), writes)
        assertEquals(1, diagnostics.recentEvents(query = message.opId).count { it.event == "ui.clipboard.copy_received" })
        val recovered = actions.feedback?.message as FeedbackMessage.Clipboard
        assertEquals(ClipboardReceipt.Received(clip, ClipboardWriteResult.WRITTEN), recovered.receipt)
        assertNull(recovered.copyTarget)
        actions.close()
    }

    @Test
    fun failureAndTransferHandoffDoNotBlockAnotherDeviceOrEraseItsFeedback() {
        val other = peer.copy(id = "other")
        val wait = CompletableDeferred<Unit>()
        val offline = IOException("offline")
        var releases = 0
        val handle = OwnedTransfer(TransferHandle(TransferId("file"), {}, CompletableDeferred())) { releases++ }
        val actions = session(
            ping = { wait.await() },
            copy = { throw offline },
            push = { ClipboardActionResult.Transfer(handle) },
        )
        actions.start(other, HomeAction.PING)
        actions.start(peer, HomeAction.COPY)
        assertEquals(HomeAction.PING, actions.runningAction(other.id))
        assertNull(actions.runningAction(peer.id))
        val failure = actions.feedback?.message as FeedbackMessage.Failed
        assertEquals(OperationFailure.from(offline), failure.reason)
        val opId = diagnostics.recentEvents().single { it.event == "ui.device_action.failed" }.opId
        assertEquals(opId, failure.opId)
        wait.complete(Unit)
        val ping = actions.feedback
        assertEquals(FeedbackMessage.Ping(other.name), ping?.message)
        actions.start(peer, HomeAction.PUSH)
        assertNull(actions.runningAction(peer.id))
        assertEquals(1, releases)
        assertSame(ping, actions.feedback)
        actions.close()
    }

    @Test
    fun newestTransferReplacesOldHintAndClosingItNeverReplaysInterruptedCopies() {
        val actions = session()
        actions.postFeedback(ActionFeedback(0L, "clipboard empty"))
        actions.postFeedback(ActionFeedback(0L, "file failed", isError = true))
        assertEquals("file failed", (actions.feedback?.message as FeedbackMessage.Ready).feedback.message)
        actions.dismiss(actions.feedback)
        assertNull(actions.feedback)

        val receipt = ClipboardReceipt.Received(RemoteClip.Text("saved"), ClipboardWriteResult.NEWER_CLIP)
        actions.showClipboardCompletion(AppCompletion.Clipboard("a", peer.name, ClipboardOutcome.Reply(receipt)))
        val skipped = checkNotNull(actions.feedback)
        actions.postFeedback(ActionFeedback(0L, "latest download"))
        val newest = actions.feedback
        actions.dismiss(skipped)
        assertSame(newest, actions.feedback)
        assertEquals(1, actions.review?.copies?.size)
        actions.dismiss(newest)
        assertNull(actions.feedback)
        assertEquals("a", actions.interruptedCopies.single().target.opId)
        actions.postFeedback(ActionFeedback(0L, "unrelated"))
        assertNull(actions.review)
        actions.expire(actions.feedback)
        assertNull(actions.feedback)
        actions.close()
    }

    @Test
    fun recoveryReadsHistoryOnlyOnExplicitTapAndKeepsTapTimeAcrossDiskIo() {
        val reads = mutableListOf<String>()
        val writes = mutableListOf<Pair<RemoteClip, Long>>()
        val actions = session(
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
            actions.showClipboardCompletion(AppCompletion.Clipboard(id, "Laptop", archived))
            val copy = (actions.feedback?.message as FeedbackMessage.Clipboard).copyTarget
            assertEquals(FeedbackCopyTarget(id, CopySource.HistoryText("preview")), copy)
            assertTrue(id !in reads)
            actions.copyReceived(checkNotNull(copy))
        }
        val gesture = now
        request("saved")
        request("partial")
        val partial = actions.feedback?.message as FeedbackMessage.PartialText
        assertEquals("partial", partial.opId)
        val feedback = HomeFeedbackMapper.fromPartialText(partial, "Only part of the text is available")
        assertEquals(FeedbackContent.History("partial"), feedback.content)
        assertNull(feedback.copyTarget)
        assertEquals(1, feedback.actionCount(canOpenDiagnostics = true))
        assertTrue(feedback.isError)
        request("expired")
        assertEquals(listOf("saved", "partial", "expired"), reads)
        assertEquals(listOf(RemoteClip.Text("exact text") to gesture), writes)
        assertEquals(FeedbackMessage.TextUnavailable, actions.feedback?.message)
        val skipped = diagnostics.recentEvents().filter { it.event == "clipboard.recovery.skipped" }
        assertEquals(listOf("partial", "expired"), skipped.map { it.opId })
        assertEquals(listOf("partial_text", "text_unavailable"), skipped.map { it.fields["reason"] })
        val log = diagnostics.exportBundleText()
        assertTrue(listOf("exact text", "fragment", "preview").none { it in log })
        actions.close()
    }

    @Test
    fun interruptedFragmentOpensOnlyItsOwnHistoryAndNeverOverridesNewerFeedback() {
        val pending = CompletableDeferred<HistoryTextContent>()
        val reads = mutableListOf<String>()
        val writes = mutableListOf<RemoteClip>()
        val actions = session(
            readIncomingText = { id ->
                reads += id
                if (id == "slow") pending.await() else HistoryTextContent.Partial("only a fragment")
            },
            clipboard = RemoteClipboard { clip, _ -> writes += clip; ClipboardWriteResult.WRITTEN },
        )
        val reply = ClipboardOutcome.Reply(ClipboardReceipt.TextReference(ClipboardWriteResult.FAILED, "preview"))
        fun selectInterrupted(id: String) {
            actions.showClipboardCompletion(AppCompletion.Clipboard(id, peer.name, reply))
            actions.postFeedback(ActionFeedback(0L, "replacement"))
            val item = actions.interruptedCopies.single()
            repeat(2) { actions.copyInterrupted(item) }
        }
        selectInterrupted("slow")
        selectInterrupted("selected")
        val latest = checkNotNull(actions.feedback)
        assertEquals(FeedbackMessage.PartialText("selected"), latest.message)
        pending.complete(HistoryTextContent.Partial("late fragment"))
        assertSame(latest, actions.feedback)
        assertEquals(listOf("slow", "selected"), reads)
        assertTrue(writes.isEmpty())
        assertTrue(actions.interruptedCopies.isEmpty())
        actions.close()
    }

    @Test
    fun interruptedSwapCopiesShortTextFromMemoryOnlyOnExplicitSelection() {
        val old = RemoteClip.Text("earlier")
        val recent = RemoteClip.Text("newer")
        val writes = mutableListOf<Pair<RemoteClip, Long>>()
        var historyReads = 0
        var swaps = 0
        val actions = session(
            swap = {
                swaps++
                ClipboardReceipt.Received(old, ClipboardWriteResult.NEWER_CLIP)
            },
            copy = { ClipboardReceipt.Received(recent, ClipboardWriteResult.WRITTEN) },
            clipboard = RemoteClipboard { clip, at -> writes += clip to at; ClipboardWriteResult.WRITTEN },
            readIncomingText = { historyReads++; HistoryTextContent.Unavailable },
        )
        actions.start(peer, HomeAction.SWAP)
        val oldEntry = checkNotNull(actions.feedback)
        val oldButton = checkNotNull((oldEntry.message as FeedbackMessage.Clipboard).copyTarget)
        actions.start(peer, HomeAction.COPY)
        val success = checkNotNull(actions.feedback)
        actions.expire(oldEntry)
        actions.copyReceived(oldButton)
        assertSame(success, actions.feedback)
        assertEquals(recent, ((success.message as FeedbackMessage.Clipboard).receipt as ClipboardReceipt.Received).clip)
        actions.expire(success)
        assertNull(actions.feedback)
        val choice = actions.interruptedCopies.single()
        assertEquals(peer.name, choice.peer)
        assertEquals(oldButton.opId, choice.target.opId)
        assertTrue(writes.isEmpty())
        now++
        repeat(2) { actions.copyInterrupted(choice) }
        assertEquals(listOf(old to now), writes)
        assertEquals(0, historyReads)
        assertEquals(1, swaps)
        assertTrue(actions.interruptedCopies.isEmpty())
        assertNull((actions.feedback?.message as FeedbackMessage.Clipboard).copyTarget)
        actions.close()
    }

    @Test
    fun explicitCloseDiscardsOnlyTheCurrentOfferWhileTimeoutKeepsItSilently() {
        val actions = session()
        val pending = ClipboardOutcome.Reply(ClipboardReceipt.Received(
            RemoteClip.File("content://saved", "image/png", "photo.png", 12L),
            ClipboardWriteResult.FAILED,
        ))
        actions.showClipboardCompletion(AppCompletion.Clipboard("a", "Laptop", pending))
        actions.expire(actions.feedback)
        assertNull(actions.feedback)
        val image = actions.interruptedCopies.single()
        assertEquals("Laptop", image.peer)
        actions.showClipboardCompletion(AppCompletion.Clipboard("b", "PC", pending))
        actions.dismiss(actions.feedback)
        assertNull(actions.feedback)
        assertSame(image, actions.interruptedCopies.single())
        actions.close()
        assertTrue(actions.interruptedCopies.isEmpty())
    }

    @Test
    fun lateUnsuccessfulCopyAfterDismissalNeverResurrectsFeedback() {
        val read = CompletableDeferred<HistoryTextContent>()
        val actions = session(
            readIncomingText = { read.await() },
            clipboard = RemoteClipboard { _, _ -> ClipboardWriteResult.NEWER_CLIP },
        )
        val saved = ClipboardOutcome.Reply(ClipboardReceipt.TextReference(ClipboardWriteResult.FAILED, "first…"))
        actions.showClipboardCompletion(AppCompletion.Clipboard("a", "Office", saved))
        val target = checkNotNull((actions.feedback?.message as FeedbackMessage.Clipboard).copyTarget)
        actions.copyReceived(target)
        actions.dismiss(actions.feedback)
        read.complete(HistoryTextContent.Complete("first reply"))
        assertNull(actions.feedback)
        assertEquals("a", actions.interruptedCopies.single().target.opId)
        actions.close()
    }

    @Test
    fun interruptedLargeTextUsesTheOriginalHistoryIdAndNeverCopiesItsPreview() {
        val largeText = "a".repeat(39) + "🌏" + "x".repeat(35_000)
        val read = CompletableDeferred<HistoryTextContent>()
        val reads = mutableListOf<String>()
        val writes = mutableListOf<Pair<RemoteClip, Long>>()
        val actions = session(
            copy = { ClipboardReceipt.Received(RemoteClip.Text(largeText), ClipboardWriteResult.NEWER_CLIP) },
            readIncomingText = { reads += it; read.await() },
            clipboard = RemoteClipboard { clip, at -> writes += clip to at; ClipboardWriteResult.WRITTEN },
        )
        actions.start(peer, HomeAction.COPY)
        val opId = (actions.feedback?.message as FeedbackMessage.Clipboard).opId
        actions.postFeedback(ActionFeedback(0L, "another result"))
        val item = actions.interruptedCopies.single()
        assertEquals(FeedbackCopyTarget(opId, CopySource.HistoryText("a".repeat(39) + "…")), item.target)
        assertTrue(reads.isEmpty())
        val tap = ++now
        repeat(2) { actions.copyInterrupted(item) }
        actions.postFeedback(ActionFeedback(0L, "newest"))
        val newest = actions.feedback
        now++
        read.complete(HistoryTextContent.Complete(largeText))
        assertSame(newest, actions.feedback)
        assertEquals(listOf(opId), reads)
        assertEquals(listOf(RemoteClip.Text(largeText) to tap), writes)
        assertTrue(actions.interruptedCopies.isEmpty())
        actions.close()
    }

    @Test
    fun boundedChoicesRejectEvictedOrReplacedSelectionsEvenWhenTheOperationIdMatches() {
        val actions = session()
        val pending = ClipboardOutcome.Reply(ClipboardReceipt.TextReference(ClipboardWriteResult.FAILED, "preview"))
        fun offer(id: String) {
            actions.showClipboardCompletion(AppCompletion.Clipboard(id, "Device", pending))
            actions.expire(actions.feedback)
        }
        offer("a")
        val stale = actions.interruptedCopies.single()
        offer("a")
        assertEquals(1, actions.interruptedCopies.size)
        actions.copyInterrupted(stale)
        val old = actions.interruptedCopies.single()
        repeat(8) { offer(it.toString()) }
        actions.copyInterrupted(old)
        assertEquals((7 downTo 0).map { it.toString() }, actions.interruptedCopies.map { it.target.opId })
        val eviction = diagnostics.recentEvents().single { it.event == "ui.clipboard.copy_evicted" }
        assertEquals("a", eviction.opId)
        assertTrue("preview" !in eviction.toString())
        assertNull(actions.feedback)
        actions.close()
    }

    @Test
    fun historyCopyRetiresOnlyTheMatchingOfferWithoutChangingAnotherResultsLifetime() {
        val actions = session()
        val pending = ClipboardOutcome.Reply(ClipboardReceipt.TextReference(ClipboardWriteResult.FAILED, "preview"))
        actions.showClipboardCompletion(AppCompletion.Clipboard("first", "Laptop", pending))
        actions.showClipboardCompletion(AppCompletion.Clipboard("second", "Work", pending))
        val active = actions.feedback
        assertEquals(1, actions.review?.copies?.size)
        val stale = actions.interruptedCopies.single()
        actions.onHistoryCopied("first")
        actions.copyInterrupted(stale)
        assertTrue(actions.interruptedCopies.isEmpty())
        assertNull(actions.review)
        assertSame(active, actions.feedback)
        actions.onHistoryCopied("second")
        actions.expire(active)
        assertNull(actions.feedback)
        assertTrue(actions.interruptedCopies.isEmpty())
        actions.close()
    }

    @Test
    fun closingTheMainUiCancelsOutstandingWorkWithoutPostingAnError() {
        var opId: String? = null
        var cancelled = false
        val actions = session(push = {
            opId = currentDiagnosticOpId()
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        })
        actions.start(peer, HomeAction.PUSH)
        actions.close()
        actions.start(peer, HomeAction.COPY)
        assertTrue(cancelled)
        assertNull(actions.runningAction(peer.id))
        assertNull(actions.feedback)
        assertEquals(opId, diagnostics.recentEvents().single { it.event == "ui.device_action.cancelled" }.opId)
    }
}
