package com.doraemon.windsend.protocol.transport

import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.client.MockWindSendTlsServer
import com.doraemon.windsend.protocol.client.WindSendClient
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.discovery.LanProbePlan
import com.doraemon.windsend.protocol.discovery.NioLanTcpProber
import com.doraemon.windsend.protocol.tls.JvmTlsSocketConnector
import com.doraemon.windsend.protocol.tls.TestCertificateAuthority
import com.doraemon.windsend.protocol.tls.TlsTrustPolicy
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transfer.ConnectionMode.DIRECT
import com.doraemon.windsend.protocol.transfer.ConnectionMode.RELAY
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RouteRecoveryTest {
    private val local = InetAddress.getByName("127.0.0.1")
    private val physical = object : SocketRoute {
        override val name = "wifi"
        var binds = 0
        override fun bind(socket: Socket) {
            binds++
            throw SocketException("unavailable")
        }
        override suspend fun resolve(host: String) = error("unavailable")
    }
    private val routes = TcpRoutes(SocketRouteSelector { _, _ -> RouteIdentity(physical) })
    private fun deadline(ms: Long) = ConnectionDeadline.after(ms)

    @Test
    fun `a proven route gets a longer lead while short probes still leave time for recovery`() {
        val endpoint = DeviceEndpoint("relay.example")
        val initial = routes.plan(endpoint, RELAY)!!
        routes.record(initial, Path.SYSTEM, RouteOutcome.VERIFIED)
        val verified = routes.plan(endpoint, RELAY)!!
        assertEquals(250L, initial.fallbackDelayMs(5000))
        assertEquals(1000L, verified.fallbackDelayMs(5000))
        assertEquals(50L, initial.fallbackDelayMs(100))
        assertEquals(75L, verified.fallbackDelayMs(100))

        val lan = routes.plan(DeviceEndpoint("192.168.1.2"), DIRECT)!!
        routes.record(lan, Path.PHYSICAL, RouteOutcome.VERIFIED)
        assertEquals(500L, routes.plan(lan.key.endpoint, DIRECT)!!.fallbackDelayMs(2000))
    }

    @Test
    fun `a verified system route keeps its lead during a repeated slow lookup`() = runBlocking {
        val dialer = TcpDialer(routes, systemDns = HostResolver { _, _ -> delay(360); local })
        ServerSocket(0, 4, local).use { server ->
            val endpoint = DeviceEndpoint("slow.example", server.localPort)
            repeat(2) {
                val tcp = dialer.dialForTest(endpoint, RELAY, deadline(600)) {}
                tcp.verification.verify {
                    tcp.value.use { assertTrue(it.isConnected) }
                }
            }
            assertEquals(1, physical.binds)
        }
    }

    @Test
    fun `a verified route may still win after the backup has already failed`() = runBlocking {
        val backup = CompletableDeferred<Unit>()
        val wifi = object : SocketRoute {
            override val name = "wifi"
            override fun bind(socket: Socket) {
                backup.complete(Unit)
                throw SocketException("wifi unavailable")
            }
            override suspend fun resolve(host: String) = error("unavailable")
        }
        val candidate = TcpRoutes(SocketRouteSelector { _, _ -> RouteIdentity(wifi) })
        val dialer = TcpDialer(candidate, systemDns = HostResolver { _, _ ->
            backup.await()
            local
        })
        ServerSocket(0, 2, local).use { server ->
            val endpoint = DeviceEndpoint("relay.example", server.localPort)
            candidate.record(candidate.plan(endpoint, RELAY)!!, Path.SYSTEM, RouteOutcome.VERIFIED)
            val tracked = mutableListOf<Socket>()
            dialer.dialForTest(endpoint, RELAY, deadline(2500), trackSocket = tracked::add).value.use {
                assertTrue(it === tracked.single() && it.isConnected)
                assertTrue(candidate.plan(endpoint, RELAY)!!.systemFirst)
            }
        }
    }

    @Test
    fun `a revoked physical backup cannot mask the verified system dial failure`() = runBlocking {
        val allowed = AtomicBoolean(true)
        val candidate = TcpRoutes(SocketRouteSelector { _, _ ->
            if (allowed.get()) RouteIdentity(physical, 1) else RouteIdentity(null, 2)
        })
        val endpoint = DeviceEndpoint("relay.example")
        candidate.record(candidate.plan(endpoint, RELAY)!!, Path.SYSTEM, RouteOutcome.VERIFIED)
        val dialer = TcpDialer(candidate, systemDns = HostResolver { _, _ ->
            allowed.set(false)
            throw SocketTimeoutException("system lookup failed")
        })
        val failure = assertFailsWith<SocketTimeoutException> {
            dialer.dialForTest(endpoint, RELAY, deadline(2000)) { error("unexpected handoff") }
        }
        assertEquals("system lookup failed", failure.message)
        assertEquals(0, physical.binds)
    }

    @Test
    fun `revoking bypass during physical DNS prevents a late connect and stale route publication`() = runBlocking {
        val allowed = AtomicBoolean(true)
        val wifi = object : SocketRoute {
            override val name = "wifi"
            lateinit var bound: Socket
            override fun bind(socket: Socket) { bound = socket }
            override suspend fun resolve(host: String): InetAddress {
                allowed.set(false)
                return local
            }
        }
        val candidate = TcpRoutes(SocketRouteSelector { _, _ ->
            if (allowed.get()) RouteIdentity(wifi, 1) else RouteIdentity(null, 2)
        })
        val dialer = TcpDialer(candidate, systemDns = HostResolver { _, _ -> local })
        ServerSocket(0, 2, local).use { server ->
            val endpoint = DeviceEndpoint("relay.example", server.localPort)
            val tcp = dialer.dialForTest(endpoint, RELAY, deadline(2000)) {}
            tcp.verification.verify { tcp.value.close() }
            assertTrue(wifi.bound.isClosed && !wifi.bound.isConnected)
            assertEquals(2L, tcp.networkGeneration)
            allowed.set(true)
            assertFalse(candidate.plan(endpoint, RELAY)!!.verified)
        }
    }

    @Test
    fun `a TCP listener rejecting TLS is never a verified fallback`() = runBlocking {
        val connector = JvmTlsSocketConnector(tcpDialer = TcpDialer(routes))
        ServerSocket(0, 2, local).use { server ->
            val endpoint = DeviceEndpoint(local.hostAddress, server.localPort)
            server.soTimeout = 3000
            val peer = async(Dispatchers.IO) { server.accept().close() }
            assertFailsWith<ProtocolException> {
                connector.connect(endpoint, TlsTrustPolicy.BootstrapPairing, 2000).getOrThrow()
            }
            peer.await()
            assertFalse(routes.plan(endpoint, DIRECT)!!.systemFirst)
        }
    }

    @Test
    fun `pairing teaches the next dial only after the match response validates`() = runBlocking {
        val certs = TestCertificateAuthority.generateWindSendPair(fakeDomain = "pairing.internal")
        val client = WindSendClient(JvmTlsSocketConnector(tcpDialer = TcpDialer(routes)), DiagnosticRecorder())
        MockWindSendTlsServer(certPair = certs, allowMatch = false).use { server ->
            val endpoint = DeviceEndpoint(local.hostAddress, server.port)
            assertFailsWith<ProtocolException.PairingRejected> { client.match(endpoint, "Pixel") }
            assertFalse(routes.plan(endpoint, DIRECT)!!.systemFirst)
            server.allowMatch = true
            client.match(endpoint, "Pixel")
            assertTrue(routes.plan(endpoint, DIRECT)!!.systemFirst)
            client.match(endpoint, "Pixel")
            server.allowMatch = false
            assertFailsWith<ProtocolException.PairingRejected> { client.match(endpoint, "Pixel") }
            assertTrue(routes.plan(endpoint, DIRECT)!!.systemFirst)
            assertEquals(2, physical.binds)
        }
    }

    @Test
    fun `closing a socket to cancel a blocked TLS handshake preserves the verified path`() = runBlocking {
        val certs = TestCertificateAuthority.generateWindSendPair(fakeDomain = "cancel.internal")
        val connector = JvmTlsSocketConnector(tcpDialer = TcpDialer(routes))
        ServerSocket(0, 2, local).use { listener ->
            listener.soTimeout = 3000
            val endpoint = DeviceEndpoint(local.hostAddress, listener.localPort)
            routes.record(routes.plan(endpoint, DIRECT)!!, Path.SYSTEM, RouteOutcome.VERIFIED)
            val job = async(Dispatchers.IO) {
                connector.connect(endpoint, TlsTrustPolicy.PinnedCa(certs.caPem), 5000)
            }
            listener.accept().use { peer ->
                peer.soTimeout = 3000
                // A byte of ClientHello proves that the dial completed and TLS now owns the socket.
                assertTrue(peer.getInputStream().read() >= 0)
                withTimeout(2000) { job.cancelAndJoin() }
                assertTrue(routes.plan(endpoint, DIRECT)!!.systemFirst)
            }
        }
    }

    @Test
    fun `an unresponsive verified system route yields to recovered wifi within the same dial`() = runBlocking {
        val wifi = object : SocketRoute {
            override val name = "wifi"
            override fun bind(socket: Socket) = Unit
            override suspend fun resolve(host: String) = local
        }
        val candidate = TcpRoutes(SocketRouteSelector { _, _ -> RouteIdentity(wifi) })
        val stopped = CompletableDeferred<Unit>()
        val dialer = TcpDialer(candidate, systemDns = HostResolver { _, _ ->
            try {
                awaitCancellation()
            } finally {
                stopped.complete(Unit)
            }
        })
        ServerSocket(0, 2, local).use { server ->
            val endpoint = DeviceEndpoint("relay.example", server.localPort)
            candidate.record(candidate.plan(endpoint, RELAY)!!, Path.SYSTEM, RouteOutcome.VERIFIED)
            val tracked = mutableListOf<Socket>()
            withTimeout(2500) {
                val tcp = dialer.dialForTest(endpoint, RELAY, deadline(5000), trackSocket = tracked::add)
                tcp.verification.verify {
                    tcp.value.use {
                        assertTrue(it === tracked.single() && it.isConnected)
                        assertTrue(stopped.isCompleted)
                        assertTrue(candidate.plan(endpoint, RELAY)!!.systemFirst)
                    }
                }
            }
            val plan = candidate.plan(endpoint, RELAY)!!
            assertTrue(plan.verified && !plan.systemFirst)
        }
    }

    @Test
    fun `failure after a previously verified TCP path evicts its preference without replay`() = runBlocking {
        val dialer = TcpDialer(routes)
        ServerSocket(0, 4, local).use { server ->
            val endpoint = DeviceEndpoint(local.hostAddress, server.localPort)
            val first = dialer.dialForTest(endpoint, DIRECT, deadline(1000)) {}
            first.verification.verify { first.value.close() }
            assertTrue(routes.plan(endpoint, DIRECT)!!.systemFirst)
            val second = dialer.dialForTest(endpoint, DIRECT, deadline(1000)) {}
            assertFailsWith<SocketException> {
                second.verification.verify {
                    second.value.close()
                    throw SocketException("wrong peer")
                }
            }
            assertEquals(1, physical.binds)
            assertFalse(routes.plan(endpoint, DIRECT)!!.systemFirst)
        }
    }

    @Test
    fun `the first route may finish after the alternative starts and owns the only handed off socket`() = runBlocking {
        val backupStarted = CompletableDeferred<Unit>()
        val backupStopped = CompletableDeferred<Unit>()
        val slowPhysical = object : SocketRoute {
            override val name = "wifi"
            lateinit var bound: Socket
            override fun bind(socket: Socket) { bound = socket }
            override suspend fun resolve(host: String): InetAddress {
                backupStarted.await()
                return local
            }
        }
        val candidate = TcpRoutes(SocketRouteSelector { _, _ -> RouteIdentity(slowPhysical) })
        val dialer = TcpDialer(candidate, systemDns = HostResolver { _, _ ->
            backupStarted.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                backupStopped.complete(Unit)
            }
        })
        ServerSocket(0, 4, local).use { server ->
            val tracked = mutableListOf<Socket>()
            val endpoint = DeviceEndpoint("slow.example", server.localPort)
            dialer.dialForTest(endpoint, RELAY, deadline(2000), trackSocket = tracked::add).value.use {
                assertTrue(it === slowPhysical.bound && it === tracked.single())
                assertTrue(it.isConnected && !it.isClosed)
                assertTrue(backupStopped.isCompleted)
            }
        }
    }

    @Test
    fun `cancellation stops both pending routes and never hands a socket to TLS`() = runBlocking {
        val primaryStarted = CompletableDeferred<Socket>()
        val backupStarted = CompletableDeferred<Unit>()
        val primary = object : SocketRoute {
            override val name = "wifi"
            override fun bind(socket: Socket) { primaryStarted.complete(socket) }
            override suspend fun resolve(host: String): InetAddress = awaitCancellation()
        }
        val candidate = TcpRoutes(SocketRouteSelector { _, _ -> RouteIdentity(primary) })
        val dialer = TcpDialer(candidate, systemDns = HostResolver { _, _ ->
            backupStarted.complete(Unit)
            awaitCancellation()
        })
        val operation = async {
            dialer.dialForTest(DeviceEndpoint("pending.example"), RELAY, deadline(5000)) { error("unexpected handoff") }
        }
        withTimeout(2000) {
            val socket = primaryStarted.await()
            backupStarted.await()
            operation.cancelAndJoin()
            assertTrue(socket.isClosed)
        }
    }

    @Test
    fun `the recorded generation is selected after readiness and stays fixed during the dial`() = runBlocking {
        var generation = 0L
        val selector = object : SocketRouteSelector {
            override fun select(host: String, mode: ConnectionMode) = RouteIdentity(null, generation)
            override fun readiness(host: String, mode: ConnectionMode): suspend () -> Unit = { generation++ }
        }
        val dialer = TcpDialer(TcpRoutes(selector), systemDns = HostResolver { _, selected ->
            assertEquals(1L, selected)
            generation++
            throw SocketException("lost network")
        })
        val result = JvmTlsSocketConnector(tcpDialer = dialer).connect(
            DeviceEndpoint("changing.example"), TlsTrustPolicy.BootstrapPairing, 1000,
        )
        assertFailsWith<ProtocolException.NetworkUnreachable> { result.getOrThrow() }
        assertEquals(1L, result.networkGeneration)
        assertEquals(2L, generation)
    }

    @Test
    fun `route readiness shares the deadline and cannot open late sockets`() = runBlocking {
        val selector = object : SocketRouteSelector {
            override fun select(host: String, mode: ConnectionMode) =
                error("routing after deadline")
            override fun readiness(host: String, mode: ConnectionMode): suspend () -> Unit =
                { awaitCancellation() }
        }
        val delayed = TcpRoutes(selector)
        withTimeout(1000) {
            assertFailsWith<SocketTimeoutException> {
                TcpDialer(delayed).dialForTest(DeviceEndpoint(local.hostAddress), DIRECT, deadline(50)) { error("late") }
            }
            val failed = JvmTlsSocketConnector(tcpDialer = TcpDialer(delayed)).connect(
                DeviceEndpoint(local.hostAddress), TlsTrustPolicy.BootstrapPairing, 50,
            )
            assertEquals(null, failed.networkGeneration)
            assertFailsWith<ProtocolException.Timeout> { failed.getOrThrow() }
            val scan = NioLanTcpProber(routes = delayed)
            val summary = scan.scanReachable(
                LanProbePlan(listOf(local.hostAddress), emptyList()),
                6779, 600, 50,
            ) { error("late probe") }
            assertTrue(summary.reachedDeadline)
            assertEquals(0, summary.probesStarted)
        }
    }
}
