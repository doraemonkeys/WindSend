package com.doraemon.windsend.protocol.client

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.PathType
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.RouteAction
import com.doraemon.windsend.protocol.RouteTransferInfo
import com.doraemon.windsend.protocol.SetRelayServerRequest
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.tls.JvmTlsSocketConnector
import com.doraemon.windsend.protocol.tls.TestCertificateAuthority
import com.doraemon.windsend.protocol.tls.TlsConnectionFactory
import com.doraemon.windsend.protocol.tls.TlsTrustPolicy
import com.doraemon.windsend.protocol.tls.TransportConnection
import com.doraemon.windsend.protocol.transport.NetworkResult
import com.doraemon.windsend.protocol.transport.RouteHint
import com.doraemon.windsend.protocol.transport.map
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

class WindSendClientTlsIntegrationTest {
    @Test
    fun `matches via bootstrap TLS then executes ping, copy, pasteText, syncClipboard, and endConnection over pinned TLS`() =
        runBlocking {
            val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "peer-xyz.internal")
            MockWindSendTlsServer(certPair = certPair).use { server ->
                val diagnostics = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.DEBUG)
                val connector = JvmTlsSocketConnector()
                val client = WindSendClient(connector, diagnostics)
                val endpoint = DeviceEndpoint(host = "127.0.0.1", port = server.port)

                // 1. Trust-bootstrap Quick Pair (`match`)
                val match = client.match(endpoint = endpoint, localDeviceName = "Pixel-Native")
                assertEquals("Desktop-RS", match.deviceName)
                assertEquals(server.secretKeyHex, match.secretKeyHex)
                assertEquals(certPair.caPem.trim(), match.caCertificatePem)

                val profile = DeviceProfile(
                    id = "dev-1",
                    name = match.deviceName,
                    ip = endpoint.host,
                    port = endpoint.port,
                    secretKeyHex = match.secretKeyHex,
                    trustedCertificatePem = match.caCertificatePem,
                )

                // 2. Pinned CA `ping`
                client.ping(profile = profile, localDeviceName = "Pixel-Native")

                // 3. Pinned CA `copy` text
                val copiedText = client.copy(profile = profile, localDeviceName = "Pixel-Native")
                assertEquals(CopyPayload.Text("initial-desktop-text"), copiedText)

                // 4. Pinned CA `pasteText`
                client.pasteText(
                    profile = profile,
                    text = "secret clipboard line from android",
                    localDeviceName = "Pixel-Native",
                )
                assertEquals("secret clipboard line from android", server.clipboardText.get())

                // 5. Pinned CA `syncClipboard` swap semantics
                val swapped = client.syncClipboard(
                    profile = profile,
                    input = SyncClipboardInput.Text("phone-new-text"),
                    localDeviceName = "Pixel-Native",
                )
                assertEquals(SyncClipboardPayload.Text("secret clipboard line from android"), swapped)
                assertEquals("phone-new-text", server.clipboardText.get())

                // 6. Pinned CA `copy` image & files payloads
                val samplePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)
                server.clipboardImage.set("20261211.png" to samplePng)
                val copiedImage = client.copy(profile = profile, localDeviceName = "Pixel-Native")
                assertTrue(copiedImage is CopyPayload.Image)
                assertEquals("20261211.png", (copiedImage as CopyPayload.Image).fileName)
                assertArrayEquals(samplePng, copiedImage.pngBytes)

                server.clipboardFiles.set(
                    listOf(
                        RouteTransferInfo("/work", 0L, PathType.DIR),
                        RouteTransferInfo("/work/report.pdf", 4096L, PathType.FILE, "work"),
                        RouteTransferInfo("/work/empty", 0L, PathType.DIR, """work\empty"""),
                        RouteTransferInfo("", 4L, PathType.FILE),
                    ),
                )
                val copiedFiles = client.copy(profile = profile, localDeviceName = "Pixel-Native")
                assertTrue(copiedFiles is CopyPayload.Files)
                assertEquals(4100L, (copiedFiles as CopyPayload.Files).reportedTotalBytes)
                val plan = copiedFiles.plan
                assertEquals(4096L, plan.totalBytes)
                assertEquals("work/report.pdf", plan.files.single().relativePath)
                assertEquals(listOf("work"), plan.populatedDirectories)
                assertEquals(listOf("work/empty"), plan.emptyDirectories)
                val received = diagnostics.recentEvents().single {
                    it.event == "rpc.copy.received" && it.fields["dataType"] == "files"
                }
                assertEquals("1", received.fields["fileCount"])
                assertEquals("2", received.fields["directoryCount"])
                assertEquals("4096", received.fields["totalBytes"])

                // 7. Persistent multi-request session + setRelayServer + orderly `endConnection`
                server.clipboardFiles.set(null)
                server.clipboardImage.set(null)
                client.setRelayServer(
                    profile = profile,
                    request = SetRelayServerRequest(
                        relayServerAddress = "relay.example.com:6778",
                        relaySecretKey = "top-secret",
                        enableRelay = true,
                    ),
                    localDeviceName = "Pixel-Native",
                )
                assertEquals(
                    SetRelayServerRequest(
                        relayServerAddress = "relay.example.com:6778",
                        relaySecretKey = "top-secret",
                        enableRelay = true,
                    ),
                    server.lastSetRelayServerRequest.get(),
                )

                client.openSession(
                    endpoint = profile.directEndpointOrNull!!,
                    secretKeyHex = profile.secretKeyHex,
                    tlsPolicy = profile.tlsPolicy,
                    localDeviceName = "Pixel-Native",
                ).use { session ->
                    assertEquals("peer-xyz.internal", session.sniHost)
                    session.ping()
                    session.pasteText("reused-session-text")
                    session.endConnection()
                }
                assertEquals("reused-session-text", server.clipboardText.get())
                assertTrue(server.receivedActions.contains(RouteAction.END_CONNECTION))

                // 8. Observability check: traces recorded without leaking clipboard plaintext or secret key
                val bundle = diagnostics.exportBundleText()
                assertTrue(bundle.contains("rpc.pasteText.complete"))
                assertTrue(bundle.contains("peer-xyz.internal"))
                assertFalse(bundle.contains("secret clipboard line from android"))
                assertFalse(bundle.contains(server.secretKeyHex))
            }
        }

    @Test
    fun `rejects untrusted CA and mismatched SAN under PinnedCa`() = runBlocking {
        val serverCerts = TestCertificateAuthority.generateWindSendPair(fakeDomain = "real-host.internal")
        val wrongCaCerts = TestCertificateAuthority.generateWindSendPair(fakeDomain = "real-host.internal")
        val mismatchedSanCerts = TestCertificateAuthority.generateWindSendPair(
            fakeDomain = "expected.internal",
            caDnsSans = listOf("localhost", "expected.internal"),
            leafDnsSans = listOf("localhost", "different.internal"),
        )
        val diagnostics = DiagnosticRecorder()
        val client = WindSendClient(JvmTlsSocketConnector(), diagnostics)

        MockWindSendTlsServer(certPair = serverCerts).use { server ->
            val badCaProfile = DeviceProfile(
                id = "dev-wrong-ca",
                name = "Desktop",
                ip = "127.0.0.1",
                port = server.port,
                secretKeyHex = server.secretKeyHex,
                trustedCertificatePem = wrongCaCerts.caPem,
            )
            val err = assertThrows(ProtocolException.TlsHandshake::class.java) {
                runBlocking { client.ping(badCaProfile, "Pixel") }
            }
            assertEquals(DiagnosticErrorKind.TLS_HANDSHAKE, err.errorKind)
        }

        // Leaf cert signed by CA, but CA advertises expected.internal while leaf only has different.internal
        MockWindSendTlsServer(certPair = mismatchedSanCerts).use { server ->
            val mismatchedProfile = DeviceProfile(
                id = "dev-san-mismatch",
                name = "Desktop",
                ip = "127.0.0.1",
                port = server.port,
                secretKeyHex = server.secretKeyHex,
                trustedCertificatePem = mismatchedSanCerts.caPem,
            )
            val err = assertThrows(ProtocolException.TlsHandshake::class.java) {
                runBlocking { client.ping(mismatchedProfile, "Pixel") }
            }
            assertEquals(DiagnosticErrorKind.TLS_HANDSHAKE, err.errorKind)
        }
    }

    @Test
    fun `maps pairing refusal, spoofed pairing CA, unauthorized key, and server 400 cleanly`() =
        runBlocking {
            val serverCerts = TestCertificateAuthority.generateWindSendPair(fakeDomain = "err-test.internal")
            val spoofedCaCerts = TestCertificateAuthority.generateWindSendPair(fakeDomain = "spoof.internal")
            val diagnostics = DiagnosticRecorder()
            val client = WindSendClient(JvmTlsSocketConnector(), diagnostics)

            MockWindSendTlsServer(certPair = serverCerts, allowMatch = false).use { server ->
                val endpoint = DeviceEndpoint("127.0.0.1", server.port)

                // Match disabled -> PairingRejected (NOT AuthUnauthorized)
                val pairingErr = assertThrows(ProtocolException.PairingRejected::class.java) {
                    runBlocking { client.match(endpoint, "Pixel") }
                }
                assertEquals(DiagnosticErrorKind.PAIRING_REJECTED, pairingErr.errorKind)
                assertFalse(pairingErr.errorKind.triggersLanRediscovery)

                // Match returning unrelated CA cert -> TlsHandshake
                server.allowMatch = true
                server.matchOverrideCaPem = spoofedCaCerts.caPem
                assertThrows(ProtocolException.TlsHandshake::class.java) {
                    runBlocking { client.match(endpoint, "Pixel") }
                }

                // Wrong secretKeyHex -> Unauthorized (triggers LAN rediscovery)
                val wrongKeyProfile = DeviceProfile(
                    id = "dev-bad-key",
                    name = "Desktop",
                    ip = "127.0.0.1",
                    port = server.port,
                    secretKeyHex = "ff".repeat(32),
                    trustedCertificatePem = serverCerts.caPem,
                )
                val authErr = assertThrows(ProtocolException.Unauthorized::class.java) {
                    runBlocking { client.ping(wrongKeyProfile, "Pixel") }
                }
                assertEquals(DiagnosticErrorKind.AUTH_UNAUTHORIZED, authErr.errorKind)
                assertTrue(authErr.errorKind.triggersLanRediscovery)

                // A failure after a successful TLS handshake still belongs to the dial's network.
                val probe = client.probeDirect(wrongKeyProfile, "Pixel", endpoint)
                assertEquals(0L, probe.networkGeneration)
                assertThrows(ProtocolException.Unauthorized::class.java) { probe.getOrThrow() }

                // Server HTTP 400 -> RequestRejected
                val validProfile = wrongKeyProfile.copy(secretKeyHex = server.secretKeyHex)
                server.rejectNextWithBadRequest.set("clipboard is empty")
                val rejected = assertThrows(ProtocolException.RequestRejected::class.java) {
                    runBlocking { client.copy(validProfile, "Pixel") }
                }
                assertEquals(400, rejected.statusCode)
                assertTrue(rejected.message!!.contains("clipboard is empty"))
            }
        }

    @Test
    fun `never closes TLS sockets on caller main thread during match, ping, or rpc teardown`() {
        val fakeMainThread = AtomicReference<Thread?>(null)
        val fakeMainExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "fake-android-main").also { fakeMainThread.set(it) }
        }
        val fakeMainDispatcher = fakeMainExecutor.asCoroutineDispatcher()
        val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "main-guard.internal")

        try {
            MockWindSendTlsServer(certPair = certPair).use { server ->
                val realConnector = JvmTlsSocketConnector()
                val guardedFactory = object : TlsConnectionFactory {
                    override suspend fun connect(
                        endpoint: DeviceEndpoint,
                        trustPolicy: TlsTrustPolicy,
                        connectTimeoutMs: Int,
                        hint: RouteHint?,
                    ): NetworkResult<TransportConnection> {
                        return realConnector.connect(endpoint, trustPolicy, connectTimeoutMs, hint).map { delegate ->
                            object : TransportConnection by delegate {
                                override fun close() {
                                    if (Thread.currentThread() === fakeMainThread.get()) {
                                        throw IllegalStateException("Simulated NetworkOnMainThreadException on close()")
                                    }
                                    delegate.close()
                                }
                            }
                        }
                    }
                }
                val client = WindSendClient(guardedFactory, DiagnosticRecorder())
                val endpoint = DeviceEndpoint("127.0.0.1", server.port)

                runBlocking(fakeMainDispatcher) {
                    val match = client.match(endpoint, "Pixel-MainGuard")
                    val profile = DeviceProfile(
                        id = "dev-main-guard",
                        name = match.deviceName,
                        ip = endpoint.host,
                        port = endpoint.port,
                        secretKeyHex = match.secretKeyHex,
                        trustedCertificatePem = match.caCertificatePem,
                    )
                    client.probeDirect(profile, "Pixel-MainGuard", endpoint).getOrThrow()
                    client.ping(profile, "Pixel-MainGuard")
                    val copied = client.copy(profile, "Pixel-MainGuard")
                    assertTrue(copied is CopyPayload.Text)
                }
            }
        } finally {
            fakeMainDispatcher.close()
            fakeMainExecutor.shutdownNow()
        }
    }
}
