package com.doraemon.windsend.protocol.sync

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.RouteAction
import com.doraemon.windsend.protocol.client.MockWindSendTlsServer
import com.doraemon.windsend.protocol.client.WindSendClient
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.tls.JvmTlsSocketConnector
import com.doraemon.windsend.protocol.tls.TestCertificateAuthority
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class ClipboardSyncTlsIntegrationTest {
    @Test
    fun `upgrades pinned TLS connection via subscribeClipboard and exchanges events over real sockets`() = runBlocking {
        val certPair = TestCertificateAuthority.generateWindSendPair("windsend-sync.local")
        val server = MockWindSendTlsServer(certPair = certPair)
        val serverReceivedEvents = CopyOnWriteArrayList<ClipboardPayload>()
        val attachCount = AtomicInteger(0)

        server.clipboardSyncTakeOverHandler.set { input, output ->
            val currentAttach = attachCount.incrementAndGet()
            val subFrame = SyncFrameCodec.readFrameOrNull(input) ?: return@set
            val subHead = subFrame.head as SyncFrameHead.Subscribe
            val accepted = when (val req = subHead.request) {
                is SubscribeRequest.Start -> SubscribeAccepted.Start(resumeToken = "tok-$currentAttach")
                is SubscribeRequest.Resume -> SubscribeAccepted.Resume(
                    resumeToken = "tok-$currentAttach",
                    resumeAckUpTo = 0L,
                )
            }
            SyncFrameCodec.writeFrame(
                output,
                SyncFrame.headOnly(
                    SyncFrameHead.SubscribeAck(
                        version = 1,
                        sessionId = subHead.request.sessionId,
                        accepted = accepted,
                        capabilities = SyncCapabilities.defaultV1().intersect(subHead.capabilities),
                    ),
                ),
            )

            // Push one remote event from server to client on first attach.
            if (currentAttach == 1) {
                val remoteBody = ClipboardPayloadCodec.encodeBody(
                    ClipboardPayload.Text(TextBundle("hello-from-rust-mock", "<b>hello</b>")),
                )
                SyncFrameCodec.writeFrame(
                    output,
                    SyncFrame(
                        head = SyncFrameHead.Event(
                            eventId = 1L,
                            payloadKind = ClipboardPayloadKind.TEXT_BUNDLE,
                            bodyLen = remoteBody.size,
                        ),
                        body = remoteBody,
                    ),
                )
            }

            while (true) {
                val incoming = runCatching { SyncFrameCodec.readFrameOrNull(input) }.getOrNull() ?: break
                when (val head = incoming.head) {
                    is SyncFrameHead.Event -> {
                        serverReceivedEvents.add(ClipboardPayloadCodec.decodeBody(head.payloadKind, incoming.body))
                        SyncFrameCodec.writeFrame(output, SyncFrame.headOnly(SyncFrameHead.Ack(head.eventId)))
                    }

                    SyncFrameHead.Heartbeat -> {
                        SyncFrameCodec.writeFrame(output, SyncFrame.headOnly(SyncFrameHead.HeartbeatAck))
                    }

                    is SyncFrameHead.Close -> break
                    else -> Unit
                }
            }
        }

        server.use {
            val diagnostics = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.DEBUG)
            val client = WindSendClient(
                connectionFactory = JvmTlsSocketConnector(),
                diagnostics = diagnostics,
            )
            val profile = DeviceProfile(
                id = "dev-tls-sync",
                name = "Desktop-RS",
                ip = "127.0.0.1",
                port = server.port,
                secretKeyHex = server.secretKeyHex,
                trustedCertificatePem = certPair.caPem,
            )

            val inboundOnClient = CopyOnWriteArrayList<InboundSyncEvent>()
            val session = ClipboardSyncSession(
                deviceId = profile.id,
                scope = this,
                transportConnector = {
                    client.openClipboardSyncTransport(
                        profile = profile,
                        localDeviceName = "Android-Test",
                    )
                },
                onInboundEvent = { inboundOnClient.add(it) },
                diagnostics = diagnostics,
                sessionId = "sync-tls-001",
            )
            session.start()

            val active = withTimeout(5_000L) {
                session.state.first { it.status == ClipboardSyncStatus.ACTIVE }
            }
            assertEquals(ConnectionMode.DIRECT, active.transportMode)
            assertTrue(RouteAction.SUBSCRIBE_CLIPBOARD in server.receivedActions)

            // Wait for server -> client event and client ACK
            withTimeout(5_000L) {
                session.state.first { it.inboundAckUpTo == 1L }
            }
            assertEquals(1, inboundOnClient.size)
            val receivedText = (inboundOnClient.single().payload as ClipboardPayload.Text).bundle
            assertEquals("hello-from-rust-mock", receivedText.plainText)
            assertEquals("<b>hello</b>", receivedText.html)

            // Send client -> server event over real TLS socket and await server ACK
            val enqueue = session.enqueueLocalSnapshot(
                ClipboardSnapshot.of(
                    payload = ClipboardPayload.Text(TextBundle("hello-from-android")),
                    source = ClipboardObservationSource.MANUAL_INPUT,
                ),
            )
            assertTrue(enqueue is SyncQueueEnqueueResult.Accepted)
            withTimeout(5_000L) {
                session.state.first { it.outboundAckUpTo == 1L && it.pendingOutboundCount == 0 }
            }
            assertEquals(1, serverReceivedEvents.size)
            assertEquals(
                "hello-from-android",
                (serverReceivedEvents.single() as ClipboardPayload.Text).bundle.plainText,
            )

            session.close(SyncCloseCode.USER_STOPPED)
            assertEquals(ClipboardSyncStatus.CLOSED, session.state.value.status)
        }
    }

    @Test
    fun `unblocks stalled subscribeAck read on timeout and reconnects cleanly over real TLS sockets`() = runBlocking {
        val certPair = TestCertificateAuthority.generateWindSendPair("windsend-sync-timeout.local")
        val server = MockWindSendTlsServer(certPair = certPair)
        val attachCount = AtomicInteger(0)

        server.clipboardSyncTakeOverHandler.set { input, output ->
            val currentAttach = attachCount.incrementAndGet()
            val subFrame = SyncFrameCodec.readFrameOrNull(input) ?: return@set
            val subHead = subFrame.head as SyncFrameHead.Subscribe
            if (currentAttach == 1) {
                // Deliberately stall without sending subscribeAck until client cancels & closes socket.
                runCatching { SyncFrameCodec.readFrameOrNull(input) }
                return@set
            }
            SyncFrameCodec.writeFrame(
                output,
                SyncFrame.headOnly(
                    SyncFrameHead.SubscribeAck(
                        version = 1,
                        sessionId = subHead.request.sessionId,
                        accepted = SubscribeAccepted.Start(resumeToken = "tok-recovered"),
                        capabilities = SyncCapabilities.defaultV1().intersect(subHead.capabilities),
                    ),
                ),
            )
            while (true) {
                val incoming = runCatching { SyncFrameCodec.readFrameOrNull(input) }.getOrNull() ?: break
                if (incoming.head is SyncFrameHead.Close) break
            }
        }

        server.use {
            val diagnostics = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.DEBUG)
            val client = WindSendClient(
                connectionFactory = JvmTlsSocketConnector(),
                diagnostics = diagnostics,
            )
            val profile = DeviceProfile(
                id = "dev-tls-timeout",
                name = "Desktop-Stall",
                ip = "127.0.0.1",
                port = server.port,
                secretKeyHex = server.secretKeyHex,
                trustedCertificatePem = certPair.caPem,
            )
            val session = ClipboardSyncSession(
                deviceId = profile.id,
                scope = this,
                transportConnector = {
                    client.openClipboardSyncTransport(
                        profile = profile,
                        localDeviceName = "Android-Test",
                    )
                },
                onInboundEvent = {},
                config = ClipboardSyncSessionConfig(
                    reconnectBackoffMs = listOf(50L),
                    reconnectJitterRatio = 0.0,
                    subscribeAckTimeoutMs = 250L,
                    closeFlushTimeoutMs = 200L,
                ),
                diagnostics = diagnostics,
                sessionId = "sync-tls-timeout",
            )
            session.start()

            // Must NOT hang in SUBSCRIBING: timeout cancels blocking readFrame, closes socket, and reconnects.
            val active = withTimeout(5_000L) {
                session.state.first { it.status == ClipboardSyncStatus.ACTIVE }
            }
            assertEquals(2, active.attachEpoch)
            assertEquals(2, attachCount.get())

            session.close(SyncCloseCode.USER_STOPPED)
            assertEquals(ClipboardSyncStatus.CLOSED, session.state.value.status)
        }
    }
}
