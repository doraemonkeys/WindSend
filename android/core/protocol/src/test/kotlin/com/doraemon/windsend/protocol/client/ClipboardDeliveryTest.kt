package com.doraemon.windsend.protocol.client

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.ProtocolException.UnconfirmedClipboardWrite
import com.doraemon.windsend.protocol.RouteAction
import com.doraemon.windsend.protocol.device.DeviceActionExecutor
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.device.DeviceRuntimeRegistry
import com.doraemon.windsend.protocol.device.InMemoryDeviceStore
import com.doraemon.windsend.protocol.device.VerifiedLanEndpoint
import com.doraemon.windsend.protocol.discovery.DeviceDiscoveryService
import com.doraemon.windsend.protocol.tls.JvmTlsSocketConnector
import com.doraemon.windsend.protocol.tls.TestCertificateAuthority
import com.doraemon.windsend.protocol.tls.TlsConnectionFactory
import com.doraemon.windsend.protocol.tls.TlsTrustPolicy
import com.doraemon.windsend.protocol.tls.TransportConnection
import com.doraemon.windsend.protocol.transport.NetworkResult
import com.doraemon.windsend.protocol.transport.RouteHint
import com.doraemon.windsend.protocol.transport.map
import com.doraemon.windsend.protocol.transport.requireSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketException
import java.util.concurrent.CountDownLatch

class ClipboardDeliveryTest {
    @Test
    fun `lost swap reply cannot replace a newer desktop copy or return a false success`() = withPeer {
        val result = withDelayedReply(afterWrite = { peer.clipboardText.set("new desktop copy") }) {
            runCatching { swap(timeouts = ClientTimeouts(clipboardReadMs = SHORT_TIMEOUT_MS)) }
        }
        assertEquals(listOf(RouteAction.SYNC_TEXT), peer.receivedActions)
        assertEquals("new desktop copy", peer.clipboardText.get())
        val error = assertInstanceOf(UnconfirmedClipboardWrite::class.java, result.exceptionOrNull())
        assertEquals(UnconfirmedClipboardWrite.Operation.SWAP, error.operation)
        assertInstanceOf(ProtocolException.Timeout::class.java, error.cause)
        val events = diagnostics.recentEvents()
        val failure = events.single { it.event == "device_action.syncClipboard.failed" }
        assertEquals(DiagnosticErrorKind.TIMEOUT, failure.errorKind)
        assertEquals("SWAP", failure.fields["writeKind"])
        assertEquals("RESPONSE", failure.fields["phase"])
        assertEquals("unconfirmed_write", failure.fields["retrySkipped"])
        assertFalse(diagnostics.exportBundleText().contains("phone text"))
        assertFalse(events.any { it.event.contains("rediscover") || it.event.endsWith(".complete") })
        assertTrue(events.all { it.opId == events.first().opId })
    }

    @Test
    fun `disconnect after applying an image leaves the swap unconfirmed`() = withPeer {
        peer.beforeNextClipboardReply.set { throw IOException("drop reply") }
        val image = byteArrayOf(1, 2, 3)
        val failure = runCatching { swap(SyncClipboardInput.Image(image)) }.exceptionOrNull()
        val error = assertInstanceOf(UnconfirmedClipboardWrite::class.java, failure)
        assertEquals(UnconfirmedClipboardWrite.Operation.SWAP, error.operation)
        assertEquals(UnconfirmedClipboardWrite.Phase.RESPONSE, error.phase)
        assertTrue(image.contentEquals(peer.clipboardImage.get()?.second))
        assertEquals(listOf(RouteAction.SYNC_TEXT), peer.receivedActions)
    }

    @Test
    fun `one way push cannot overwrite a later desktop edit after timeout`() = withPeer {
        val result = withDelayedReply(afterWrite = { peer.clipboardText.set("new desktop copy") }) {
            runCatching {
                execute("pasteText") {
                    client.pasteText(it, "phone text", LOCAL_NAME, ClientTimeouts(readMs = SHORT_TIMEOUT_MS))
                }
            }
        }
        assertEquals(listOf(RouteAction.PASTE_TEXT), peer.receivedActions)
        assertEquals("new desktop copy", peer.clipboardText.get())
        val error = assertInstanceOf(UnconfirmedClipboardWrite::class.java, result.exceptionOrNull())
        assertEquals(UnconfirmedClipboardWrite.Operation.PUSH_TEXT, error.operation)
        assertEquals(DiagnosticErrorKind.TIMEOUT, error.errorKind)
    }

    @Test
    fun `empty swap only reads the desktop and can still recover`() = withPeer {
        val result = withDelayedReply {
            swap(SyncClipboardInput.Text(""), ClientTimeouts(clipboardReadMs = SHORT_TIMEOUT_MS))
        }
        assertEquals(SyncClipboardPayload.Text("desktop text"), result)
        assertEquals(listOf(RouteAction.SYNC_TEXT, RouteAction.PING, RouteAction.SYNC_TEXT), peer.receivedActions)
    }

    @Test
    fun `ordinary copy still recovers from a lost response`() = withPeer {
        val result = withDelayedReply {
            execute("copy") {
                client.copy(it, LOCAL_NAME, ClientTimeouts(clipboardReadMs = SHORT_TIMEOUT_MS))
            }
        }
        assertEquals(CopyPayload.Text("desktop text"), result)
        assertEquals(listOf(RouteAction.COPY, RouteAction.PING, RouteAction.COPY), peer.receivedActions)
    }

    @Test
    fun `a stale address can still be repaired before sending the swap`() = withPeer {
        profile = profile.withUpdatedIp(STALE_IP)
        assertEquals(SyncClipboardPayload.Text("desktop text"), swap())
        assertEquals("phone text", peer.clipboardText.get())
        assertEquals(listOf(RouteAction.PING, RouteAction.SYNC_TEXT), peer.receivedActions)
    }

    @Test
    fun `disabling rediscovery does not change what we know about delivery`() = withPeer {
        profile = profile.copy(autoSelect = false)
        peer.beforeNextClipboardReply.set { throw IOException("drop reply") }
        val error = runCatching { swap() }.exceptionOrNull()
        assertInstanceOf(UnconfirmedClipboardWrite::class.java, error)
        assertEquals("phone text", peer.clipboardText.get())
        assertEquals(listOf(RouteAction.SYNC_TEXT), peer.receivedActions)
    }

    @Test
    fun `explicit rejection keeps the server reason and does not become a lost reply`() = withPeer {
        peer.rejectNextWithBadRequest.set("clipboard locked")
        val error = runCatching { swap() }.exceptionOrNull()
        assertInstanceOf(ProtocolException.RequestRejected::class.java, error)
        assertEquals("clipboard locked", error?.message)
        assertEquals(listOf(RouteAction.SYNC_TEXT), peer.receivedActions)
    }

    @Test
    fun `flush failure may have sent the entire body and must not retry`() = withPeer {
        val buffer = object : ByteArrayOutputStream() {
            override fun flush() = throw SocketException("connection reset")
        }
        wrapConnection = { connection ->
            object : TransportConnection by connection {
                override val output = buffer
            }
        }
        val failure = runCatching { swap() }.exceptionOrNull()
        val error = assertInstanceOf(UnconfirmedClipboardWrite::class.java, failure)
        assertEquals(UnconfirmedClipboardWrite.Phase.WRITE, error.phase)
        assertEquals(DiagnosticErrorKind.NETWORK_UNREACHABLE, error.errorKind)
        assertTrue(buffer.toString(Charsets.UTF_8).endsWith("phone text"))
        assertEquals(1, peer.totalConnectionsAccepted.get())
    }

    @Test
    fun `cancellation during dispatch remains cancellation`() = withPeer {
        wrapConnection = { connection ->
            object : TransportConnection by connection {
                override val output = object : ByteArrayOutputStream() {
                    override fun flush() = throw CancellationException("cancelled")
                }
            }
        }
        val failure = runCatching { swap() }.exceptionOrNull()
        assertInstanceOf(CancellationException::class.java, failure)
        assertEquals(1, peer.totalConnectionsAccepted.get())
    }

    @Test
    fun `local exceptions are not evidence of a stale address`() {
        val error = mapSessionIoError(IllegalStateException("local processing failed"))
        assertEquals(DiagnosticErrorKind.UNKNOWN, error.errorKind)
        assertFalse(error.errorKind.triggersLanRediscovery)
    }

    private fun withPeer(test: suspend Fixture.() -> Unit) = runBlocking {
        MockWindSendTlsServer(certPair).use { peer ->
            peer.clipboardText.set("desktop text")
            Fixture(peer).test()
        }
    }

    private class Fixture(val peer: MockWindSendTlsServer) : DeviceDiscoveryService, TlsConnectionFactory {
        var wrapConnection: (TransportConnection) -> TransportConnection = { it }
        val diagnostics = DiagnosticRecorder()
        private val tls = JvmTlsSocketConnector()
        private val registry = DeviceRuntimeRegistry()
        val client = WindSendClient(this, diagnostics, runtimeRegistry = registry)
        private val profiles = InMemoryDeviceStore(
            DeviceProfile(
                id = "desktop", name = "Desktop", ip = LOOPBACK, port = peer.port,
                secretKeyHex = peer.secretKeyHex, trustedCertificatePem = certPair.caPem, autoSelect = true,
            ),
        )
        var profile by profiles::profile
        private val executor = DeviceActionExecutor(this, registry, diagnostics, profiles)

        // Stall exactly the first reply until the client has made its retry decision.
        suspend fun <T> withDelayedReply(afterWrite: () -> Unit = {}, action: suspend () -> T): T {
            val release = CountDownLatch(1)
            peer.beforeNextClipboardReply.set {
                afterWrite()
                release.await()
            }
            return try {
                action()
            } finally {
                release.countDown()
            }
        }

        suspend fun swap(
            input: SyncClipboardInput = SyncClipboardInput.Text("phone text"),
            timeouts: ClientTimeouts = ClientTimeouts(),
        ) = execute("syncClipboard") { client.syncClipboard(it, input, LOCAL_NAME, timeouts) }

        suspend fun <T> execute(name: String, action: suspend (DeviceProfile) -> T): T =
            executor.execute(
                deviceId = profile.id, actionName = name, localDeviceName = LOCAL_NAME,
                block = action,
            )

        override suspend fun connect(
            endpoint: DeviceEndpoint,
            trustPolicy: TlsTrustPolicy,
            connectTimeoutMs: Int,
            hint: RouteHint?,
        ): NetworkResult<TransportConnection> {
            if (endpoint.host == STALE_IP) return NetworkResult.Failure(ProtocolException.Timeout("connect timeout"), 0L)
            return tls.connect(endpoint, trustPolicy, connectTimeoutMs, hint).map { wrapConnection(it) }
        }

        // Only the loopback peer is a candidate, independent of the host's network interfaces.
        override suspend fun findServer(profile: DeviceProfile, localDeviceName: String, probeTimeoutMs: Int): VerifiedLanEndpoint {
            val endpoint = DeviceEndpoint(LOOPBACK, peer.port)
            val verified = client.probeDirect(profile, localDeviceName, endpoint, probeTimeoutMs).requireSuccess()
            return VerifiedLanEndpoint(endpoint, verified.networkGeneration)
        }

        override suspend fun discover(localDeviceName: String, port: Int, probeTimeoutMs: Int) = error("unused")
        override suspend fun pairAt(endpoint: DeviceEndpoint, localDeviceName: String, timeoutMs: Int) = error("unused")
    }

    private companion object {
        const val SHORT_TIMEOUT_MS = 500
        const val LOCAL_NAME = "Android"
        const val LOOPBACK = "127.0.0.1"
        const val STALE_IP = "127.0.0.2"
        val certPair by lazy { TestCertificateAuthority.generateWindSendPair(fakeDomain = "clipboard.internal") }
    }
}
