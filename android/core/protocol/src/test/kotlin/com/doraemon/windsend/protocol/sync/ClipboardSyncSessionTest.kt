package com.doraemon.windsend.protocol.sync

import com.doraemon.windsend.diagnostics.DiagnosticClock
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ClipboardSyncSessionTest {
    private class FakeClock(
        var epochMs: Long = 1_700_000_000_000L,
        var nanos: Long = 0L,
    ) : DiagnosticClock {
        override fun epochMillis(): Long = epochMs
        override fun monotonicNanos(): Long = nanos
        fun advanceMs(ms: Long) {
            epochMs += ms
            nanos += TimeUnit.MILLISECONDS.toNanos(ms)
        }
    }

    private class FakeSyncTransport(
        override val mode: ConnectionMode = ConnectionMode.DIRECT,
    ) : ClipboardSyncTransport {
        override val sniHost: String = "mock-peer"
        val inbound = Channel<SyncFrame?>(Channel.UNLIMITED)
        val outbound = Channel<SyncFrame>(Channel.UNLIMITED)
        val sentFrames = CopyOnWriteArrayList<SyncFrame>()
        @Volatile var isClosed: Boolean = false

        override suspend fun readFrame(maxBodyBytes: Int, onReadProgress: () -> Unit): SyncFrame? {
            if (isClosed) return null
            val next = try {
                inbound.receive()
            } catch (_: Throwable) {
                return null
            }
            if (next != null) {
                onReadProgress()
            }
            return next
        }

        override suspend fun writeFrame(frame: SyncFrame) {
            if (isClosed) throw ProtocolException.NetworkUnreachable("closed")
            sentFrames.add(frame)
            outbound.send(frame)
        }

        override fun close() {
            if (!isClosed) {
                isClosed = true
                inbound.close()
            }
        }
    }

    private val fastConfig = ClipboardSyncSessionConfig(
        reconnectBackoffMs = listOf(10L, 20L),
        reconnectJitterRatio = 0.0,
        subscribeAckTimeoutMs = 2_000L,
        heartbeatIdleMs = 60_000L,
        heartbeatAckTimeoutMs = 2_000L,
        peerSilenceTimeoutMs = 60_000L,
        livenessTickMs = 20L,
        closeFlushTimeoutMs = 500L,
    )

    @Test
    fun `start handshake exchanges bidirectional text and image frames with ordered acks`() = runBlocking {
        val transport = FakeSyncTransport(mode = ConnectionMode.DIRECT)
        val received = CopyOnWriteArrayList<InboundSyncEvent>()
        val diagnostics = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.DEBUG)

        val session = ClipboardSyncSession(
            deviceId = "dev-1",
            scope = this,
            transportConnector = { transport },
            onInboundEvent = { received.add(it) },
            config = fastConfig,
            diagnostics = diagnostics,
            sessionId = "sync-test-001",
        )
        session.start()

        val subscribeFrame = withTimeout(2_000L) { transport.outbound.receive() }
        val subscribeHead = subscribeFrame.head as SyncFrameHead.Subscribe
        assertTrue(subscribeHead.request is SubscribeRequest.Start)
        assertEquals("sync-test-001", subscribeHead.request.sessionId)

        transport.inbound.send(
            SyncFrame.headOnly(
                SyncFrameHead.SubscribeAck(
                    version = 1,
                    sessionId = "sync-test-001",
                    accepted = SubscribeAccepted.Start(resumeToken = "tok-1"),
                    capabilities = SyncCapabilities.defaultV1(),
                ),
            ),
        )

        withTimeout(2_000L) { session.state.first { it.status == ClipboardSyncStatus.ACTIVE } }

        // Local -> remote text
        val localSnap = ClipboardSnapshot.of(
            payload = ClipboardPayload.Text(TextBundle("secret-text-should-not-log")),
            source = ClipboardObservationSource.MANUAL_INPUT,
        )
        assertTrue(session.enqueueLocalSnapshot(localSnap) is SyncQueueEnqueueResult.Accepted)
        val sentEvent = withTimeout(2_000L) { transport.outbound.receive() }
        val sentHead = sentEvent.head as SyncFrameHead.Event
        assertEquals(1L, sentHead.eventId)
        assertEquals(ClipboardPayloadKind.TEXT_BUNDLE, sentHead.payloadKind)

        // Peer acknowledges event 1
        transport.inbound.send(SyncFrame.headOnly(SyncFrameHead.Ack(ackUpTo = 1L)))
        withTimeout(2_000L) { session.state.first { it.outboundAckUpTo == 1L && it.pendingOutboundCount == 0 } }

        // Remote -> local PNG image
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)
        transport.inbound.send(
            SyncFrame(
                head = SyncFrameHead.Event(
                    eventId = 1L,
                    payloadKind = ClipboardPayloadKind.IMAGE_PNG,
                    bodyLen = pngBytes.size,
                ),
                body = pngBytes,
            ),
        )
        val clientAck = withTimeout(2_000L) { transport.outbound.receive() }
        assertEquals(SyncFrameHead.Ack(1L), clientAck.head)
        assertEquals(1, received.size)
        assertArrayEquals(pngBytes, (received.single().payload as ClipboardPayload.ImagePng).bytes)

        // Duplicate event 1 re-acks without re-delivering to callback
        transport.inbound.send(
            SyncFrame(
                head = SyncFrameHead.Event(
                    eventId = 1L,
                    payloadKind = ClipboardPayloadKind.IMAGE_PNG,
                    bodyLen = pngBytes.size,
                ),
                body = pngBytes,
            ),
        )
        val dupAck = withTimeout(2_000L) { transport.outbound.receive() }
        assertEquals(SyncFrameHead.Ack(1L), dupAck.head)
        assertEquals(1, received.size)

        // Heartbeat -> HeartbeatAck
        transport.inbound.send(SyncFrame.headOnly(SyncFrameHead.Heartbeat))
        val hbAck = withTimeout(2_000L) { transport.outbound.receive() }
        assertEquals(SyncFrameHead.HeartbeatAck, hbAck.head)

        // Clean close flushes Close(USER_STOPPED)
        session.close(SyncCloseCode.USER_STOPPED)
        val closeFrame = withTimeout(2_000L) { transport.outbound.receive() }
        assertEquals(SyncCloseCode.USER_STOPPED, (closeFrame.head as SyncFrameHead.Close).closeCode)
        assertEquals(ClipboardSyncStatus.CLOSED, session.state.value.status)

        // Diagnostics correlate on sessionId and never leak raw clipboard text or resumeToken.
        val diagEvents = diagnostics.recentEvents(query = "sync-test-001")
        assertTrue(diagEvents.isNotEmpty())
        val exportText = diagnostics.exportBundleText()
        assertFalse(exportText.contains("secret-text-should-not-log"))
        assertFalse(exportText.contains("tok-1"))
    }

    @Test
    fun `disconnect resumes with rotated token and replays unacked outbound events`() = runBlocking {
        val firstTransport = FakeSyncTransport(mode = ConnectionMode.DIRECT)
        val secondTransport = FakeSyncTransport(mode = ConnectionMode.RELAY)
        val connectCount = AtomicInteger(0)

        val session = ClipboardSyncSession(
            deviceId = "dev-1",
            scope = this,
            transportConnector = {
                if (connectCount.getAndIncrement() == 0) firstTransport else secondTransport
            },
            onInboundEvent = {},
            config = fastConfig,
            sessionId = "sync-resume-001",
        )
        session.start()

        withTimeout(2_000L) { firstTransport.outbound.receive() }
        firstTransport.inbound.send(
            SyncFrame.headOnly(
                SyncFrameHead.SubscribeAck(
                    version = 1,
                    sessionId = "sync-resume-001",
                    accepted = SubscribeAccepted.Start(resumeToken = "tok-initial"),
                    capabilities = SyncCapabilities.defaultV1(),
                ),
            ),
        )
        withTimeout(2_000L) { session.state.first { it.status == ClipboardSyncStatus.ACTIVE } }

        // Enqueue 2 events; peer only ACKs event 1 before connection drops.
        session.enqueueLocalSnapshot(
            ClipboardSnapshot.of(ClipboardPayload.Text(TextBundle("msg-1")), ClipboardObservationSource.MANUAL_INPUT),
        )
        session.enqueueLocalSnapshot(
            ClipboardSnapshot.of(ClipboardPayload.Text(TextBundle("msg-2")), ClipboardObservationSource.MANUAL_INPUT),
        )
        withTimeout(2_000L) { firstTransport.outbound.receive() } // event 1
        withTimeout(2_000L) { firstTransport.outbound.receive() } // event 2

        // Drop transport via EOF before any ACK arrives
        firstTransport.inbound.send(null)

        val resumeSubscribe = withTimeout(2_000L) { secondTransport.outbound.receive() }
        val resumeReq = (resumeSubscribe.head as SyncFrameHead.Subscribe).request as SubscribeRequest.Resume
        assertEquals("sync-resume-001", resumeReq.sessionId)
        assertEquals("tok-initial", resumeReq.resumeToken)
        assertEquals(0L, resumeReq.resumeAckUpTo)
        assertEquals(setOf(ClipboardPayloadKind.TEXT_BUNDLE), resumeReq.replayRequirements.payloadKinds)

        // Server says it already received event 1 (`resumeAckUpTo = 1`) and rotates token.
        secondTransport.inbound.send(
            SyncFrame.headOnly(
                SyncFrameHead.SubscribeAck(
                    version = 1,
                    sessionId = "sync-resume-001",
                    accepted = SubscribeAccepted.Resume(resumeToken = "tok-rotated", resumeAckUpTo = 1L),
                    capabilities = SyncCapabilities.defaultV1(),
                ),
            ),
        )
        withTimeout(2_000L) {
            session.state.first {
                it.status == ClipboardSyncStatus.ACTIVE && it.transportMode == ConnectionMode.RELAY
            }
        }

        // Only event 2 should be replayed!
        val replayed = withTimeout(2_000L) { secondTransport.outbound.receive() }
        assertEquals(2L, (replayed.head as SyncFrameHead.Event).eventId)
        assertEquals(1L, session.state.value.outboundAckUpTo)

        session.close()
    }

    @Test
    fun `out of order inbound event closes with protocolError without reconnect`() = runBlocking {
        val transport = FakeSyncTransport()
        val session = ClipboardSyncSession(
            deviceId = "dev-1",
            scope = this,
            transportConnector = { transport },
            onInboundEvent = {},
            config = fastConfig,
            sessionId = "sync-ooo-001",
        )
        session.start()

        withTimeout(2_000L) { transport.outbound.receive() }
        transport.inbound.send(
            SyncFrame.headOnly(
                SyncFrameHead.SubscribeAck(
                    version = 1,
                    sessionId = "sync-ooo-001",
                    accepted = SubscribeAccepted.Start(resumeToken = "tok-1"),
                    capabilities = SyncCapabilities.defaultV1(),
                ),
            ),
        )
        withTimeout(2_000L) { session.state.first { it.status == ClipboardSyncStatus.ACTIVE } }

        val body = ClipboardPayloadCodec.encodeBody(ClipboardPayload.Text(TextBundle("jump")))
        transport.inbound.send(
            SyncFrame(
                head = SyncFrameHead.Event(eventId = 3L, payloadKind = ClipboardPayloadKind.TEXT_BUNDLE, bodyLen = body.size),
                body = body,
            ),
        )

        val closeSent = withTimeout(2_000L) { transport.outbound.receive() }
        assertEquals(SyncCloseCode.PROTOCOL_ERROR, (closeSent.head as SyncFrameHead.Close).closeCode)

        val finalState = withTimeout(2_000L) { session.state.first { it.status == ClipboardSyncStatus.CLOSED } }
        assertEquals(SyncCloseCode.PROTOCOL_ERROR, finalState.closeCode)
    }

    @Test
    fun `remote sessionExpired and fatal auth errors stop cleanly without reconnect loops`() = runBlocking {
        val transport = FakeSyncTransport()
        val session = ClipboardSyncSession(
            deviceId = "dev-1",
            scope = this,
            transportConnector = { transport },
            onInboundEvent = {},
            config = fastConfig,
            sessionId = "sync-exp-001",
        )
        session.start()
        withTimeout(2_000L) { transport.outbound.receive() }
        transport.inbound.send(
            SyncFrame.headOnly(
                SyncFrameHead.Close(
                    closeCode = SyncCloseCode.SESSION_EXPIRED,
                    closeReason = "ttl expired",
                ),
            ),
        )
        val expiredState = withTimeout(2_000L) { session.state.first { it.status == ClipboardSyncStatus.CLOSED } }
        assertEquals(SyncCloseCode.SESSION_EXPIRED, expiredState.closeCode)

        // Non-retryable connect error (old desktop server returning 400 unknown action)
        val attempts = AtomicInteger(0)
        val unsupportedSession = ClipboardSyncSession(
            deviceId = "dev-2",
            scope = this,
            transportConnector = {
                attempts.incrementAndGet()
                throw ProtocolException.RequestRejected(400, "unknown action: \"subscribeClipboard\"")
            },
            onInboundEvent = {},
            config = fastConfig,
            sessionId = "sync-old-server",
        )
        unsupportedSession.start()
        val failedState = withTimeout(2_000L) { unsupportedSession.state.first { it.status == ClipboardSyncStatus.CLOSED } }
        assertEquals(1, attempts.get())
        assertEquals(DiagnosticErrorKind.UNKNOWN, failedState.lastErrorKind)
    }

    @Test
    fun `peer silence timeout triggers reconnect`() = runBlocking {
        val clock = FakeClock()
        val firstTransport = FakeSyncTransport()
        val secondTransport = FakeSyncTransport()
        val connectCount = AtomicInteger(0)
        val silenceConfig = fastConfig.copy(
            peerSilenceTimeoutMs = 100L,
            heartbeatIdleMs = 10_000L,
            livenessTickMs = 10L,
        )

        val session = ClipboardSyncSession(
            deviceId = "dev-1",
            scope = this,
            transportConnector = {
                if (connectCount.getAndIncrement() == 0) firstTransport else secondTransport
            },
            onInboundEvent = {},
            config = silenceConfig,
            clock = clock,
            sessionId = "sync-silence-001",
        )
        session.start()

        withTimeout(2_000L) { firstTransport.outbound.receive() }
        firstTransport.inbound.send(
            SyncFrame.headOnly(
                SyncFrameHead.SubscribeAck(
                    version = 1,
                    sessionId = "sync-silence-001",
                    accepted = SubscribeAccepted.Start(resumeToken = "tok-1"),
                    capabilities = SyncCapabilities.defaultV1(),
                ),
            ),
        )
        withTimeout(2_000L) { session.state.first { it.status == ClipboardSyncStatus.ACTIVE } }

        clock.advanceMs(150L)

        // Watchdog should close first transport and dial second transport with Resume.
        val resumeFrame = withTimeout(2_000L) { secondTransport.outbound.receive() }
        assertTrue((resumeFrame.head as SyncFrameHead.Subscribe).request is SubscribeRequest.Resume)
        assertTrue(firstTransport.isClosed)

        session.close()
    }
}
