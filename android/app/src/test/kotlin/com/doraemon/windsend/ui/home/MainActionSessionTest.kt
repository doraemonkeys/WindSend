package com.doraemon.windsend.ui.home

import com.doraemon.windsend.clipboard.ClipboardActionResult
import com.doraemon.windsend.clipboard.ClipboardReceipt
import com.doraemon.windsend.clipboard.ClipboardReceiver
import com.doraemon.windsend.clipboard.ClipboardRequest
import com.doraemon.windsend.clipboard.CopySource
import com.doraemon.windsend.clipboard.LocalCopy
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.feedback.ClipboardOrigin
import com.doraemon.windsend.feedback.CopyRecovery
import com.doraemon.windsend.feedback.CopyTarget
import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.history.HistoryTextContent
import com.doraemon.windsend.history.IncomingRecord
import com.doraemon.windsend.history.TransferHistoryRecorder
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.OperationFailure
import com.doraemon.windsend.platform.PrimaryClipMetadata
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.RemoteClipboard
import com.doraemon.windsend.platform.publishIfCurrent
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.transfer.DownloadClipboard
import com.doraemon.windsend.transfer.OwnedTransfer
import com.doraemon.windsend.transfer.TransferHandle
import com.doraemon.windsend.transfer.TransferId
import com.doraemon.windsend.ui.feedback.ActionFeedback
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

    private class Window(val actions: MainActionSession, val results: FeedbackSession) {
        fun close() {
            actions.close()
            results.close()
        }
    }

    private fun session(
        copy: suspend (ClipboardRequest) -> ClipboardActionResult.Copy = { error("unexpected copy") },
        push: suspend (String) -> ClipboardActionResult.Push = { error("unexpected push") },
        swap: suspend (ClipboardRequest) -> ClipboardReceipt = { error("unexpected swap") },
        ping: suspend (String) -> Unit = { error("unexpected ping") },
        clipboard: RemoteClipboard = RemoteClipboard { _, _ -> error("unexpected publish") },
        downloads: DownloadClipboard = DownloadClipboard { _, _ -> error("unexpected file publish") },
        readIncomingText: suspend (String) -> HistoryTextContent = { error("unexpected history read") },
    ): Window {
        val results = FeedbackSession(
            diagnostics,
            CopyRecovery(diagnostics, LocalCopy(clipboard, downloads, diagnostics), readIncomingText) { now },
            Dispatchers.Unconfined,
        )
        val actions = MainActionSession(diagnostics, copy, push, swap, ping, results::post, Dispatchers.Unconfined) { now }
        return Window(actions, results)
    }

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
            val window = session(copy = receive, swap = receive)
            val started = now
            window.actions.start(peer, action)
            now++
            assertEquals(action, window.actions.runningAction(peer.id))
            window.actions.start(peer, HomeAction.PULL_SWAP)
            window.actions.start(peer, HomeAction.PUSH)
            assertNull(window.results.feedback)
            reply.complete(ClipboardReceipt.Empty)

            val opId = checkNotNull(context).opId
            assertEquals("home_tap", context?.requestTiming?.entry)
            assertEquals(listOf(ClipboardRequest(peer.id, started)), sent)
            assertNull(window.actions.runningAction(peer.id))
            val origin = if (action == HomeAction.COPY) ClipboardOrigin.Copy(peer.name) else ClipboardOrigin.Swap(peer.name)
            assertEquals(FeedbackMessage.Clipboard(ClipboardReceipt.Empty, opId, origin), window.results.feedback?.message)
            assertEquals(
                listOf("ui.device_action.complete", "ui.device_action.start"),
                diagnostics.recentEvents(query = opId).map { it.event }.sorted(),
            )
            window.close()
        }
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
            ): IncomingRecord? {
                if (direction == HistoryDirection.INCOMING) recorded += text to diagnosticOpId
                return null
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
        val window = session(
            swap = { request ->
                calls++
                receiver.text(request, peer.name, reply.await(), sentText = "local")
            },
            clipboard = clipboard,
        )
        window.actions.start(peer, HomeAction.PULL_SWAP)
        now = localCopyTime + 1
        reply.complete("remote")
        val skipped = checkNotNull(window.results.feedback)
        val message = skipped.message as FeedbackMessage.Clipboard
        val clip = RemoteClip.Text("remote")
        assertEquals(ClipboardReceipt.Received(clip, ClipboardWriteResult.NEWER_CLIP), message.receipt)
        assertEquals(listOf("remote" to message.opId), recorded)
        assertTrue(writes.isEmpty())

        val target = checkNotNull(message.copyTarget)
        window.results.copyReceived(target)
        window.results.copyReceived(target)
        window.results.dismiss(skipped)
        assertEquals(1, calls)
        assertEquals(listOf(clip to now), writes)
        assertEquals(1, diagnostics.recentEvents(query = message.opId).count { it.event == "clipboard.recovery.started" })
        val recovered = window.results.feedback?.message as FeedbackMessage.Clipboard
        assertEquals(ClipboardReceipt.Received(clip, ClipboardWriteResult.WRITTEN), recovered.receipt)
        assertNull(recovered.copyTarget)
        window.close()
    }

    @Test
    fun failureAndTransferHandoffDoNotBlockAnotherDeviceOrEraseItsFeedback() {
        val other = peer.copy(id = "other")
        val wait = CompletableDeferred<Unit>()
        val offline = IOException("offline")
        var releases = 0
        val handle = OwnedTransfer(TransferHandle(TransferId("file"), {}, CompletableDeferred())) { releases++ }
        val window = session(
            ping = { wait.await() },
            copy = { throw offline },
            push = { ClipboardActionResult.Transfer(handle) },
        )
        window.actions.start(other, HomeAction.PING)
        window.actions.start(peer, HomeAction.COPY)
        assertEquals(HomeAction.PING, window.actions.runningAction(other.id))
        assertNull(window.actions.runningAction(peer.id))
        val failure = window.results.feedback?.message as FeedbackMessage.Failed
        assertEquals(OperationFailure.from(offline), failure.reason)
        val failedEvent = diagnostics.recentEvents().single { it.event == "ui.device_action.failed" }
        assertEquals(failedEvent.opId, failure.opId)
        assertEquals("IOException", failedEvent.fields["errorType"])
        assertEquals("offline", failedEvent.fields["errorMessage"])
        wait.complete(Unit)
        val ping = window.results.feedback
        assertEquals(FeedbackMessage.Ping(other.name), ping?.message)
        window.actions.start(peer, HomeAction.PUSH)
        assertNull(window.actions.runningAction(peer.id))
        assertEquals(1, releases)
        assertSame(ping, window.results.feedback)
        window.close()
    }

    @Test
    fun interruptedSwapCopiesShortTextFromMemoryOnlyOnExplicitSelection() {
        val old = RemoteClip.Text("earlier")
        val recent = RemoteClip.Text("newer")
        val writes = mutableListOf<Pair<RemoteClip, Long>>()
        var historyReads = 0
        var swaps = 0
        val window = session(
            swap = {
                swaps++
                ClipboardReceipt.Received(old, ClipboardWriteResult.NEWER_CLIP)
            },
            copy = { ClipboardReceipt.Received(recent, ClipboardWriteResult.WRITTEN) },
            clipboard = RemoteClipboard { clip, at -> writes += clip to at; ClipboardWriteResult.WRITTEN },
            readIncomingText = { historyReads++; HistoryTextContent.Unavailable },
        )
        window.actions.start(peer, HomeAction.SWAP)
        val oldEntry = checkNotNull(window.results.feedback)
        val oldButton = checkNotNull((oldEntry.message as FeedbackMessage.Clipboard).copyTarget)
        window.actions.start(peer, HomeAction.COPY)
        val success = checkNotNull(window.results.feedback)
        window.results.expire(oldEntry)
        window.results.copyReceived(oldButton)
        assertSame(success, window.results.feedback)
        assertEquals(recent, ((success.message as FeedbackMessage.Clipboard).receipt as ClipboardReceipt.Received).clip)
        window.results.expire(success)
        assertNull(window.results.feedback)
        val choice = window.results.interruptedCopies.single()
        assertEquals(peer.name, choice.peer)
        assertEquals(oldButton.opId, choice.target.opId)
        assertTrue(writes.isEmpty())
        now++
        repeat(2) { window.results.copyInterrupted(choice) }
        assertEquals(listOf(old to now), writes)
        assertEquals(0, historyReads)
        assertEquals(1, swaps)
        assertTrue(window.results.interruptedCopies.isEmpty())
        assertNull((window.results.feedback?.message as FeedbackMessage.Clipboard).copyTarget)
        window.close()
    }

    @Test
    fun interruptedLargeTextUsesTheOriginalHistoryIdAndNeverCopiesItsPreview() {
        val largeText = "a".repeat(39) + "🌏" + "x".repeat(35_000)
        val read = CompletableDeferred<HistoryTextContent>()
        val reads = mutableListOf<String>()
        val writes = mutableListOf<Pair<RemoteClip, Long>>()
        val window = session(
            copy = { ClipboardReceipt.Received(RemoteClip.Text(largeText), ClipboardWriteResult.NEWER_CLIP) },
            readIncomingText = { reads += it; read.await() },
            clipboard = RemoteClipboard { clip, at -> writes += clip to at; ClipboardWriteResult.WRITTEN },
        )
        window.actions.start(peer, HomeAction.COPY)
        val opId = (window.results.feedback?.message as FeedbackMessage.Clipboard).opId
        window.results.postFeedback(ActionFeedback(0L, "another result"))
        val item = window.results.interruptedCopies.single()
        assertEquals(CopyTarget(opId, CopySource.HistoryText("a".repeat(39) + "…")), item.target)
        assertTrue(reads.isEmpty())
        val tap = ++now
        repeat(2) { window.results.copyInterrupted(item) }
        window.results.postFeedback(ActionFeedback(0L, "newest"))
        val newest = window.results.feedback
        now++
        read.complete(HistoryTextContent.Complete(largeText))
        assertSame(newest, window.results.feedback)
        assertEquals(listOf(opId), reads)
        assertEquals(listOf(RemoteClip.Text(largeText) to tap), writes)
        assertTrue(window.results.interruptedCopies.isEmpty())
        window.close()
    }

    @Test
    fun closingTheMainUiCancelsOutstandingWorkWithoutPostingAnError() {
        var opId: String? = null
        var cancelled = false
        val window = session(push = {
            opId = currentDiagnosticOpId()
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        })
        window.actions.start(peer, HomeAction.PUSH)
        window.close()
        window.actions.start(peer, HomeAction.COPY)
        assertTrue(cancelled)
        assertNull(window.actions.runningAction(peer.id))
        assertNull(window.results.feedback)
        assertEquals(opId, diagnostics.recentEvents().single { it.event == "ui.device_action.cancelled" }.opId)
    }
}
