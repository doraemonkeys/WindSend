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
    ) = MainActionSession(
        diagnostics, copy, push, swap, ping, clipboard, Dispatchers.Unconfined,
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
            val swapPeer = peer.name.takeUnless { action == HomeAction.COPY }
            assertEquals(FeedbackMessage.Clipboard(ClipboardReceipt.Empty, opId, swapPeer), actions.feedback?.message)
            assertEquals(
                listOf("ui.device_action.complete", "ui.device_action.start"),
                diagnostics.recentEvents(query = opId).map { it.event }.sorted(),
            )
            actions.close()
        }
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
        val handle = TransferHandle(TransferId("file"), {}, CompletableDeferred())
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
        assertSame(ping, actions.feedback)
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
