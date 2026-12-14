package com.doraemon.windsend.protocol.relay

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.RouteAction
import com.doraemon.windsend.protocol.client.ClientTimeouts
import com.doraemon.windsend.protocol.client.CopyPayload
import com.doraemon.windsend.protocol.client.MockWindSendTlsServer
import com.doraemon.windsend.protocol.client.WindSendClient
import com.doraemon.windsend.protocol.crypto.AesGcmCipher
import com.doraemon.windsend.protocol.crypto.KeyDerivation
import com.doraemon.windsend.protocol.crypto.X25519
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.device.DeviceRuntimeRegistry
import com.doraemon.windsend.protocol.device.EndpointReachability
import com.doraemon.windsend.protocol.io.ByteArrayByteSink
import com.doraemon.windsend.protocol.io.ByteArrayByteSource
import com.doraemon.windsend.protocol.tls.JvmTlsSocketConnector
import com.doraemon.windsend.protocol.tls.TestCertificateAuthority
import com.doraemon.windsend.protocol.tls.TlsSocketUpgrader
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transfer.DownloadDestinationFactory
import com.doraemon.windsend.protocol.transfer.DownloadFileEntry
import com.doraemon.windsend.protocol.transfer.DownloadPlan
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import com.doraemon.windsend.protocol.transfer.FileDownloader
import com.doraemon.windsend.protocol.transfer.FileUploader
import com.doraemon.windsend.protocol.transfer.OpenedDownloadTarget
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import com.doraemon.windsend.protocol.transfer.SessionConnector
import com.doraemon.windsend.protocol.transfer.UploadPlan
import com.doraemon.windsend.protocol.transfer.UploadReadMode
import com.doraemon.windsend.protocol.transfer.UploadSourceEntry
import com.doraemon.windsend.protocol.transport.HostResolver
import com.doraemon.windsend.protocol.transport.RouteIdentity
import com.doraemon.windsend.protocol.transport.SocketRoute
import com.doraemon.windsend.protocol.transport.SocketRouteSelector
import com.doraemon.windsend.protocol.transport.TcpDialer
import com.doraemon.windsend.protocol.transport.TcpRoutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertFailsWith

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
                        waitForRetry = {},
                    )
                    val client = WindSendClient(
                        connectionFactory = tlsConnector,
                        diagnostics = diagnostics,
                        relayConnector = relayConnector,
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
                val cachedRef = AtomicReference<RelayKdfCache?>(null)
                val relayConnector = RelayConnector(
                    tlsUpgrader = tlsConnector,
                    diagnostics = diagnostics,
                    waitForRetry = {},
                    onKdfCacheUpdated = { _, cache -> cachedRef.set(cache) },
                )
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
                        ).getOrThrow()
                    }
                }
                assertNotNull(cachedRef.get(), "KDF cache must persist even after DEVICE_OFFLINE")
                assertEquals(1, relayServer.saltMismatchResponses.get())

                // 2. DEVICE_BUSY retries starting from uncached profile must reuse the salt from attempt #1.
                relayServer.forceOffline.set(false)
                relayServer.busyResponsesRemaining.set(2)
                cachedRef.set(null)
                val conn = relayConnector.openRelayTunnel(
                    profile = uncachedProfile,
                    timeoutMs = 5_000,
                ).getOrThrow()
                conn.close()
                assertNotNull(cachedRef.get())
                assertEquals(
                    2,
                    relayServer.saltMismatchResponses.get(),
                    "Busy retries must reuse the salt derived during attempt #1 without extra salt mismatches",
                )

                val clockMs = AtomicLong()
                relayServer.onRelayRequest = { clockMs.set(4_150) }
                val cacheWrites = AtomicInteger()
                val connector = RelayConnector(
                    tlsConnector, diagnostics,
                    nowNanos = { TimeUnit.MILLISECONDS.toNanos(clockMs.get()) },
                    onKdfCacheUpdated = { _, _ ->
                        cacheWrites.incrementAndGet()
                        clockMs.addAndGet(3_000)
                        error("Cache writer unavailable")
                    },
                )
                connector.openRelayTunnel(uncachedProfile, timeoutMs = 5_000).getOrThrow().close()
                assertEquals(1, cacheWrites.get())
                assertTrue(diagnostics.recentEvents().any { it.event == "relay.kdf.enqueue_failed" })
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

    @Test
    fun `a stalled verified relay path recovers without repeating the tunnel request or clipboard write`() =
        withOpenRelay { peer, relay, profile ->
            val endpoint = DeviceEndpoint("relay.example", relay.port)
            val target = profile.copy(relayServerAddress = endpoint.authority)
            val local = InetAddress.getByName("127.0.0.1")
            val physicalLookups = AtomicInteger()
            val systemLookups = AtomicInteger()
            val wifi = object : SocketRoute {
                override val name = "wifi"
                override fun bind(socket: Socket) = Unit
                override suspend fun resolve(host: String): InetAddress {
                    if (physicalLookups.incrementAndGet() == 1) return local
                    awaitCancellation()
                }
            }
            val routes = TcpRoutes(SocketRouteSelector { _, _ -> RouteIdentity(wifi) })
            val dialer = TcpDialer(routes, systemDns = HostResolver { _, _ ->
                systemLookups.incrementAndGet()
                local
            })
            val diagnostics = DiagnosticRecorder()
            val tls = JvmTlsSocketConnector()
            val connector = RelayConnector(tls, diagnostics, tcpDialer = dialer)
            val client = WindSendClient(tls, diagnostics, relayConnector = connector)

            connector.openRelayTunnel(target, timeoutMs = 5_000).getOrThrow().close()
            assertTrue(routes.plan(endpoint, ConnectionMode.RELAY)!!.verified)
            assertEquals(0, systemLookups.get())
            client.pasteText(target, "once", "Pixel")
            assertEquals(1, peer.receivedActions.count { it == RouteAction.PASTE_TEXT })
            assertEquals("once", peer.clipboardText.get())
            assertEquals(2, relay.relayRequestsReceived.get())
            assertEquals(2, physicalLookups.get())
            assertEquals(1, systemLookups.get())
            assertTrue(routes.plan(endpoint, ConnectionMode.RELAY)!!.systemFirst)
        }

    @Test
    fun `busy retries and an offline peer preserve the shared relay path without extending its lifetime`() =
        withOpenRelay { _, relay, profile ->
            val endpoint = requireNotNull(profile.relayEndpointOrNull)
            val binds = AtomicInteger()
            val physical = object : SocketRoute {
                override val name = "wifi"
                override fun bind(socket: Socket) {
                    binds.incrementAndGet()
                    throw SocketException("unavailable")
                }
                override suspend fun resolve(host: String): InetAddress = error("unexpected DNS")
            }
            var now = 0L
            val routes = TcpRoutes(SocketRouteSelector { _, _ -> RouteIdentity(physical) }) { now }
            val connector = RelayConnector(
                JvmTlsSocketConnector(), DiagnosticRecorder(), waitForRetry = {}, tcpDialer = TcpDialer(routes),
            )
            fun plan() = requireNotNull(routes.plan(endpoint, ConnectionMode.RELAY))
            suspend fun open() = connector.openRelayTunnel(profile, timeoutMs = 5_000).getOrThrow().close()

            relay.forceOffline.set(true)
            assertFailsWith<ProtocolException.RelayDeviceOffline> { open() }
            assertTrue(!plan().verified)
            relay.forceOffline.set(false)
            open()
            assertTrue(plan().systemFirst && plan().verified)
            val initialBinds = binds.get()

            relay.busyResponsesRemaining.set(2)
            open()
            assertEquals(initialBinds, binds.get())
            now = TimeUnit.SECONDS.toNanos(25)
            relay.forceOffline.set(true)
            assertFailsWith<ProtocolException.RelayDeviceOffline> { open() }
            assertEquals(6, relay.relayRequestsReceived.get())
            assertTrue(plan().systemFirst && plan().verified)
            now = TimeUnit.SECONDS.toNanos(31)
            assertTrue(!plan().verified)
        }

    @Test
    fun `a relay retry reports the network of the final dial even on rejection`() = withOpenRelay { _, relay, profile ->
        val generation = AtomicLong(1)
        val routes = TcpRoutes(SocketRouteSelector { _, _ -> RouteIdentity(null, generation.get()) })
        val connector = RelayConnector(
            JvmTlsSocketConnector(), DiagnosticRecorder(), tcpDialer = TcpDialer(routes),
            waitForRetry = { generation.incrementAndGet() },
        )
        relay.busyResponsesRemaining.set(1)
        val success = connector.openRelayTunnel(profile, timeoutMs = 5_000)
        success.getOrThrow().close()
        assertEquals(2L, success.networkGeneration)

        relay.onRelayRequest = { if (it == 4) relay.forceOffline.set(true) }
        relay.busyResponsesRemaining.set(1)
        val failure = connector.openRelayTunnel(profile, timeoutMs = 5_000)
        assertFailsWith<ProtocolException.RelayDeviceOffline> { failure.getOrThrow() }
        assertEquals(3L, failure.networkGeneration)
    }

    @Test
    fun `busy recovery can cross the first deadline and still submit a single write`() = withOpenRelay { peer, relay, profile ->
        val attemptMs = 5_000
        val clockMs = AtomicLong()
        relay.onRelayRequest = { if (it == 1) clockMs.set(4_650) }
        relay.busyResponsesRemaining.set(1)
        val diagnostics = DiagnosticRecorder()
        val tls = JvmTlsSocketConnector()
        val client = WindSendClient(
            tls, diagnostics,
            relayConnector = RelayConnector(
                tls, diagnostics,
                nowNanos = { TimeUnit.MILLISECONDS.toNanos(clockMs.get()) },
                waitForRetry = { clockMs.addAndGet(it) },
            ),
        )
        client.pasteText(profile, "once", "Pixel", ClientTimeouts(relayConnectMs = attemptMs))
        assertEquals(5_150L, clockMs.get())
        assertEquals(2, relay.relayRequestsReceived.get())
        assertEquals(1, peer.receivedActions.count { it == RouteAction.PASTE_TEXT })
    }

    @Test
    fun `a successful bridge leaves time for the desktop TLS handshake`() = withOpenRelay { _, relay, profile ->
        val clockMs = AtomicLong()
        relay.onRelayRequest = { clockMs.set(4_400) }
        val tls = JvmTlsSocketConnector()
        val windowMs = 2_000
        val granted = AtomicInteger()
        val upgrader = TlsSocketUpgrader { socket, label, policy, deadline ->
            granted.set(deadline.remainingMillis())
            clockMs.addAndGet(950)
            tls.upgradeToTls(socket, label, policy, deadline)
        }
        RelayConnector(
            upgrader, DiagnosticRecorder(),
            nowNanos = { TimeUnit.MILLISECONDS.toNanos(clockMs.get()) },
        ).openRelayTunnel(profile, timeoutMs = 5_000).getOrThrow().close()
        assertEquals(windowMs, granted.get())
    }

    @Test
    fun `a transiently busy desktop can replenish its bridge while upload ranges still need it`() =
        withOpenRelay { peer, relay, profile ->
            val diagnostics = DiagnosticRecorder()
            val tls = JvmTlsSocketConnector()
            val client = WindSendClient(tls, diagnostics, relayConnector = RelayConnector(tls, diagnostics))
            relay.onRelayRequest = { number ->
                if (number == 2) relay.busyResponsesRemaining.set(1)
            }
            // Keep the first range in flight until another connection serves the second range.
            val secondRange = CountDownLatch(1)
            peer.beforeNextFilePart.set {
                peer.beforeNextFilePart.set { secondRange.countDown() }
                check(secondRange.await(4, TimeUnit.SECONDS))
            }
            val partBytes = 64 * 1024
            val payload = ByteArray(2 * partBytes) { (it / partBytes).toByte() }
            val entry = UploadSourceEntry(
                "recover.bin", "recover.bin", payload.size.toLong(), UploadReadMode.MEMORY,
            ) { ByteArrayByteSource(payload) }
            val result = FileUploader(diagnostics, minPartBytes = partBytes.toLong()).upload(
                plan = UploadPlan(files = listOf(entry)),
                deviceId = profile.id,
                connector = client.sessionConnector(profile, "Pixel"),
                maxConcurrency = 2,
            )
            assertEquals(3, relay.relayRequestsReceived.get())
            assertEquals(2, result.peakConnections)
            val file = peer.receivedUploads.values.single()
            assertEquals(2, file.ranges.size)
            assertArrayEquals(payload, file.bytes)
        }

    @Test
    fun `a short upload finishes without retrying a busy extra tunnel when demand drains`() = withOpenRelay { peer, relay, profile ->
        val diagnostics = DiagnosticRecorder()
        val tls = JvmTlsSocketConnector()
        val registry = DeviceRuntimeRegistry()
        val client = WindSendClient(
            tls, diagnostics,
            runtimeRegistry = registry,
            relayConnector = RelayConnector(tls, diagnostics, waitForRetry = { error("Unexpected expansion retry") }),
        )
        val expansionStarted = CountDownLatch(1)
        relay.onRelayRequest = { number ->
            if (number > 1) {
                relay.busyResponsesRemaining.set(1)
                expansionStarted.countDown()
            }
        }
        peer.beforeNextFilePart.set { check(expansionStarted.await(3, TimeUnit.SECONDS)) }
        val partBytes = 64 * 1024
        val payload = ByteArray(4 * partBytes) { it.toByte() }
        val entry = UploadSourceEntry(
            relativePath = "busy.bin", displayName = "busy.bin", sizeBytes = payload.size.toLong(),
            readMode = UploadReadMode.MEMORY, openSource = { ByteArrayByteSource(payload) },
        )
        FileUploader(diagnostics, minPartBytes = partBytes.toLong()).upload(
            plan = UploadPlan(files = listOf(entry)),
            deviceId = profile.id,
            connector = client.sessionConnector(profile, "Pixel"),
            maxConcurrency = 4,
        )
        assertEquals(2, relay.relayRequestsReceived.get())
        assertTrue(registry.stateFor(profile.id).relayReachability is EndpointReachability.Reachable)
        val file = peer.receivedUploads.values.single()
        assertArrayEquals(payload, file.bytes)
        assertEquals(4, file.ranges.size)
    }

    @Test
    fun `a silent extra tunnel leaves all download ranges on the first session`() = withOpenRelay { peer, relay, profile ->
        val diagnostics = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.DEBUG)
        val tls = JvmTlsSocketConnector()
        val registry = DeviceRuntimeRegistry()
        val client = WindSendClient(tls, diagnostics, relayConnector = RelayConnector(tls, diagnostics), runtimeRegistry = registry)
        val connector = client.sessionConnector(profile, "Pixel", timeouts = ClientTimeouts(relayConnectMs = 1_000))
        val expansionTimedOut = CountDownLatch(1)
        val releaseRelay = CountDownLatch(1)
        relay.onRelayRequest = { number ->
            if (number > 1) {
                releaseRelay.await()
            }
        }
        // Keep demand alive until an actual socket timeout, even if the first tunnel is very fast.
        peer.beforeNextFilePart.set { check(expansionTimedOut.await(4, TimeUnit.SECONDS)) }
        val partBytes = 64 * 1024
        val payload = ByteArray(4 * partBytes) { it.toByte() }
        val entry = DownloadFileEntry("remote.bin", "remote.bin", "", payload.size.toLong(), DownloadTargetBucket.FILES)
        peer.downloadableFiles[entry.remotePath] = payload
        val sink = ByteArrayByteSink(payload.size)
        val destination = object : DownloadDestinationFactory {
            override suspend fun createDirectory(relativePath: String) = error("Unexpected directory")
            override suspend fun openFileSink(entry: DownloadFileEntry) = OpenedDownloadTarget(
                sink = sink,
                descriptor = SavedDownloadItem(
                    entry.fileName, entry.relativePath, entry.sizeBytes, entry.bucket,
                    "memory://remote.bin", "application/octet-stream",
                ),
            )
        }
        try {
            FileDownloader(diagnostics, minPartBytes = partBytes.toLong()).download(
                plan = DownloadPlan(listOf(entry)),
                deviceId = profile.id,
                connector = SessionConnector { request ->
                    try {
                        connector.open(request)
                    } catch (error: ProtocolException.Timeout) {
                        expansionTimedOut.countDown()
                        throw error
                    }
                },
                destinationFactory = destination,
                maxConcurrency = 4,
            )
        } finally {
            releaseRelay.countDown()
        }
        assertTrue(sink.isCommitted)
        assertArrayEquals(payload, sink.toByteArray())
        assertEquals(2, relay.relayRequestsReceived.get())
        val expected = List(4) { Triple(entry.remotePath, it * partBytes.toLong(), (it + 1) * partBytes.toLong()) }
        assertEquals(expected, peer.downloadRequests.sortedBy { it.second })
        val event = diagnostics.recentEvents().single { it.event == "transfer.relay.reuse_existing" }
        assertEquals(DiagnosticErrorKind.TIMEOUT.name, event.fields["reason"])
        assertTrue(registry.stateFor(profile.id).relayReachability is EndpointReachability.Reachable)
    }

    @Test
    fun `a desktop still busy at the two quick retries gets one final recovery attempt`() =
        withOpenRelay { peer, relay, profile ->
            relay.busyResponsesRemaining.set(3)
            val tls = JvmTlsSocketConnector()
            val diagnostics = DiagnosticRecorder()
            val clockMs = AtomicLong()
            val connector = RelayConnector(
                tls, diagnostics,
                nowNanos = { TimeUnit.MILLISECONDS.toNanos(clockMs.get()) },
                waitForRetry = { clockMs.addAndGet(it) },
            )
            val client = WindSendClient(tls, diagnostics, relayConnector = connector)
            client.pasteText(profile, "recovered", "Pixel")
            assertEquals(3_000L, clockMs.get())
            assertEquals(4, relay.relayRequestsReceived.get())
            assertEquals(1, peer.receivedActions.count { it == RouteAction.PASTE_TEXT })
        }

    @Test
    fun `cancelling a busy retry stops before another dial`() = withOpenRelay { _, relay, profile ->
        relay.busyResponsesRemaining.set(1)
        val waiting = CompletableDeferred<Unit>()
        val connector = RelayConnector(
            JvmTlsSocketConnector(), DiagnosticRecorder(),
            waitForRetry = {
                waiting.complete(Unit)
                awaitCancellation()
            },
        )
        coroutineScope {
            val tunnel = launch { connector.openRelayTunnel(profile, timeoutMs = 5_000).getOrThrow().close() }
            withTimeout(3_000) {
                waiting.await()
                tunnel.cancelAndJoin()
            }
        }
        assertEquals(1, relay.relayRequestsReceived.get())
    }

    @Test
    fun `a late bridge cannot rescue an expired attempt or trigger a second dial`() =
        withOpenRelay { _, relay, profile ->
            val clockMs = AtomicLong()
            relay.onRelayRequest = { clockMs.set(5_001) }
            val connector = RelayConnector(
                TlsSocketUpgrader { _, _, _, _ -> error("Late TLS upgrade") }, DiagnosticRecorder(),
                nowNanos = { TimeUnit.MILLISECONDS.toNanos(clockMs.get()) },
            )
            assertFailsWith<ProtocolException.Timeout> {
                connector.openRelayTunnel(profile, timeoutMs = 5_000).getOrThrow()
            }
            assertEquals(1, relay.relayRequestsReceived.get())
        }

    @Test
    fun `a busy retry cannot finish TLS beyond the recovery cap`() = withOpenRelay { peer, relay, profile ->
        val clockMs = AtomicLong()
        relay.busyResponsesRemaining.set(1)
        relay.onRelayRequest = { clockMs.set(if (it == 1) 4_600 else 7_700) }
        val tls = JvmTlsSocketConnector()
        val connector = RelayConnector(
            TlsSocketUpgrader { socket, label, policy, deadline ->
                assertEquals(300, deadline.remainingMillis())
                clockMs.set(8_001)
                tls.upgradeToTls(socket, label, policy, deadline)
            },
            DiagnosticRecorder(),
            nowNanos = { TimeUnit.MILLISECONDS.toNanos(clockMs.get()) },
            waitForRetry = { clockMs.addAndGet(it) },
        )
        assertFailsWith<ProtocolException.Timeout> {
            connector.openRelayTunnel(profile, timeoutMs = 5_000).getOrThrow()
        }
        assertEquals(2, relay.relayRequestsReceived.get())
        assertTrue(peer.receivedActions.isEmpty())
    }

    private fun withOpenRelay(
        action: suspend (MockWindSendTlsServer, MockRelayServer, DeviceProfile) -> Unit,
    ) = runBlocking {
        val certs = TestCertificateAuthority.generateWindSendPair(fakeDomain = "relay-test.internal")
        MockWindSendTlsServer(certs).use { peer ->
            MockRelayServer(null, null, peer, RelayRouteId.fromSecretKeyHex(peer.secretKeyHex)).use { relay ->
                val profile = DeviceProfile(
                    id = "desktop", name = "Desktop", ip = "", secretKeyHex = peer.secretKeyHex,
                    trustedCertificatePem = certs.caPem, enableRelay = true, onlyUseRelay = true,
                    relayServerAddress = DeviceEndpoint("127.0.0.1", relay.port).authority,
                )
                action(peer, relay, profile)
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
        @Volatile var onRelayRequest: (Int) -> Unit = {}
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
                        onRelayRequest(relayRequestsReceived.incrementAndGet())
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
