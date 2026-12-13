package com.doraemon.windsend.protocol.relay

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.RouteAction
import com.doraemon.windsend.protocol.client.CopyPayload
import com.doraemon.windsend.protocol.client.MockWindSendTlsServer
import com.doraemon.windsend.protocol.client.WindSendClient
import com.doraemon.windsend.protocol.crypto.AesGcmCipher
import com.doraemon.windsend.protocol.crypto.KeyDerivation
import com.doraemon.windsend.protocol.crypto.X25519
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.io.ByteArrayByteSource
import com.doraemon.windsend.protocol.tls.JvmTlsSocketConnector
import com.doraemon.windsend.protocol.tls.TestCertificateAuthority
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transfer.FileUploader
import com.doraemon.windsend.protocol.transfer.UploadPlan
import com.doraemon.windsend.protocol.transfer.UploadReadMode
import com.doraemon.windsend.protocol.transfer.UploadSourceEntry
import com.doraemon.windsend.protocol.transport.RouteIdentity
import com.doraemon.windsend.protocol.transport.SocketRoute
import com.doraemon.windsend.protocol.transport.SocketRouteSelector
import com.doraemon.windsend.protocol.transport.TcpDialer
import com.doraemon.windsend.protocol.transport.TcpRoutes
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class RelayProtocolIntegrationTest {
    @Test
    fun `handles password KDF salt mismatch caching, ping, busy retries, and full TLS upload over relay`() =
        runBlocking {
            val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "relay-peer.internal")
            val password = "relay-pass-phrase"
            val saltBytes = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16)

            MockWindSendTlsServer(certPair = certPair).use { desktopServer ->
                MockRelayServer(
                    password = password,
                    saltBytes = saltBytes,
                    targetDesktop = desktopServer,
                    expectedRouteId = RelayRouteId.fromSecretKeyHex(desktopServer.secretKeyHex),
                ).use { relayServer ->
                    val diagnostics = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.DEBUG)
                    val tlsConnector = JvmTlsSocketConnector()
                    val relayConnector = RelayConnector(
                        tlsUpgrader = tlsConnector,
                        diagnostics = diagnostics,
                        busyRetryDelayMs = 20L,
                    )
                    val cachedRef = AtomicReference<RelayKdfCache?>(null)
                    val client = WindSendClient(
                        connectionFactory = tlsConnector,
                        diagnostics = diagnostics,
                        relayConnector = relayConnector,
                        onRelayKdfCacheUpdated = { _, cache -> cachedRef.set(cache) },
                    )
                    val relayEndpoint = DeviceEndpoint("127.0.0.1", relayServer.port)

                    // 1. Ping relay without cached salt -> 1 salt mismatch, then succeeds and returns cache.
                    val pingResult = client.pingRelay(
                        relayEndpoint = relayEndpoint,
                        relaySecretKey = password,
                        cachedKdf = null,
                    )
                    assertNotNull(pingResult.kdfCache)
                    assertEquals(1, relayServer.saltMismatchResponses.get())

                    // 2. Second ping with cached salt -> zero salt mismatch round trips!
                    client.pingRelay(
                        relayEndpoint = relayEndpoint,
                        relaySecretKey = password,
                        cachedKdf = pingResult.kdfCache,
                    )
                    assertEquals(1, relayServer.saltMismatchResponses.get())

                    // 3. Wrong password -> RelayAuthFailed
                    val authErr = assertThrows(ProtocolException.RelayAuthFailed::class.java) {
                        runBlocking {
                            client.pingRelay(
                                relayEndpoint = relayEndpoint,
                                relaySecretKey = "wrong-password",
                                cachedKdf = null,
                            )
                        }
                    }
                    assertEquals(DiagnosticErrorKind.RELAY_AUTH_FAILED, authErr.errorKind)

                    // 4. Relay-only DeviceProfile (blank IP!) + 2 DEVICE_BUSY responses -> retries and succeeds!
                    relayServer.busyResponsesRemaining.set(2)
                    val relayOnlyProfile = DeviceProfile(
                        id = "dev-relay-only",
                        name = "RemotePC",
                        ip = "",
                        secretKeyHex = desktopServer.secretKeyHex,
                        trustedCertificatePem = certPair.caPem,
                        enableRelay = true,
                        onlyUseRelay = true,
                        relayServerAddress = relayEndpoint.authority,
                        relaySecretKey = password,
                    ).withRelayKdfCache(pingResult.kdfCache!!)

                    assertTrue(relayOnlyProfile.isRelayOnly)
                    assertEquals(relayEndpoint.authority, relayOnlyProfile.displayAuthority)

                    desktopServer.clipboardText.set("hello-over-relay")
                    val copied = client.copy(profile = relayOnlyProfile, localDeviceName = "Pixel-5G")
                    assertEquals(CopyPayload.Text("hello-over-relay"), copied)
                    assertTrue(desktopServer.receivedActions.contains(RouteAction.END_CONNECTION))

                    // 5. Multi-chunk FileUploader through SessionPool over Relay sends orderly endConnection.
                    val payload = ByteArray(256 * 1024) { (it and 0xFF).toByte() }
                    val uploader = FileUploader(diagnostics = diagnostics, minPartBytes = 64 * 1024L)
                    val uploadResult = uploader.upload(
                        plan = UploadPlan(
                            files = listOf(
                                UploadSourceEntry(
                                    relativePath = "relayed.bin",
                                    displayName = "relayed.bin",
                                    sizeBytes = payload.size.toLong(),
                                    readMode = UploadReadMode.MEMORY,
                                    openSource = { ByteArrayByteSource(payload) },
                                ),
                            ),
                        ),
                        deviceId = relayOnlyProfile.id,
                        connector = client.sessionConnector(
                            profile = relayOnlyProfile,
                            localDeviceName = "Pixel-5G",
                        ),
                        maxConcurrency = 4,
                    )
                    assertEquals(ConnectionMode.RELAY, uploadResult.connectionMode)
                    assertEquals(1, uploadResult.fileCount)
                    assertTrue(uploadResult.peakConnections <= 2)
                    val uploaded = desktopServer.receivedUploads.values.single()
                    assertArrayEquals(payload, uploaded.bytes)

                    // 6. DEVICE_OFFLINE fails fast without retrying.
                    relayServer.forceOffline.set(true)
                    val offlineBefore = relayServer.relayRequestsReceived.get()
                    val offlineErr = assertThrows(ProtocolException.RelayDeviceOffline::class.java) {
                        runBlocking { client.ping(relayOnlyProfile, "Pixel-5G") }
                    }
                    assertEquals(DiagnosticErrorKind.RELAY_DEVICE_OFFLINE, offlineErr.errorKind)
                    assertEquals(offlineBefore + 1, relayServer.relayRequestsReceived.get())
                }
            }
        }

    @Test
    fun `supports passwordless relay handshake and route ID matches Rust double-sha256`() = runBlocking {
        // Verify double-SHA256 route ID contract is stable and 16 lowercase hex chars.
        val routeId = RelayRouteId.fromSecretKeyHex(MockWindSendTlsServer.DEFAULT_SECRET_KEY_HEX)
        assertEquals(16, routeId.length)
        assertTrue(routeId.all { it in '0'..'9' || it in 'a'..'f' })

        val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "open-relay.internal")
        MockWindSendTlsServer(certPair = certPair).use { desktopServer ->
            MockRelayServer(
                password = null,
                saltBytes = null,
                targetDesktop = desktopServer,
                expectedRouteId = routeId,
            ).use { relayServer ->
                val diagnostics = DiagnosticRecorder()
                val tlsConnector = JvmTlsSocketConnector()
                // The relay is resolvable only on the selected network, for both ping and tunnel.
                val relayEndpoint = DeviceEndpoint("relay.invalid", relayServer.port)
                val bound = AtomicInteger()
                val route = object : SocketRoute {
                    override val name = "lan"
                    override fun bind(socket: Socket) {
                        assertTrue(!socket.isConnected)
                        bound.incrementAndGet()
                    }
                    override suspend fun resolve(host: String): InetAddress {
                        assertEquals(relayEndpoint.host, host)
                        return InetAddress.getByName("127.0.0.1")
                    }
                }
                val routes = SocketRouteSelector { _, mode ->
                    assertEquals(ConnectionMode.RELAY, mode)
                    RouteIdentity(route)
                }
                val client = WindSendClient(
                    connectionFactory = tlsConnector,
                    diagnostics = diagnostics,
                    relayConnector = RelayConnector(tlsConnector, diagnostics, tcpDialer = TcpDialer(TcpRoutes(routes))),
                )
                client.pingRelay(relayEndpoint = relayEndpoint, relaySecretKey = null)

                val profile = DeviceProfile(
                    id = "dev-open-relay",
                    name = "OpenPC",
                    ip = "",
                    secretKeyHex = desktopServer.secretKeyHex,
                    trustedCertificatePem = certPair.caPem,
                    enableRelay = true,
                    onlyUseRelay = true,
                    relayServerAddress = relayEndpoint.authority,
                    relaySecretKey = null,
                )
                client.pasteText(profile, "via-open-relay", "Pixel")
                assertEquals("via-open-relay", desktopServer.clipboardText.get())
                assertEquals(2, bound.get())
            }
        }
    }

    @Test
    fun `persists derived KDF salt cache even when relay returns DEVICE_BUSY or DEVICE_OFFLINE`() = runBlocking {
        val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "cache-peer.internal")
        val password = "cache-persist-password"
        val saltBytes = byteArrayOf(10, 20, 30, 40, 50, 60, 70, 80, 90, 100, 110, 120, 1, 2, 3, 4)

        MockWindSendTlsServer(certPair = certPair).use { desktopServer ->
            MockRelayServer(
                password = password,
                saltBytes = saltBytes,
                targetDesktop = desktopServer,
                expectedRouteId = RelayRouteId.fromSecretKeyHex(desktopServer.secretKeyHex),
            ).use { relayServer ->
                val diagnostics = DiagnosticRecorder()
                val tlsConnector = JvmTlsSocketConnector()
                val relayConnector = RelayConnector(
                    tlsUpgrader = tlsConnector,
                    diagnostics = diagnostics,
                    busyRetryDelayMs = 15L,
                )
                val cachedRef = AtomicReference<RelayKdfCache?>(null)
                val relayEndpoint = DeviceEndpoint("127.0.0.1", relayServer.port)
                val uncachedProfile = DeviceProfile(
                    id = "dev-cache-test",
                    name = "CachePC",
                    ip = "",
                    secretKeyHex = desktopServer.secretKeyHex,
                    trustedCertificatePem = certPair.caPem,
                    enableRelay = true,
                    onlyUseRelay = true,
                    relayServerAddress = relayEndpoint.authority,
                    relaySecretKey = password,
                )

                // 1. DEVICE_OFFLINE on first uncached connect must STILL persist the negotiated KDF salt cache.
                relayServer.forceOffline.set(true)
                assertThrows(ProtocolException.RelayDeviceOffline::class.java) {
                    runBlocking {
                        relayConnector.openRelayTunnel(
                            profile = uncachedProfile,
                            timeoutMs = 5_000,
                            onKdfCacheUpdated = { cachedRef.set(it) },
                        )
                    }
                }
                assertNotNull(cachedRef.get(), "KDF cache must persist even after DEVICE_OFFLINE")
                assertEquals(1, relayServer.saltMismatchResponses.get())

                // 2. DEVICE_BUSY retries starting from uncached profile must reuse the salt from attempt #1.
                relayServer.forceOffline.set(false)
                relayServer.busyResponsesRemaining.set(2)
                val busyCachedRef = AtomicReference<RelayKdfCache?>(null)
                val conn = relayConnector.openRelayTunnel(
                    profile = uncachedProfile,
                    timeoutMs = 5_000,
                    onKdfCacheUpdated = { busyCachedRef.set(it) },
                )
                conn.close()
                assertNotNull(busyCachedRef.get())
                assertEquals(
                    2,
                    relayServer.saltMismatchResponses.get(),
                    "Busy retries must reuse the salt derived during attempt #1 without extra salt mismatches",
                )
            }
        }
    }

    @Test
    fun `relay ping uses extended read timeout beyond direct LAN 1_5s probe window`() = runBlocking {
        val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "slow-ping.internal")
        MockWindSendTlsServer(certPair = certPair).use { desktopServer ->
            desktopServer.pingDelayMs.set(1_700L)
            MockRelayServer(
                password = null,
                saltBytes = null,
                targetDesktop = desktopServer,
                expectedRouteId = RelayRouteId.fromSecretKeyHex(desktopServer.secretKeyHex),
            ).use { relayServer ->
                val diagnostics = DiagnosticRecorder()
                val tlsConnector = JvmTlsSocketConnector()
                val client = WindSendClient(
                    connectionFactory = tlsConnector,
                    diagnostics = diagnostics,
                    relayConnector = RelayConnector(tlsConnector, diagnostics),
                )
                val profile = DeviceProfile(
                    id = "dev-slow-relay-ping",
                    name = "FarAwayPC",
                    ip = "",
                    secretKeyHex = desktopServer.secretKeyHex,
                    trustedCertificatePem = certPair.caPem,
                    enableRelay = true,
                    onlyUseRelay = true,
                    relayServerAddress = DeviceEndpoint("127.0.0.1", relayServer.port).authority,
                    relaySecretKey = null,
                )

                // Default timeoutMs is 1_500ms (LAN probe), but relay ping must use >= 5_000ms read timeout.
                client.ping(profile = profile, localDeviceName = "Pixel-5G")
            }
        }
    }

    /**
     * In-process mock of WindSend's Go relay server implementing exact wire framing, X25519 ECDH,
     * PBKDF2 KDF salt negotiation, PING, and RELAY socket bridging into [MockWindSendTlsServer].
     */
    private class MockRelayServer(
        private val password: String?,
        private val saltBytes: ByteArray?,
        private val targetDesktop: MockWindSendTlsServer,
        private val expectedRouteId: String,
    ) : Closeable {
        private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val executor = Executors.newCachedThreadPool()
        private val running = AtomicBoolean(true)

        val port: Int get() = serverSocket.localPort
        val saltMismatchResponses = AtomicInteger(0)
        val relayRequestsReceived = AtomicInteger(0)
        val busyResponsesRemaining = AtomicInteger(0)
        val forceOffline = AtomicBoolean(false)

        private val expectedKdfKey: ByteArray? = if (password != null && saltBytes != null) {
            KeyDerivation.deriveAes192Key(password, saltBytes)
        } else {
            null
        }
        private val expectedSaltB64: String? = saltBytes?.let { Base64.getEncoder().encodeToString(it) }
        private val expectedSelector: String? = expectedKdfKey?.let { KeyDerivation.keySelectorHex(it) }

        init {
            executor.submit {
                while (running.get()) {
                    val sock = try {
                        serverSocket.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    executor.submit { handleConnection(sock) }
                }
            }
        }

        private fun handleConnection(socket: Socket) {
            var handedToDesktop = false
            try {
                val input = socket.inputStream
                val output = socket.outputStream
                val sessionCipher = performServerHandshake(input, output) ?: return

                val reqHead = RelayWireCodec.readHead<RelayReqHead>(input, cipher = sessionCipher)
                when (reqHead.action) {
                    RelayAction.PING -> {
                        RelayWireCodec.writeHead(
                            output = output,
                            head = RelayRespHead(
                                code = RelayStatusCode.SUCCESS,
                                msg = "pong",
                                action = RelayAction.PING,
                                dataLen = 0,
                            ),
                            cipher = sessionCipher,
                        )
                    }

                    RelayAction.RELAY -> {
                        relayRequestsReceived.incrementAndGet()
                        val encBody = RelayWireCodec.readExact(input, reqHead.dataLen)
                        val bodyJson = String(sessionCipher.decrypt(encBody), StandardCharsets.UTF_8)
                        val targetReq = com.doraemon.windsend.protocol.WireFrameCodec.wireJson
                            .decodeFromString<RelayTargetReq>(bodyJson)
                        when {
                            forceOffline.get() || targetReq.id != expectedRouteId -> {
                                RelayWireCodec.writeHead(
                                    output = output,
                                    head = RelayRespHead(
                                        code = RelayStatusCode.DEVICE_OFFLINE,
                                        msg = "device offline",
                                        action = RelayAction.RELAY,
                                    ),
                                    cipher = sessionCipher,
                                )
                            }

                            busyResponsesRemaining.getAndUpdate { if (it > 0) it - 1 else 0 } > 0 -> {
                                RelayWireCodec.writeHead(
                                    output = output,
                                    head = RelayRespHead(
                                        code = RelayStatusCode.DEVICE_BUSY,
                                        msg = "device busy",
                                        action = RelayAction.RELAY,
                                    ),
                                    cipher = sessionCipher,
                                )
                            }

                            else -> {
                                RelayWireCodec.writeHead(
                                    output = output,
                                    head = RelayRespHead(
                                        code = RelayStatusCode.SUCCESS,
                                        msg = "ok",
                                        action = RelayAction.RELAY,
                                    ),
                                    cipher = sessionCipher,
                                )
                                // Hand the live TCP socket directly to the desktop TLS acceptor.
                                handedToDesktop = true
                                targetDesktop.acceptBridgedSocket(socket)
                            }
                        }
                    }

                    else -> Unit
                }
            } catch (_: Throwable) {
                // Expected during negative tests
            } finally {
                if (!handedToDesktop) {
                    runCatching { socket.close() }
                }
            }
        }

        private fun performServerHandshake(
            input: java.io.InputStream,
            output: java.io.OutputStream,
        ): AesGcmCipher? {
            var req = RelayWireCodec.readHead<RelayHandshakeReq>(input, cipher = null)
            val kdfCipher = expectedKdfKey?.let { AesGcmCipher(it) }

            if (kdfCipher != null) {
                if (req.kdfSaltB64 != expectedSaltB64) {
                    saltMismatchResponses.incrementAndGet()
                    RelayWireCodec.writeHead(
                        output = output,
                        head = RelayHandshakeResp(
                            code = RelayStatusCode.KDF_SALT_MISMATCH,
                            msg = "salt mismatch",
                            kdfSaltB64 = expectedSaltB64,
                            ecdhPublicKeyB64 = "",
                        ),
                        cipher = null,
                    )
                    req = RelayWireCodec.readHead(input, cipher = null)
                }

                val authOk = req.secretKeySelector == expectedSelector &&
                    req.authFieldB64 != null &&
                    req.authAAD != null &&
                    runCatching {
                        val dec = kdfCipher.decrypt(
                            Base64.getDecoder().decode(req.authFieldB64),
                            req.authAAD.toByteArray(StandardCharsets.UTF_8),
                        )
                        String(dec, StandardCharsets.UTF_8).startsWith("AUTH")
                    }.getOrDefault(false)

                if (!authOk) {
                    RelayWireCodec.writeHead(
                        output = output,
                        head = RelayHandshakeResp(
                            code = RelayStatusCode.AUTH_FAILED,
                            msg = "auth failed",
                            ecdhPublicKeyB64 = "",
                        ),
                        cipher = null,
                    )
                    return null
                }
            }

            val serverKp = X25519.generateKeyPair()
            val clientPub = Base64.getDecoder().decode(req.ecdhPublicKeyB64)
            val shared = X25519.sharedSecret(serverKp.privateKey, clientPub)
            val sessionKey = KeyDerivation.hashToAes192Key(shared)

            val respPubBytes = kdfCipher?.encrypt(
                serverKp.publicKey,
                "AUTH".toByteArray(StandardCharsets.UTF_8),
            ) ?: serverKp.publicKey
            RelayWireCodec.writeHead(
                output = output,
                head = RelayHandshakeResp(
                    code = RelayStatusCode.SUCCESS,
                    msg = "ok",
                    ecdhPublicKeyB64 = Base64.getEncoder().encodeToString(respPubBytes),
                ),
                cipher = null,
            )
            return AesGcmCipher(sessionKey)
        }

        override fun close() {
            running.set(false)
            runCatching { serverSocket.close() }
            executor.shutdownNow()
        }
    }
}
