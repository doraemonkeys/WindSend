package com.doraemon.windsend.ui.home

import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.history.TransferHistoryRecorder
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.PrimaryClipMetadata
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.RemoteClipboard
import com.doraemon.windsend.platform.publishIfCurrent
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.runtime.AppCompletion
import com.doraemon.windsend.runtime.ClipboardActionResult
import com.doraemon.windsend.runtime.ClipboardOutcome
import com.doraemon.windsend.runtime.ClipboardReceipt
import com.doraemon.windsend.runtime.ClipboardReceiver
import com.doraemon.windsend.runtime.ClipboardRequest
import com.doraemon.windsend.transfer.OwnedTransfer
import com.doraemon.windsend.transfer.TransferHandle
import com.doraemon.windsend.transfer.TransferId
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
        readIncomingText: suspend (String) -> String? = { error("unexpected history read") },
    ) = MainActionSession(
        diagnostics, copy, push, swap, ping, clipboard, readIncomingText, Dispatchers.Unconfined,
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
            val origin = if (action == HomeAction.COPY) ClipboardOrigin.Copy else ClipboardOrigin.Swap(peer.name)
            assertEquals(FeedbackMessage.Clipboard(ClipboardReceipt.Empty, opId, origin), actions.feedback?.message)
            assertEquals(
                listOf("ui.device_action.complete", "ui.device_action.start"),
                diagnostics.recentEvents(query = opId).map { it.event }.sorted(),
            )
            actions.close()
        }
    }

    private fun MainActionSession.showClipboardCompletion(completion: AppCompletion.Clipboard) {
        showCompletions(listOf(completion)) { error("unexpected file") }
    }

    @Test
    fun oneBatchReportsEarlierFailuresAndKeepsOnlyOutstandingCopiesBehindTheNewestResult() {
        val actions = session()
        val archived = ClipboardOutcome.Received(ClipboardReceipt.StoredText(ClipboardWriteResult.NEWER_CLIP))
        val batch = listOf(
            AppCompletion.Clipboard("a", peer.name, archived),
            AppCompletion.Clipboard("b", peer.name, ClipboardOutcome.Error(IOException("offline"))),
            AppCompletion.Clipboard("c", peer.name, archived),
            AppCompletion.Clipboard("d", peer.name, ClipboardOutcome.Pushed),
        )
        actions.showCompletions(batch) { error("unexpected file") }
        assertEquals(FeedbackMessage.Pushed(peer.name), actions.feedback?.message)
        assertEquals(EarlierResults(count = 3, failures = 1), actions.feedback?.earlier)
        for (expected in listOf("c", "a")) {
            actions.dismiss(actions.feedback)
            assertEquals(expected, (actions.feedback?.message as FeedbackMessage.Clipboard).opId)
            assertNull(actions.feedback?.earlier)
        }
        actions.dismiss(actions.feedback)
        assertNull(actions.feedback)
        actions.close()
    }

    @Test
    fun inFlightRecoveryCannotDismissOrReplaceANewerResult() {
        val read = CompletableDeferred<String>()
        var reads = 0
        val actions = session(
            readIncomingText = { reads++; read.await() },
            clipboard = RemoteClipboard { _, _ -> ClipboardWriteResult.NEWER_CLIP },
        )
        val archived = ClipboardOutcome.Received(ClipboardReceipt.StoredText(ClipboardWriteResult.UNVERIFIED_CLIP))
        actions.showClipboardCompletion(AppCompletion.Clipboard("a", peer.name, archived))
        val target = checkNotNull((actions.feedback?.message as FeedbackMessage.Clipboard).copyTarget)
        repeat(2) { actions.copyReceived(target) }
        actions.postFeedback(ActionFeedback(0L, "newer"))
        val latest = actions.feedback
        read.complete("text")
        assertEquals(1, reads)
        assertSame(latest, actions.feedback)
        actions.dismiss(latest)
        assertEquals("a", (actions.feedback?.message as FeedbackMessage.Clipboard).opId)
        actions.dismiss(actions.feedback)
        assertNull(actions.feedback)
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
        actions.showClipboardCompletion(AppCompletion.Clipboard("shortcut", peer.name, ClipboardOutcome.Received(receipt)))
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
        assertSame(offline, failure.error)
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
    fun newestTransferReplacesOldHintAndRestoresOnlyInterruptedCopy() {
        val actions = session()
        actions.postFeedback(ActionFeedback(0L, "clipboard empty"))
        actions.postFeedback(ActionFeedback(0L, "file failed", isError = true))
        assertEquals("file failed", (actions.feedback?.message as FeedbackMessage.Ready).feedback.message)
        actions.dismiss(actions.feedback)
        assertNull(actions.feedback)

        val receipt = ClipboardReceipt.Received(RemoteClip.Text("saved"), ClipboardWriteResult.NEWER_CLIP)
        actions.showClipboardCompletion(AppCompletion.Clipboard("a", peer.name, ClipboardOutcome.Received(receipt)))
        val skipped = checkNotNull(actions.feedback)
        actions.postFeedback(ActionFeedback(0L, "latest download"))
        val newest = actions.feedback
        actions.dismiss(skipped)
        assertSame(newest, actions.feedback)
        actions.dismiss(newest)
        val restored = checkNotNull(actions.feedback)
        assertEquals(skipped.message, restored.message)
        assertTrue(restored.id > skipped.id)
        actions.dismiss(restored)
        assertNull(actions.feedback)
        actions.close()
    }

    @Test
    fun recoveryReadsHistoryOnlyOnExplicitTapAndKeepsTapTimeAcrossDiskIo() {
        val reads = mutableListOf<String>()
        val writes = mutableListOf<Pair<RemoteClip, Long>>()
        val actions = session(
            readIncomingText = { id -> reads += id; now++; if (id == "saved") "exact text" else null },
            clipboard = RemoteClipboard { clip, at -> writes += clip to at; ClipboardWriteResult.WRITTEN },
        )
        val archived = ClipboardOutcome.Received(ClipboardReceipt.StoredText(ClipboardWriteResult.UNVERIFIED_CLIP))
        fun request(id: String) {
            actions.showClipboardCompletion(AppCompletion.Clipboard(id, "Laptop", archived))
            val copy = (actions.feedback?.message as FeedbackMessage.Clipboard).copyTarget
            assertEquals(FeedbackCopyTarget.StoredText(id), copy)
            assertTrue(id !in reads)
            actions.copyReceived(checkNotNull(copy))
        }
        val gesture = now
        request("saved")
        request("expired")
        assertEquals(listOf("saved", "expired"), reads)
        assertEquals(listOf(RemoteClip.Text("exact text") to gesture), writes)
        assertEquals(FeedbackMessage.TextUnavailable, actions.feedback?.message)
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
