package com.doraemon.windsend.sync

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.history.HistoryFileItem
import com.doraemon.windsend.history.HistoryUriAccess
import com.doraemon.windsend.history.TransferHistoryRecorder
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.sync.ClipboardObservationSource
import com.doraemon.windsend.protocol.sync.ClipboardPayload
import com.doraemon.windsend.protocol.sync.ClipboardPayloadCodec
import com.doraemon.windsend.protocol.sync.ClipboardPayloadKind
import com.doraemon.windsend.protocol.sync.ClipboardSyncSessionConfig
import com.doraemon.windsend.protocol.sync.ClipboardSyncTransport
import com.doraemon.windsend.protocol.sync.SubscribeAccepted
import com.doraemon.windsend.protocol.sync.SyncCapabilities
import com.doraemon.windsend.protocol.sync.SyncCloseCode
import com.doraemon.windsend.protocol.sync.SyncFrame
import com.doraemon.windsend.protocol.sync.SyncFrameHead
import com.doraemon.windsend.protocol.sync.SyncHtmlMode
import com.doraemon.windsend.protocol.sync.TextBundle
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class ClipboardSyncControllerTest {
    private class FakeTransport : ClipboardSyncTransport {
        override val mode: ConnectionMode = ConnectionMode.DIRECT
        override val sniHost: String = "mock-desktop"
        val inbound = Channel<SyncFrame?>(Channel.UNLIMITED)
        val outbound = Channel<SyncFrame>(Channel.UNLIMITED)
        @Volatile var isClosed: Boolean = false

        override suspend fun readFrame(maxBodyBytes: Int, onReadProgress: () -> Unit): SyncFrame? {
            if (isClosed) return null
            return try {
                inbound.receive()
            } catch (_: Throwable) {
                null
            }
        }

        override suspend fun writeFrame(frame: SyncFrame) {
            if (isClosed) throw ProtocolException.NetworkUnreachable("closed")
            outbound.send(frame)
        }

        override fun close() {
            if (!isClosed) {
                isClosed = true
                inbound.close()
            }
        }
    }

    private class RecordingHistory : TransferHistoryRecorder {
        val textRecords = CopyOnWriteArrayList<Pair<HistoryDirection, String>>()
        override fun recordTextAsync(
            direction: HistoryDirection,
            peerDeviceId: String,
            peerDeviceName: String,
            text: String,
            diagnosticOpId: String?,
        ) {
            textRecords.add(direction to text)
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
        ) = Unit

        override fun recordFileTransferAsync(
            direction: HistoryDirection,
            peerDeviceId: String,
            peerDeviceName: String,
            items: List<HistoryFileItem>,
            totalBytes: Long,
            totalFileCount: Int,
            totalDirectoryCount: Int,
            diagnosticOpId: String?,
        ) = Unit
    }

    private val testDevice = DeviceProfile(
        id = "dev-desktop",
        name = "WorkPC",
        ip = "192.168.1.50",
        port = 6779,
        secretKeyHex = "00112233445566778899aabbccddeeff",
        trustedCertificatePem = "",
    )

    private val fastConfig = ClipboardSyncSessionConfig(
        reconnectBackoffMs = listOf(10L),
        reconnectJitterRatio = 0.0,
        subscribeAckTimeoutMs = 2_000L,
        heartbeatIdleMs = 60_000L,
        peerSilenceTimeoutMs = 60_000L,
        livenessTickMs = 20L,
        closeFlushTimeoutMs = 300L,
    )

    @Test
    fun `primes baseline without leaking preexisting clipboard catches up on resume and suppresses timeline copy echo`() =
        runBlocking {
            val transport = FakeTransport()
            val clipboard = FakeClipboard()
            val history = RecordingHistory()

            val controller = ClipboardSyncController(
                initialDevice = testDevice,
                parentScope = this,
                localAdapter = clipboard.adapter(),
                transportConnectorFactory = { { transport } },
                historyRecorder = history,
                diagnostics = DiagnosticRecorder(),
                sessionConfig = fastConfig,
                mainDispatcher = Dispatchers.Unconfined,
            )

            controller.startIfNeeded()
            controller.onScreenResumed()

            val subFrame = withTimeout(2_000L) { transport.outbound.receive() }
            val sessionId = (subFrame.head as SyncFrameHead.Subscribe).request.sessionId
            transport.inbound.send(
                SyncFrame.headOnly(
                    SyncFrameHead.SubscribeAck(
                        version = 1,
                        sessionId = sessionId,
                        accepted = SubscribeAccepted.Start("tok-1"),
                        capabilities = SyncCapabilities.defaultV1(),
                    ),
                ),
            )
            withTimeout(2_000L) { controller.uiState.first { it.phase == ClipboardSyncUiPhase.ACTIVE } }

            // Pre-existing clipboard must NOT have been auto-pushed.
            assertTrue(transport.outbound.tryReceive().isFailure)
            assertEquals(1, clipboard.watcherAttachCount.get())

            // Simulate desktop sending a remote text event -> applied locally WITHOUT echoing back.
            val remoteBody = ClipboardPayloadCodec.encodeBody(ClipboardPayload.Text(TextBundle("from-desktop")))
            transport.inbound.send(
                SyncFrame(
                    head = SyncFrameHead.Event(1L, ClipboardPayloadKind.TEXT_BUNDLE, remoteBody.size),
                    body = remoteBody,
                ),
            )
            val ack = withTimeout(2_000L) { transport.outbound.receive() }
            assertEquals(SyncFrameHead.Ack(1L), ack.head)
            assertTrue(transport.outbound.tryReceive().isFailure)

            val incomingItem = withTimeout(2_000L) {
                controller.uiState.first { state ->
                    state.timeline.any { it is ClipboardSyncTimelineItem.EventItem && !it.isOutgoing }
                }
            }.timeline.filterIsInstance<ClipboardSyncTimelineItem.EventItem>().single()

            // Copying the bubble back to clipboard must NOT echo back to desktop.
            assertTrue(controller.copyTimelineItem(incomingItem))
            assertTrue(transport.outbound.tryReceive().isFailure)

            // Pause screen -> copy new text in another app -> resume screen triggers catch-up!
            controller.onScreenPaused()
            withTimeout(2_000L) {
                while (clipboard.watcherDetachCount.get() < 1) {
                    delay(5L)
                }
            }
            clipboard.currentText = "copied-in-browser"
            controller.onScreenResumed()

            val catchUpEvent = withTimeout(2_000L) { transport.outbound.receive() }
            val catchUpHead = catchUpEvent.head as SyncFrameHead.Event
            assertEquals(1L, catchUpHead.eventId)
            val decoded = ClipboardPayloadCodec.decodeBody(catchUpHead.payloadKind, catchUpEvent.body)
            assertEquals("copied-in-browser", (decoded as ClipboardPayload.Text).bundle.plainText)

            assertTrue(history.textRecords.contains(HistoryDirection.INCOMING to "from-desktop"))
            assertTrue(history.textRecords.contains(HistoryDirection.OUTGOING to "copied-in-browser"))

            controller.dispose()
        }

    @Test
    fun `round trip through history skips another peers clipboard but forwards a later identical external copy`() =
        runBlocking {
            val transport = FakeTransport()
            val clipboard = FakeClipboard()
            val diagnostics = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.DEBUG)
            val controller = ClipboardSyncController(
                initialDevice = testDevice,
                parentScope = this,
                localAdapter = clipboard.adapter(),
                transportConnectorFactory = { { transport } },
                diagnostics = diagnostics,
                sessionConfig = fastConfig,
                mainDispatcher = Dispatchers.Unconfined,
            )
            try {
                controller.startIfNeeded()
                controller.onScreenResumed()
                val subscription = withTimeout(2_000L) { transport.outbound.receive().head as SyncFrameHead.Subscribe }
                val sessionId = subscription.request.sessionId
                transport.inbound.send(
                    SyncFrame.headOnly(
                        SyncFrameHead.SubscribeAck(
                            version = 1,
                            sessionId = sessionId,
                            accepted = SubscribeAccepted.Start("sync-A"),
                            capabilities = SyncCapabilities.defaultV1(),
                        ),
                    ),
                )
                withTimeout(2_000L) { controller.uiState.first { it.phase == ClipboardSyncUiPhase.ACTIVE } }

                controller.onScreenPaused()
                withTimeout(2_000L) { while (clipboard.watcherDetachCount.get() < 1) delay(5L) }
                clipboard.writeText("WindSend", "from B")
                controller.startIfNeeded()
                controller.onScreenResumed()
                withTimeout(2_000L) {
                    while (diagnostics.recentEvents().none { it.event == "sync.capture.skipped_app_write" }) delay(5L)
                }
                assertEquals(sessionId, controller.uiState.value.sessionId)
                assertTrue(transport.outbound.tryReceive().isFailure)

                controller.onScreenPaused()
                withTimeout(2_000L) { while (clipboard.watcherDetachCount.get() < 2) delay(5L) }
                clipboard.currentText = "from B"
                controller.onScreenResumed()
                val event = withTimeout(2_000L) { transport.outbound.receive() }
                val head = event.head as SyncFrameHead.Event
                assertEquals(1L, head.eventId)
                val payload = ClipboardPayloadCodec.decodeBody(head.payloadKind, event.body)
                assertEquals(ClipboardPayload.Text(TextBundle("from B")), payload)

                controller.toggleRunning(false)
                withTimeout(2_000L) { controller.uiState.first { it.isPausedByUser } }
                controller.onScreenPaused()
                controller.startIfNeeded()
                controller.onScreenResumed()
                assertEquals(ClipboardSyncUiPhase.PAUSED, controller.uiState.value.phase)
                assertEquals(ManualClipboardPushOutcome.SessionNotRunning, controller.sendCurrentClipboard())
            } finally {
                controller.dispose()
                diagnostics.close()
            }
        }

    @Test
    fun `auto recovers with fresh session when expired while backgrounded`() = runBlocking {
        val firstTransport = FakeTransport()
        val secondTransport = FakeTransport()
        val connects = AtomicInteger(0)
        val clipboard = FakeClipboard()

        val controller = ClipboardSyncController(
            initialDevice = testDevice,
            parentScope = this,
            localAdapter = clipboard.adapter(),
            transportConnectorFactory = {
                { if (connects.getAndIncrement() == 0) firstTransport else secondTransport }
            },
            diagnostics = DiagnosticRecorder(),
            sessionConfig = fastConfig,
            mainDispatcher = Dispatchers.Unconfined,
        )

        controller.startIfNeeded()
        controller.onScreenResumed()

        val firstSub = withTimeout(2_000L) { firstTransport.outbound.receive() }
        val firstSessionId = (firstSub.head as SyncFrameHead.Subscribe).request.sessionId
        firstTransport.inbound.send(
            SyncFrame.headOnly(
                SyncFrameHead.SubscribeAck(
                    version = 1,
                    sessionId = firstSessionId,
                    accepted = SubscribeAccepted.Start("tok-1"),
                    capabilities = SyncCapabilities.defaultV1(),
                ),
            ),
        )
        withTimeout(2_000L) { controller.uiState.first { it.phase == ClipboardSyncUiPhase.ACTIVE } }

        // User backgrounds app, desktop session TTL expires.
        controller.onScreenPaused()
        firstTransport.inbound.send(SyncFrame.headOnly(SyncFrameHead.Close(SyncCloseCode.SESSION_EXPIRED)))
        withTimeout(2_000L) { controller.uiState.first { it.phase == ClipboardSyncUiPhase.CLOSED } }

        // User returns to foreground -> controller automatically starts a fresh sessionId.
        controller.onScreenResumed()
        val secondSub = withTimeout(2_000L) { secondTransport.outbound.receive() }
        val secondSessionId = (secondSub.head as SyncFrameHead.Subscribe).request.sessionId
        assertFalse(firstSessionId == secondSessionId)

        secondTransport.inbound.send(
            SyncFrame.headOnly(
                SyncFrameHead.SubscribeAck(
                    version = 1,
                    sessionId = secondSessionId,
                    accepted = SubscribeAccepted.Start("tok-2"),
                    capabilities = SyncCapabilities.defaultV1(),
                ),
            ),
        )
        withTimeout(2_000L) {
            controller.uiState.first { it.phase == ClipboardSyncUiPhase.ACTIVE && it.sessionId == secondSessionId }
        }

        controller.dispose()
    }

    @Test
    fun `timeline policy enforces item count and evicts oldest image bytes when memory cap exceeded`() {
        var timeline: List<ClipboardSyncTimelineItem> = emptyList()
        val img1 = ClipboardSyncTimelineItem.EventItem(
            id = "img-1",
            createdAtEpochMs = 1L,
            direction = SyncEventDirection.INCOMING,
            payload = ClipboardPayload.ImagePng(ByteArray(1024) { 1 }),
            isImage = true,
            byteSize = 1024,
        )
        val img2 = ClipboardSyncTimelineItem.EventItem(
            id = "img-2",
            createdAtEpochMs = 2L,
            direction = SyncEventDirection.INCOMING,
            payload = ClipboardPayload.ImagePng(ByteArray(1024) { 2 }),
            isImage = true,
            byteSize = 1024,
        )

        timeline = ClipboardSyncTimelinePolicy.appendBounded(timeline, img1, maxItems = 10, maxImageBytes = 1500)
        timeline = ClipboardSyncTimelinePolicy.appendBounded(timeline, img2, maxItems = 10, maxImageBytes = 1500)

        val first = timeline[0] as ClipboardSyncTimelineItem.EventItem
        val second = timeline[1] as ClipboardSyncTimelineItem.EventItem
        assertNull(first.payload)
        assertTrue(first.imageEvictedFromMemory)
        assertEquals(1024, first.byteSize)
        assertTrue(second.payload is ClipboardPayload.ImagePng)
        assertFalse(second.imageEvictedFromMemory)
    }

    @Test
    fun `android sync adapter avoids payload reads on open and remote writes`() = runBlocking {
        val clipboard = FakeClipboard()
        var watcherFiredCount = 0
        val adapter = clipboard.adapter()
        val unsub = adapter.observeForegroundChanges { watcherFiredCount++ }

        adapter.primeBaseline(maxImageBytes = 1024)
        assertEquals(0, clipboard.reads)

        // The platform listener may fire before writeText returns.
        val applied = adapter.applyRemotePayload(
            ClipboardPayload.Text(TextBundle("from-peer")),
            SyncHtmlMode.FULL,
        )
        assertTrue(applied is RemoteClipboardApplyOutcome.Applied)
        assertEquals(0, watcherFiredCount)
        assertEquals(0, clipboard.reads)

        // A delayed callback still observes the original app marker.
        val unchanged = adapter.captureLocalChange(
            source = ClipboardObservationSource.FOREGROUND_CATCH_UP,
            maxImageBytes = 1024,
        )
        assertTrue(unchanged is LocalClipboardCapture.AppWrite)
        assertEquals(0, clipboard.reads)

        // New copy advances ClipDescription timestamp -> reads primaryClip once and emits.
        clipboard.currentText = "fresh-copy"
        val changed = adapter.captureLocalChange(
            source = ClipboardObservationSource.FOREGROUND_CATCH_UP,
            maxImageBytes = 1024,
        )
        assertTrue(changed is LocalClipboardCapture.Captured)
        assertEquals(1, clipboard.reads)
        assertEquals(
            "fresh-copy",
            ((changed as LocalClipboardCapture.Captured).snapshot.payload as ClipboardPayload.Text).bundle.plainText,
        )

        // Explicit manual send bypasses timestamp cache.
        val manual = adapter.captureLocalChange(
            source = ClipboardObservationSource.MANUAL_CLIPBOARD_PUSH,
            maxImageBytes = 1024,
        )
        assertTrue(manual is LocalClipboardCapture.Captured)
        assertEquals(2, clipboard.reads)
        unsub()
    }

    @Test
    fun `defers android 10 catch-up until window focus arrives and handles split-screen focus cycle without leaking baseline`() =
        runBlocking {
            val transport = FakeTransport()
            val clipboard = FakeClipboard()
            val controller = ClipboardSyncController(
                initialDevice = testDevice,
                parentScope = this,
                localAdapter = clipboard.adapter(),
                transportConnectorFactory = { { transport } },
                diagnostics = DiagnosticRecorder(),
                sessionConfig = fastConfig,
                mainDispatcher = Dispatchers.Unconfined,
            )

            // 1. Initial entry while a dialog window is still dismissing (unfocused -> focused):
            //    must prime baseline WITHOUT pushing preexisting clipboard text.
            clipboard.currentText = null // Simulates Android 10+ unfocused empty read during dialog close
            controller.startIfNeeded()
            controller.onScreenResumed(hasWindowFocus = false)
            controller.onWindowFocusChanged(false)

            val subFrame = withTimeout(2_000L) { transport.outbound.receive() }
            val sessionId = (subFrame.head as SyncFrameHead.Subscribe).request.sessionId
            transport.inbound.send(
                SyncFrame.headOnly(
                    SyncFrameHead.SubscribeAck(
                        version = 1,
                        sessionId = sessionId,
                        accepted = SubscribeAccepted.Start("tok-1"),
                        capabilities = SyncCapabilities.defaultV1(),
                    ),
                ),
            )
            withTimeout(2_000L) { controller.uiState.first { it.phase == ClipboardSyncUiPhase.ACTIVE } }

            // Window focus arrives for the first time with pre-existing password on clipboard: must NOT emit.
            clipboard.currentText = "existing-password"
            controller.onWindowFocusChanged(true)
            kotlinx.coroutines.delay(30L)
            assertTrue("Initial window focus must prime baseline without leaking clipboard", transport.outbound.tryReceive().isFailure)

            // 2. App switch (ON_PAUSE -> copy in Chrome -> ON_RESUME unfocused -> window focus gained).
            controller.onScreenPaused()
            clipboard.currentText = null // Simulates Android 10+ blocking primaryClip during ON_RESUME
            controller.onScreenResumed(hasWindowFocus = false)
            kotlinx.coroutines.delay(30L)
            assertTrue("Unfocused ON_RESUME must defer catch-up", transport.outbound.tryReceive().isFailure)

            // Window focus arrives -> primaryClip is now readable and catches up!
            clipboard.currentText = "copied-from-chrome"
            controller.onWindowFocusChanged(true)
            val resumeEvent = withTimeout(2_000L) { transport.outbound.receive() }
            val resumeDecoded = ClipboardPayloadCodec.decodeBody(
                (resumeEvent.head as SyncFrameHead.Event).payloadKind,
                resumeEvent.body,
            ) as ClipboardPayload.Text
            assertEquals("copied-from-chrome", resumeDecoded.bundle.plainText)

            // 3. Split-screen focus loss/gain without ON_PAUSE -> still catches up!
            controller.onWindowFocusChanged(false)
            clipboard.currentText = "copied-in-split-screen"
            controller.onWindowFocusChanged(true)
            val splitEvent = withTimeout(2_000L) { transport.outbound.receive() }
            val splitDecoded = ClipboardPayloadCodec.decodeBody(
                (splitEvent.head as SyncFrameHead.Event).payloadKind,
                splitEvent.body,
            ) as ClipboardPayload.Text
            assertEquals("copied-in-split-screen", splitDecoded.bundle.plainText)

            controller.dispose()
        }

    @Test
    fun `android sync adapter reports failure cleanly when clipboard bridge rejects oversized text`() = runBlocking {
        val adapter = FakeClipboard().apply { acceptWrites = false }.adapter()
        val applyOutcome = adapter.applyRemotePayload(
            ClipboardPayload.Text(TextBundle("oversized")),
            SyncHtmlMode.FULL,
        )
        assertTrue(applyOutcome is RemoteClipboardApplyOutcome.Failed)
        assertFalse(adapter.mirrorManualTextSuppressed("oversized"))
        assertFalse(adapter.copyTimelinePayloadSuppressed(ClipboardPayload.Text(TextBundle("oversized"))))
    }

    @Test
    fun `sendManualText still sends to peer when local clipboard mirror fails and skips local write when rejected`() =
        runBlocking {
            val transport = FakeTransport()
            val clipboard = FakeClipboard()
            val controller = ClipboardSyncController(
                initialDevice = testDevice,
                parentScope = this,
                localAdapter = clipboard.adapter(),
                transportConnectorFactory = { { transport } },
                diagnostics = DiagnosticRecorder(),
                sessionConfig = fastConfig,
                mainDispatcher = Dispatchers.Unconfined,
            )

            controller.startIfNeeded()
            controller.onScreenResumed()

            val subFrame = withTimeout(2_000L) { transport.outbound.receive() }
            val sessionId = (subFrame.head as SyncFrameHead.Subscribe).request.sessionId
            transport.inbound.send(
                SyncFrame.headOnly(
                    SyncFrameHead.SubscribeAck(
                        version = 1,
                        sessionId = sessionId,
                        accepted = SubscribeAccepted.Start("tok-manual"),
                        capabilities = SyncCapabilities.defaultV1().copy(maxBodyBytes = 64),
                    ),
                ),
            )
            withTimeout(2_000L) { controller.uiState.first { it.phase == ClipboardSyncUiPhase.ACTIVE } }

            // 1. Local Android clipboard rejects (e.g. >1 MiB Binder limit) -> still transmits to peer!
            clipboard.acceptWrites = false
            val sentOutcome = controller.sendManualText("hello-peer")
            assertEquals(ManualTextSendOutcome.Sent(mirroredToLocalClipboard = false), sentOutcome)

            val outboundFrame = withTimeout(2_000L) { transport.outbound.receive() }
            val outboundEvent = outboundFrame.head as SyncFrameHead.Event
            val decoded = ClipboardPayloadCodec.decodeBody(outboundEvent.payloadKind, outboundFrame.body)
            assertEquals("hello-peer", (decoded as ClipboardPayload.Text).bundle.plainText)

            // 2. Payload exceeding negotiated protocol cap -> returns Rejected without touching local clipboard.
            clipboard.acceptWrites = true
            clipboard.writes.clear()
            val tooLarge = "x".repeat(128)
            val rejectedOutcome = controller.sendManualText(tooLarge)
            assertEquals(
                ManualTextSendOutcome.Rejected(com.doraemon.windsend.protocol.sync.SyncQueueRejectionKind.PAYLOAD_TOO_LARGE),
                rejectedOutcome,
            )
            assertTrue(clipboard.writes.isEmpty())

            controller.dispose()
        }
}
