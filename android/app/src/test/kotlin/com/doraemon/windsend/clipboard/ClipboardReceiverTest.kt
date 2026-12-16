package com.doraemon.windsend.clipboard

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.history.HistoryUriAccess
import com.doraemon.windsend.history.IncomingRecord
import com.doraemon.windsend.history.TransferHistoryRecorder
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.PrimaryClipMetadata
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.RemoteClipboard
import com.doraemon.windsend.platform.publishIfCurrent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ClipboardReceiverTest {
    private val request = ClipboardRequest("device", requestedAtMillis = 100)
    private val image = RemoteClip.File("content://pictures/1", "image/png", "saved.png", 1)
    private val diagnostics = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.DEBUG)
    private val events = mutableListOf<String>()
    private val history = object : TransferHistoryRecorder by TransferHistoryRecorder.NoOp {
        override fun recordTextAsync(
            direction: HistoryDirection,
            peerDeviceId: String,
            peerDeviceName: String,
            text: String,
            diagnosticOpId: String?,
        ): IncomingRecord? {
            assertPeer(direction, peerDeviceId, peerDeviceName, diagnosticOpId)
            events += "history:$text"
            return null
        }

        override fun recordClipboardImageAsync(
            direction: HistoryDirection,
            peerDeviceId: String,
            peerDeviceName: String,
            fileName: String,
            sizeBytes: Long,
            mimeType: String,
            locationUri: String?,
            uriAccess: HistoryUriAccess,
            diagnosticOpId: String?,
        ): IncomingRecord? {
            assertPeer(direction, peerDeviceId, peerDeviceName, diagnosticOpId)
            assertEquals(HistoryUriAccess.PERSISTENT, uriAccess)
            assertEquals(image, RemoteClip.File(checkNotNull(locationUri), mimeType, fileName, sizeBytes))
            events += "history:image"
            return null
        }
    }

    private fun assertPeer(direction: HistoryDirection, id: String, name: String, opId: String?) {
        assertEquals(HistoryDirection.INCOMING, direction)
        assertEquals(request.deviceId, id)
        assertEquals("peer", name)
        assertEquals("op", opId)
    }

    @Test
    fun copyAndSwapRecordRemoteTextBeforeTheSameGuardedWrite() = runBlocking(DiagnosticOperationContext("op")) {
        for (sent in listOf(null, "local")) {
            for (outcome in ClipboardWriteResult.entries) {
                events.clear()
                val receiver = ClipboardReceiver(RemoteClipboard { clip, started ->
                    assertEquals(request.requestedAtMillis, started)
                    assertEquals(RemoteClip.Text("remote"), clip)
                    events += "publish"
                    outcome
                }, lazyOf(history), diagnostics) { _, _ -> error("unexpected image storage") }

                val result = receiver.text(request, "peer", "remote", sent)
                assertEquals(ClipboardReceipt.Received(RemoteClip.Text("remote"), outcome), result)
                assertEquals(listOf("history:remote", "publish"), events)
            }
        }
    }

    @Test
    fun clipboardCanChangeDuringStorageWithoutLosingTheImageOrPublishingIt() =
        runBlocking(DiagnosticOperationContext("op")) {
            var metadata: PrimaryClipMetadata = PrimaryClipMetadata.Empty
            val receiver = ClipboardReceiver(RemoteClipboard { clip, started ->
                assertEquals(image, clip)
                assertEquals(request.requestedAtMillis, started)
                events += "check"
                metadata.publishIfCurrent(started) { error("overwrote the newer clip") }
            }, lazyOf(history), diagnostics) { _, _ ->
                events += "save"
                metadata = PrimaryClipMetadata.Timestamped(request.requestedAtMillis + 1)
                image
            }
            val result = receiver.image(request, "peer", "incoming.png", byteArrayOf(1))
            assertEquals(ClipboardReceipt.Received(image, ClipboardWriteResult.NEWER_CLIP), result)
            assertEquals(listOf("save", "history:image", "check"), events)
        }

    @Test
    fun emptyAndEchoedRepliesDoNotWriteOrInitializeHistory() = runBlocking(DiagnosticOperationContext("op")) {
        val receiver = ClipboardReceiver(
            RemoteClipboard { _, _ -> error("unexpected clipboard access") },
            lazy { error("unexpected history initialization") },
            diagnostics,
        ) { _, _ -> error("unexpected image storage") }

        assertEquals(ClipboardReceipt.Empty, receiver.text(request, "peer", ""))
        assertEquals(ClipboardReceipt.Empty, receiver.text(request, "peer", "", "local"))
        assertEquals(ClipboardReceipt.Empty, receiver.image(request, "peer", "empty.png", byteArrayOf()))
        assertEquals(ClipboardReceipt.Echo("same"), receiver.text(request, "peer", "same", "same"))
        val reasons = diagnostics.recentEvents(query = "op").map { it.fields["reason"] }
        assertEquals(listOf("ECHO", "EMPTY", "EMPTY", "EMPTY"), reasons.sortedBy { it })
    }

    @Test
    fun cancellationAfterSavingIsNotConvertedToAWriteFailure() {
        val receiver = ClipboardReceiver(
            RemoteClipboard { _, _ -> throw CancellationException() },
            lazyOf(history),
            diagnostics,
        ) { _, _ -> image }
        assertThrows(CancellationException::class.java) {
            runBlocking(DiagnosticOperationContext("op")) {
                receiver.image(request, "peer", "incoming.png", byteArrayOf(1))
            }
        }
        assertEquals(listOf("history:image"), events)
    }
}
