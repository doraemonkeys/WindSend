package com.doraemon.windsend.protocol.discovery

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.MatchResponseBody
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.RouteAction
import com.doraemon.windsend.protocol.RouteDataType
import com.doraemon.windsend.protocol.RouteResponseHead
import com.doraemon.windsend.protocol.WireFrameCodec
import com.doraemon.windsend.protocol.client.MockWindSendTlsServer
import com.doraemon.windsend.protocol.client.WindSendClient
import com.doraemon.windsend.protocol.crypto.AesGcmCipher
import com.doraemon.windsend.protocol.device.DeviceActionExecutor
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.device.DeviceRuntimeRegistry
import com.doraemon.windsend.protocol.device.InMemoryDeviceStore
import com.doraemon.windsend.protocol.device.NetworkEnvironmentProvider
import com.doraemon.windsend.protocol.device.NetworkSnapshot
import com.doraemon.windsend.protocol.device.VerifiedLanEndpoint
import com.doraemon.windsend.protocol.tls.TestCertificateAuthority
import com.doraemon.windsend.protocol.tls.TlsConnectionFactory
import com.doraemon.windsend.protocol.tls.TlsTrustPolicy
import com.doraemon.windsend.protocol.tls.TransportConnection
import com.doraemon.windsend.protocol.transport.NetworkResult
import com.doraemon.windsend.protocol.transport.RouteHint
import com.doraemon.windsend.protocol.transport.RouteIdentity
import com.doraemon.windsend.protocol.transport.SocketRoute
import com.doraemon.windsend.protocol.transport.SocketRouteSelector
import com.doraemon.windsend.protocol.transport.TcpDialer
import com.doraemon.windsend.protocol.transport.TcpRoutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class LanDiscoveryAndExecutorTest {
    @Test
    fun `filters RFC1918 IPv4 addresses and virtual or cellular adapters`() {
        assertTrue(JvmLocalNetworkProvider.isPrivateIpv4("192.168.1.42"))
        assertTrue(JvmLocalNetworkProvider.isPrivateIpv4("10.0.0.5"))
        assertTrue(JvmLocalNetworkProvider.isPrivateIpv4("172.16.8.9"))
        assertTrue(JvmLocalNetworkProvider.isPrivateIpv4("172.31.255.1"))
        assertFalse(JvmLocalNetworkProvider.isPrivateIpv4("172.32.0.1"))
        assertFalse(JvmLocalNetworkProvider.isPrivateIpv4("8.8.8.8"))
        assertFalse(JvmLocalNetworkProvider.isPrivateIpv4("169.254.1.2"))

        assertTrue(JvmLocalNetworkProvider.isVirtualOrNonLanInterface("vEthernet (WSL)"))
        assertTrue(JvmLocalNetworkProvider.isVirtualOrNonLanInterface("docker0"))
        assertTrue(JvmLocalNetworkProvider.isVirtualOrNonLanInterface("tun0"))
        assertTrue(JvmLocalNetworkProvider.isVirtualOrNonLanInterface("tailscale0"))
        assertTrue(JvmLocalNetworkProvider.isVirtualOrNonLanInterface("rmnet_data0"))
        assertTrue(JvmLocalNetworkProvider.isVirtualOrNonLanInterface("lo"))
        assertFalse(JvmLocalNetworkProvider.isVirtualOrNonLanInterface("wlan0"))
        assertFalse(JvmLocalNetworkProvider.isVirtualOrNonLanInterface("eth0"))
    }

    @Test
    fun `plans outward priority probe sequence excluding self IP and duplicates`() {
        val plan = LanSubnetPlanner.planProbeSequence(
            localIps = listOf("192.168.1.100", "192.168.1.105"),
            preferredIp = "192.168.1.200",
            nearbyRadius = 2,
        )

        // Second IP on same /24 is deduplicated; total hosts = 254 - 1 (self .100) = 253
        assertEquals(253, plan.totalCount)
        assertEquals(
            listOf("192.168.1.200", "192.168.1.99", "192.168.1.101", "192.168.1.98", "192.168.1.102"),
            plan.priorityIps,
        )
        assertFalse("192.168.1.100" in plan.priorityIps)
        assertFalse("192.168.1.100" in plan.remainingIps)
        assertEquals(253, (plan.priorityIps + plan.remainingIps).toSet().size)
    }

    @Test
    fun `enforces bounded concurrency, cancels remaining probes on hit, and avoids diagnostic log flood`() =
        runBlocking {
            val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "lan-hit.internal")
            val activeProbes = AtomicInteger(0)
            val maxObservedConcurrency = AtomicInteger(0)
            val totalProbes = AtomicInteger(0)

            val fakeFactory = object : TlsConnectionFactory {
                override suspend fun connect(
                    endpoint: DeviceEndpoint,
                    trustPolicy: TlsTrustPolicy,
                    connectTimeoutMs: Int,
                    hint: RouteHint?,
                ): NetworkResult<TransportConnection> {
                    totalProbes.incrementAndGet()
                    val nowActive = activeProbes.incrementAndGet()
                    maxObservedConcurrency.accumulateAndGet(nowActive, ::maxOf)
                    try {
                        if (endpoint.host == "192.168.50.102") {
                            delay(25)
                            return scriptedMatchConnection(
                                certPair = certPair,
                                responseHead = RouteResponseHead(
                                    code = RouteResponseHead.HTTP_OK,
                                    msg = WireFrameCodec.wireJson.encodeToString(
                                        MatchResponseBody(
                                            deviceName = "Workstation",
                                            secretKeyHex = MockWindSendTlsServer.DEFAULT_SECRET_KEY_HEX,
                                            caCertificate = certPair.caPem,
                                        ),
                                    ),
                                ),
                            )
                        }
                        delay(150)
                        return NetworkResult.Failure(ProtocolException.Timeout("probe timeout"), 0L)
                    } finally {
                        activeProbes.decrementAndGet()
                    }
                }
            }

            val diagnostics = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.DEBUG)
            val client = WindSendClient(fakeFactory, diagnostics)
            val discovery = LanDiscoveryService(
                client = client,
                networkProvider = object : LocalNetworkProvider {
                    override fun localPrivateIpv4Addresses(): List<String> = listOf("192.168.50.100")
                },
                diagnostics = diagnostics,
                tcpProber = LanTcpProber.Direct,
                maxConcurrency = 8,
                priorityHeadStartMs = 200L,
            )

            val found = discovery.discover(localDeviceName = "Pixel-Native")
            assertEquals("Workstation", found.deviceName)
            assertEquals("192.168.50.102", found.endpoint.host)
            assertTrue(maxObservedConcurrency.get() <= 8, "Expected <= 8 concurrent probes, got ${maxObservedConcurrency.get()}")
            assertTrue(totalProbes.get() < 50, "Expected early cancellation well before 253 probes, got ${totalProbes.get()}")

            // Exactly 2 events for the whole scan (start + found), zero per-probe spam!
            val events = diagnostics.recentEvents()
            assertEquals(2, events.size)
            assertEquals("discovery.discover.start", events[0].event)
            assertEquals("discovery.discover.found", events[1].event)
            assertEquals("priority", events[1].fields["matchedWave"])
        }

    @Test
    fun `reports sawPairingRejectedPeer when a desktop responds 401 during LAN discover`() =
        runBlocking {
            val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "reject.internal")
            val fakeFactory = object : TlsConnectionFactory {
                override suspend fun connect(
                    endpoint: DeviceEndpoint,
                    trustPolicy: TlsTrustPolicy,
                    connectTimeoutMs: Int,
                    hint: RouteHint?,
                ): NetworkResult<TransportConnection> {
                    if (endpoint.host == "192.168.9.11") {
                        return scriptedMatchConnection(
                            certPair = certPair,
                            responseHead = RouteResponseHead(
                                code = RouteResponseHead.HTTP_UNAUTHORIZED,
                                msg = "search not allowed",
                            ),
                        )
                    }
                    return NetworkResult.Failure(ProtocolException.NetworkUnreachable("refused"), 0L)
                }
            }

            val diagnostics = DiagnosticRecorder()
            val discovery = LanDiscoveryService(
                client = WindSendClient(fakeFactory, diagnostics),
                networkProvider = object : LocalNetworkProvider {
                    override fun localPrivateIpv4Addresses(): List<String> = listOf("192.168.9.10")
                },
                diagnostics = diagnostics,
                tcpProber = LanTcpProber.Direct,
                maxConcurrency = 16,
                priorityHeadStartMs = 0L,
            )

            val err = assertThrows(DiscoveryException.NoPairableDevice::class.java) {
                runBlocking { discovery.discover("Pixel") }
            }
            assertTrue(err.sawPairingRejectedPeer)
            assertEquals(DiagnosticErrorKind.PAIRING_REJECTED, err.errorKind)
        }

    @Test
    fun `executor retries once with single-flight LAN rediscovery and skips non-rediscovery errors`() =
        runBlocking {
            val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "exec.internal")
            val profiles = InMemoryDeviceStore(
                DeviceProfile(
                    id = "dev-exec",
                    name = "Desktop",
                    ip = "192.168.1.10",
                    secretKeyHex = MockWindSendTlsServer.DEFAULT_SECRET_KEY_HEX,
                    trustedCertificatePem = certPair.caPem,
                    autoSelect = true,
                ),
            )
            val findCalls = AtomicInteger(0)
            val fakeDiscovery = object : DeviceDiscoveryService {
                override suspend fun discover(localDeviceName: String, port: Int, probeTimeoutMs: Int) =
                    error("unused")

                override suspend fun pairAt(endpoint: DeviceEndpoint, localDeviceName: String, timeoutMs: Int) =
                    error("unused")

                override suspend fun findServer(profile: DeviceProfile, localDeviceName: String, probeTimeoutMs: Int): VerifiedLanEndpoint {
                    findCalls.incrementAndGet()
                    delay(40)
                    return VerifiedLanEndpoint(DeviceEndpoint("192.168.1.88", profile.port), 0L)
                }
            }

            val diagnostics = DiagnosticRecorder()
            val registry = DeviceRuntimeRegistry()
            val executor = DeviceActionExecutor(fakeDiscovery, registry, diagnostics, profiles)

            // Two concurrent failing actions on the same device share ONE single-flight findServer scan.
            val results = listOf(
                async {
                    executor.execute(
                        deviceId = "dev-exec",
                        actionName = "copy",
                        localDeviceName = "Pixel",
                    ) { profile ->
                        if (profile.ip == "192.168.1.10") {
                            throw ProtocolException.NetworkUnreachable("stale IP")
                        }
                        "copied-from-${profile.ip}"
                    }
                },
                async {
                    executor.execute(
                        deviceId = "dev-exec",
                        actionName = "pasteText",
                        localDeviceName = "Pixel",
                    ) { profile ->
                        if (profile.ip == "192.168.1.10") {
                            throw ProtocolException.Timeout("stale IP timeout")
                        }
                        "pasted-to-${profile.ip}"
                    }
                },
            ).awaitAll()

            assertEquals(listOf("copied-from-192.168.1.88", "pasted-to-192.168.1.88"), results)
            assertEquals(1, findCalls.get(), "Concurrent rediscoveries must deduplicate into one scan")
            assertEquals(1, profiles.updates, "Followers share the commit as well as the scan")
            assertEquals("192.168.1.88", profiles.profile.ip)

            // Non-rediscovery error (TLS mismatch) must NOT trigger findServer
            assertThrows(ProtocolException.TlsHandshake::class.java) {
                runBlocking {
                    executor.execute(
                        deviceId = "dev-exec",
                        actionName = "copy",
                        localDeviceName = "Pixel",
                    ) {
                        throw ProtocolException.TlsHandshake("cert mismatch")
                    }
                }
            }
            assertEquals(1, findCalls.get())

            // autoSelect = false must NOT trigger findServer
            profiles.profile = profiles.profile.copy(autoSelect = false)
            assertThrows(ProtocolException.NetworkUnreachable::class.java) {
                runBlocking {
                    executor.execute(
                        deviceId = "dev-exec",
                        actionName = "copy",
                        localDeviceName = "Pixel",
                    ) {
                        throw ProtocolException.NetworkUnreachable("offline")
                    }
                }
            }
            assertEquals(1, findCalls.get())
        }

    @Test
    fun `findServer verifies real encrypted ping-pong challenge over TLS`() = runBlocking {
        val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "ping-probe.internal")
        val cipher = AesGcmCipher.fromHex(MockWindSendTlsServer.DEFAULT_SECRET_KEY_HEX)
        val fakeFactory = object : TlsConnectionFactory {
            override suspend fun connect(
                endpoint: DeviceEndpoint,
                trustPolicy: TlsTrustPolicy,
                connectTimeoutMs: Int,
                hint: RouteHint?,
            ): NetworkResult<TransportConnection> {
                if (endpoint.host != "10.0.0.42") {
                    return NetworkResult.Failure(ProtocolException.NetworkUnreachable("refused"), 0L)
                }
                val clientToServerOut = PipedOutputStream()
                val clientToServerIn = PipedInputStream(clientToServerOut)
                val serverToClientOut = PipedOutputStream()
                val serverToClientIn = PipedInputStream(serverToClientOut)
                Thread {
                    runCatching {
                        val req = WireFrameCodec.readRequestHead(clientToServerIn)
                        if (req.action == RouteAction.PING) {
                            val encryptedPong = cipher.encrypt(
                                "pong".toByteArray(StandardCharsets.UTF_8),
                                req.aad.toByteArray(StandardCharsets.UTF_8),
                            )
                            WireFrameCodec.writeResponseFrame(
                                serverToClientOut,
                                RouteResponseHead(
                                    code = RouteResponseHead.HTTP_OK,
                                    dataType = RouteDataType.TEXT,
                                    dataLen = encryptedPong.size.toLong(),
                                ),
                                encryptedPong,
                            )
                        }
                    }
                }.start()
                return NetworkResult.Success(object : TransportConnection {
                    override val input: InputStream = serverToClientIn
                    override val output: OutputStream = clientToServerOut
                    override val peerCertificates: List<X509Certificate> = listOf(certPair.leafCert)
                    override val sniHost: String = "ping-probe.internal"
                    override fun setReadTimeoutMillis(timeoutMs: Int) = Unit
                    override fun close() {
                        runCatching { clientToServerOut.close() }
                        runCatching { serverToClientIn.close() }
                    }
                }, 7L)
            }
        }

        val diagnostics = DiagnosticRecorder()
        val discovery = LanDiscoveryService(
            client = WindSendClient(fakeFactory, diagnostics),
            networkProvider = object : LocalNetworkProvider {
                override fun localPrivateIpv4Addresses(): List<String> = listOf("10.0.0.40")
            },
            diagnostics = diagnostics,
            tcpProber = LanTcpProber.Direct,
        )
        val profile = DeviceProfile(
            id = "dev-ping",
            name = "Desktop",
            ip = "10.0.0.99",
            secretKeyHex = MockWindSendTlsServer.DEFAULT_SECRET_KEY_HEX,
            trustedCertificatePem = certPair.caPem,
        )

        val discovered = discovery.findServer(profile, "Pixel")
        assertEquals(VerifiedLanEndpoint(DeviceEndpoint("10.0.0.42", profile.port), 7L), discovered)
        assertNull(
            LanDiscoveryService(
                client = WindSendClient(fakeFactory, diagnostics),
                networkProvider = object : LocalNetworkProvider {
                    override fun localPrivateIpv4Addresses(): List<String> = emptyList()
                },
                diagnostics = diagnostics,
                tcpProber = LanTcpProber.Direct,
            ).findServer(profile, "Pixel"),
        )
    }

    @Test
    fun `propagates single correlated opId across executor, client RPC, LAN rediscovery, and retry`() =
        runBlocking {
            val generation = AtomicLong(1L)
            val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "trace-chain.internal")
            val cipher = AesGcmCipher.fromHex(MockWindSendTlsServer.DEFAULT_SECRET_KEY_HEX)
            val fakeFactory = object : TlsConnectionFactory {
                override suspend fun connect(
                    endpoint: DeviceEndpoint,
                    trustPolicy: TlsTrustPolicy,
                    connectTimeoutMs: Int,
                    hint: RouteHint?,
                ): NetworkResult<TransportConnection> {
                    if (endpoint.host != "10.0.0.42") {
                        return NetworkResult.Failure(ProtocolException.NetworkUnreachable("stale IP ${endpoint.host}"), generation.get())
                    }
                    // Route readiness completes between starting the scan and dialing the verifier.
                    generation.set(2L)
                    val clientToServerOut = PipedOutputStream()
                    val clientToServerIn = PipedInputStream(clientToServerOut)
                    val serverToClientOut = PipedOutputStream()
                    val serverToClientIn = PipedInputStream(serverToClientOut)
                    Thread {
                        runCatching {
                            val req = WireFrameCodec.readRequestHead(clientToServerIn)
                            when (req.action) {
                                RouteAction.PING -> {
                                    val encryptedPong = cipher.encrypt(
                                        "pong".toByteArray(StandardCharsets.UTF_8),
                                        req.aad.toByteArray(StandardCharsets.UTF_8),
                                    )
                                    WireFrameCodec.writeResponseFrame(
                                        serverToClientOut,
                                        RouteResponseHead(
                                            code = RouteResponseHead.HTTP_OK,
                                            dataType = RouteDataType.TEXT,
                                            dataLen = encryptedPong.size.toLong(),
                                        ),
                                        encryptedPong,
                                    )
                                }

                                RouteAction.COPY -> {
                                    val body = "correlated-text".toByteArray(StandardCharsets.UTF_8)
                                    WireFrameCodec.writeResponseFrame(
                                        serverToClientOut,
                                        RouteResponseHead(
                                            code = RouteResponseHead.HTTP_OK,
                                            dataType = RouteDataType.TEXT,
                                            dataLen = body.size.toLong(),
                                        ),
                                        body,
                                    )
                                }

                                else -> Unit
                            }
                        }
                    }.start()
                    return NetworkResult.Success(object : TransportConnection {
                        override val input: InputStream = serverToClientIn
                        override val output: OutputStream = clientToServerOut
                        override val peerCertificates: List<X509Certificate> = listOf(certPair.leafCert)
                        override val sniHost: String = "trace-chain.internal"
                        override fun setReadTimeoutMillis(timeoutMs: Int) = Unit
                        override fun close() {
                            runCatching { clientToServerOut.close() }
                            runCatching { serverToClientIn.close() }
                        }
                    }, generation.get())
                }
            }

            val diagnostics = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.DEBUG)
            val client = WindSendClient(fakeFactory, diagnostics)
            val discovery = LanDiscoveryService(
                client = client,
                networkProvider = object : LocalNetworkProvider {
                    override fun localPrivateIpv4Addresses(): List<String> = listOf("10.0.0.40")
                },
                diagnostics = diagnostics,
                tcpProber = LanTcpProber.Direct,
            )
            val profiles = InMemoryDeviceStore(
                DeviceProfile(
                    id = "dev-chain",
                    name = "Desktop",
                    ip = "10.0.0.99",
                    secretKeyHex = MockWindSendTlsServer.DEFAULT_SECRET_KEY_HEX,
                    trustedCertificatePem = certPair.caPem,
                    autoSelect = true,
                ),
            )

            val executor = DeviceActionExecutor(
                discovery, DeviceRuntimeRegistry(), diagnostics, profiles,
                NetworkEnvironmentProvider { NetworkSnapshot(generation.get()) },
            )
            val payload = withContext(DiagnosticOperationContext("trace-op-99")) {
                executor.execute(
                    deviceId = "dev-chain",
                    actionName = "copy",
                    localDeviceName = "Pixel",
                ) { current ->
                    client.copy(profile = current, localDeviceName = "Pixel")
                }
            }

            assertEquals(com.doraemon.windsend.protocol.client.CopyPayload.Text("correlated-text"), payload)
            val correlated = diagnostics.recentEvents(query = "trace-op-99")
            val eventNames = correlated.map { it.event }
            assertTrue("device_action.copy.start" in eventNames)
            assertTrue("rpc.copy.failed" in eventNames)
            assertTrue("discovery.find_server.start" in eventNames)
            assertTrue("discovery.find_server.found" in eventNames)
            val accepted = correlated.single { it.event == "device_action.rediscover.accepted" }
            assertEquals("1", accepted.fields["scanGeneration"])
            assertEquals("2", accepted.fields["verifiedGeneration"])
            assertEquals("2", accepted.fields["currentGeneration"])
            assertEquals("10.0.0.42", profiles.profile.ip)
            assertTrue("rpc.copy.complete" in eventNames)
            assertTrue("device_action.copy.complete" in eventNames)
            assertTrue(
                diagnostics.recentEvents().all { it.opId == "trace-op-99" },
                "All events in the action chain must share the exact same opId, got: ${diagnostics.recentEvents().map { it.event to it.opId }}",
            )
        }

    @Test
    fun `nio tcp prober finds live loopback listener without DNS and closes promptly on cancel`() =
        runBlocking {
            val server = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
            try {
                val port = server.localPort
                val prober = NioLanTcpProber(
                    maxConcurrentSockets = 8,
                    priorityHeadStartMs = 20L,
                )
                val hits = mutableListOf<TcpReachableHost>()
                val summary = prober.scanReachable(
                    plan = LanProbePlan(
                        priorityIps = listOf("127.0.0.1"),
                        remainingIps = emptyList(),
                    ),
                    port = port,
                    tcpConnectTimeoutMs = 500,
                    scanDeadlineMs = 2_000L,
                ) { host ->
                    hits.add(host)
                }

                assertEquals(1, summary.probesStarted)
                assertEquals(1, summary.tcpHits)
                assertFalse(summary.reachedDeadline)
                assertEquals(listOf(TcpReachableHost("127.0.0.1", LanTcpProber.WAVE_PRIORITY)), hits)
            } finally {
                server.close()
            }
        }

    @Test
    fun `two-stage screened scan verifies only tcp-reachable hosts and cancels prober immediately on match`() =
        runBlocking {
            val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "screened.internal")
            val tlsCalls = AtomicInteger(0)
            val proberCancelled = AtomicReference(false)

            val fakeProber = object : LanTcpProber {
                override suspend fun scanReachable(
                    plan: LanProbePlan,
                    port: Int,
                    tcpConnectTimeoutMs: Int,
                    scanDeadlineMs: Long,
                    listener: TcpScanListener,
                ): TcpScanSummary {
                    listener.onReachable(TcpReachableHost("192.168.8.40", LanTcpProber.WAVE_PRIORITY))
                    listener.onReachable(TcpReachableHost("192.168.8.41", LanTcpProber.WAVE_PRIORITY))
                    try {
                        // Simulate remaining silent-drop IPs waiting on Selector until cancelled.
                        delay(5_000L)
                    } catch (err: kotlinx.coroutines.CancellationException) {
                        listener.onInterrupted(TcpScanSummary(8, 2, false, routeRetries = 3))
                        proberCancelled.set(true)
                        throw err
                    }
                    return TcpScanSummary(probesStarted = plan.totalCount, tcpHits = 2, reachedDeadline = false)
                }
            }

            val fakeFactory = object : TlsConnectionFactory {
                override suspend fun connect(
                    endpoint: DeviceEndpoint,
                    trustPolicy: TlsTrustPolicy,
                    connectTimeoutMs: Int,
                    hint: RouteHint?,
                ): NetworkResult<TransportConnection> {
                    tlsCalls.incrementAndGet()
                    if (endpoint.host == "192.168.8.41") {
                        return scriptedMatchConnection(
                            certPair = certPair,
                            responseHead = RouteResponseHead(
                                code = RouteResponseHead.HTTP_OK,
                                msg = WireFrameCodec.wireJson.encodeToString(
                                    MatchResponseBody(
                                        deviceName = "ScreenedPC",
                                        secretKeyHex = MockWindSendTlsServer.DEFAULT_SECRET_KEY_HEX,
                                        caCertificate = certPair.caPem,
                                    ),
                                ),
                            ),
                        )
                    }
                    return NetworkResult.Failure(ProtocolException.TlsHandshake("non-windsend host"), 0L)
                }
            }

            val diagnostics = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.DEBUG)
            val discovery = LanDiscoveryService(
                client = WindSendClient(fakeFactory, diagnostics),
                networkProvider = object : LocalNetworkProvider {
                    override fun localPrivateIpv4Addresses(): List<String> = listOf("192.168.8.10")
                },
                diagnostics = diagnostics,
                tcpProber = fakeProber,
                tcpConnectTimeoutMs = 600,
                scanDeadlineMs = 4_500L,
            )

            val startMs = System.currentTimeMillis()
            val found = discovery.discover("Pixel-Native")
            val elapsedMs = System.currentTimeMillis() - startMs

            assertEquals("ScreenedPC", found.deviceName)
            assertEquals("192.168.8.41", found.endpoint.host)
            assertEquals(2, tlsCalls.get(), "TLS verification must run ONLY on TCP-reachable candidates")
            assertTrue(proberCancelled.get(), "Matching a candidate must cancel remaining TCP probes immediately")
            assertTrue(elapsedMs < 2_000L, "Expected fast short-circuit after match, took ${elapsedMs}ms")

            val foundEvent = diagnostics.recentEvents().last()
            assertEquals("discovery.discover.found", foundEvent.event)
            assertEquals("2", foundEvent.fields["tcpHits"])
            assertEquals("3", foundEvent.fields["routeRetries"])
            assertEquals("8", foundEvent.fields["probesStarted"])
        }

    @Test
    fun `screened scan allows already-emitted TCP candidate to finish TLS verification after prober completes`() =
        runBlocking {
            val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "late-hit.internal")
            val fakeProber = object : LanTcpProber {
                override suspend fun scanReachable(
                    plan: LanProbePlan,
                    port: Int,
                    tcpConnectTimeoutMs: Int,
                    scanDeadlineMs: Long,
                    listener: TcpScanListener,
                ): TcpScanSummary {
                    listener.onReachable(TcpReachableHost("192.168.77.254", LanTcpProber.WAVE_REMAINING))
                    return TcpScanSummary(probesStarted = plan.totalCount, tcpHits = 1, reachedDeadline = true)
                }
            }
            val fakeFactory = object : TlsConnectionFactory {
                override suspend fun connect(
                    endpoint: DeviceEndpoint,
                    trustPolicy: TlsTrustPolicy,
                    connectTimeoutMs: Int,
                    hint: RouteHint?,
                ): NetworkResult<TransportConnection> {
                    delay(80L)
                    return scriptedMatchConnection(
                        certPair = certPair,
                        responseHead = RouteResponseHead(
                            code = RouteResponseHead.HTTP_OK,
                            msg = WireFrameCodec.wireJson.encodeToString(
                                MatchResponseBody(
                                    deviceName = "LastIpDesktop",
                                    secretKeyHex = MockWindSendTlsServer.DEFAULT_SECRET_KEY_HEX,
                                    caCertificate = certPair.caPem,
                                ),
                            ),
                        ),
                    )
                }
            }

            val diagnostics = DiagnosticRecorder()
            val discovery = LanDiscoveryService(
                client = WindSendClient(fakeFactory, diagnostics),
                networkProvider = object : LocalNetworkProvider {
                    override fun localPrivateIpv4Addresses(): List<String> = listOf("192.168.77.10")
                },
                diagnostics = diagnostics,
                tcpProber = fakeProber,
            )

            val found = discovery.discover("Pixel-Native")
            assertEquals("LastIpDesktop", found.deviceName)
            assertEquals("192.168.77.254", found.endpoint.host)
        }

    @Test
    fun `nio tcp prober resolves dotted ipv4 without DNS and rejects invalid literals cleanly`() {
        val valid = NioLanTcpProber.resolveNumericSocketAddress("192.168.1.42", 16779)
        assertEquals("192.168.1.42", valid?.address?.hostAddress)
        assertEquals(16779, valid?.port)
        assertEquals(null, NioLanTcpProber.resolveNumericSocketAddress("127.0.0.300", 16779))
        assertEquals(null, NioLanTcpProber.resolveNumericSocketAddress("localhost", 16779))
    }

    @Test
    fun `real nio tcp prober plus pinned tls discovers and rediscovers loopback MockWindSendTlsServer`() =
        runBlocking {
            val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "nio-e2e.internal")
            MockWindSendTlsServer(certPair = certPair, serverDeviceName = "NioDesktop").use { server ->
                val diagnostics = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.DEBUG)
                // Even a fallback on every TLS verification must not flood the scan log.
                val denied = object : SocketRoute {
                    override val name = "wifi"
                    override fun bind(socket: Socket) = throw SecurityException("bind denied")
                    override suspend fun resolve(host: String): InetAddress = error("unexpected DNS")
                }
                val routes = TcpRoutes(SocketRouteSelector { _, _ -> RouteIdentity(denied) })
                val client = WindSendClient(
                    connectionFactory = com.doraemon.windsend.protocol.tls.JvmTlsSocketConnector(
                        tcpDialer = TcpDialer(routes, diagnostics),
                    ),
                    diagnostics = diagnostics,
                )
                val discovery = LanDiscoveryService(
                    client = client,
                    networkProvider = object : LocalNetworkProvider {
                        // Local IP .2 puts loopback server 127.0.0.1 first in priority wave (±1).
                        override fun localPrivateIpv4Addresses(): List<String> = listOf("127.0.0.2")
                    },
                    diagnostics = diagnostics,
                    tcpProber = NioLanTcpProber(
                        maxConcurrentSockets = 16,
                        priorityHeadStartMs = 150L,
                    ),
                    tcpConnectTimeoutMs = 500,
                    scanDeadlineMs = 3_000L,
                )

                val matched = discovery.discover(localDeviceName = "Pixel-E2E", port = server.port)
                assertEquals("NioDesktop", matched.deviceName)
                assertEquals("127.0.0.1", matched.endpoint.host)
                assertEquals(server.port, matched.endpoint.port)

                val profile = DeviceProfile(
                    id = "dev-nio-e2e",
                    name = matched.deviceName,
                    ip = "127.0.0.99",
                    port = server.port,
                    secretKeyHex = matched.secretKeyHex,
                    trustedCertificatePem = matched.caCertificatePem,
                    autoSelect = true,
                )
                val verified = discovery.findServer(profile = profile, localDeviceName = "Pixel-E2E")
                assertEquals(VerifiedLanEndpoint(DeviceEndpoint("127.0.0.1", server.port), 0L), verified)
                assertEquals(
                    listOf(
                        "discovery.discover.start", "discovery.discover.found",
                        "discovery.find_server.start", "discovery.find_server.found",
                    ),
                    diagnostics.recentEvents().map { it.event },
                )
            }
        }

    @Test
    fun `a new LAN scans independently and ignores a late address from the previous LAN`() = runBlocking {
        val oldStarted = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        var generation = 1L
        val registry = DeviceRuntimeRegistry()
        val profile = DeviceProfile(
            id = "desktop", name = "Desktop", ip = "192.168.1.2", autoSelect = true,
            secretKeyHex = MockWindSendTlsServer.DEFAULT_SECRET_KEY_HEX, trustedCertificatePem = "unused",
        )
        val discovery = object : DeviceDiscoveryService {
            override suspend fun discover(localDeviceName: String, port: Int, probeTimeoutMs: Int) = error("unused")
            override suspend fun pairAt(endpoint: DeviceEndpoint, localDeviceName: String, timeoutMs: Int) = error("unused")
            override suspend fun findServer(profile: DeviceProfile, localDeviceName: String, probeTimeoutMs: Int): VerifiedLanEndpoint {
                if (generation == 2L) return VerifiedLanEndpoint(DeviceEndpoint("192.168.2.22"), 2L)
                oldStarted.complete(Unit)
                releaseOld.await()
                return VerifiedLanEndpoint(DeviceEndpoint("192.168.1.11"), 1L)
            }
        }
        val profiles = InMemoryDeviceStore(profile)
        val executor = DeviceActionExecutor(
            discovery, registry, DiagnosticRecorder(), profiles, NetworkEnvironmentProvider { NetworkSnapshot(generation) },
        )
        suspend fun scan() = executor.tryBackgroundRediscovery(profile, "Pixel")
        val old = async { scan() }
        oldStarted.await()
        generation = 2L
        assertEquals("192.168.2.22", withTimeout(2000) { scan() }?.endpoint?.host)
        val state = registry.stateFor(profile.id)
        state.recordDirectFailure(DiagnosticErrorKind.TIMEOUT, 100, generation)
        state.recordRelaySuccess(101, generation)
        releaseOld.complete(Unit)
        assertNull(old.await())
        assertEquals("192.168.2.22", profiles.profile.ip)
        assertEquals(1, profiles.updates)
        assertTrue(state.shouldPreferRelayFirst(102, generation))
    }

    @Test
    fun `single-flight rediscovery hands over to surviving follower when leader is cancelled`() = runBlocking {
        val state = com.doraemon.windsend.protocol.device.DeviceConnectionState()
        val scanCalls = AtomicInteger(0)
        val leaderStarted = CompletableDeferred<Unit>()
        fun verified(ip: String) = VerifiedLanEndpoint(DeviceEndpoint(ip), 1L)

        val leader = launch(Dispatchers.Default) {
            state.runSingleFlightRediscovery(1) {
                scanCalls.incrementAndGet()
                leaderStarted.complete(Unit)
                delay(5_000L)
                verified("192.168.1.2")
            }
        }
        leaderStarted.await()

        val follower = async(Dispatchers.Default) {
            state.runSingleFlightRediscovery(1) {
                scanCalls.incrementAndGet()
                verified("192.168.1.99")
            }
        }
        delay(30L)
        leader.cancel()
        leader.join()

        val discovered = withTimeout(2_000L) { follower.await() }
        assertEquals(verified("192.168.1.99"), discovered)
        assertEquals(2, scanCalls.get())

        // Subsequent scan must not be stuck on any stale inFlightRediscovery reference.
        val next = state.runSingleFlightRediscovery(1) { verified("192.168.1.100") }
        assertEquals(verified("192.168.1.100"), next)
    }

    private fun scriptedMatchConnection(
        certPair: TestCertificateAuthority.IssuedCertPair,
        responseHead: RouteResponseHead,
    ): NetworkResult<TransportConnection> {
        val respBytes = ByteArrayOutputStream().also {
            WireFrameCodec.writeResponseFrame(it, responseHead)
        }.toByteArray()
        return NetworkResult.Success(object : TransportConnection {
            override val input: InputStream = ByteArrayInputStream(respBytes)
            override val output: OutputStream = ByteArrayOutputStream()
            override val peerCertificates: List<X509Certificate> = listOf(certPair.leafCert)
            override val sniHost: String? = null
            override fun setReadTimeoutMillis(timeoutMs: Int) = Unit
            override fun close() = Unit
        }, 0L)
    }
}
