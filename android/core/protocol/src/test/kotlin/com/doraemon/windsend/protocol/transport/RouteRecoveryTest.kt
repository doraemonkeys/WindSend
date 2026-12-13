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
import java.util.concurrent.TimeUnit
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
    private fun deadline(ms: Long) = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms)

    @Test
    fun `the verified system route retains the whole budget on a repeated slow lookup`() = runBlocking {
        val dialer = TcpDialer(routes, systemDns = HostResolver { _, _ -> delay(360); local })
        ServerSocket(0, 4, local).use { server ->
            val endpoint = DeviceEndpoint("slow.example", server.localPort)
            repeat(2) {
                val attempt = RouteAttempt()
                attempt.verify {
                    dialer.connect(endpoint, RELAY, deadline(600), attempt) {}.use { assertTrue(it.isConnected) }
                }
            }
            assertEquals(1, physical.binds)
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
                connector.connect(endpoint, TlsTrustPolicy.BootstrapPairing, 2000)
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
            assertEquals(2, physical.binds)
        }
    }

    @Test
    fun `failure after a previously verified TCP path evicts its preference without replay`() = runBlocking {
        val dialer = TcpDialer(routes)
        ServerSocket(0, 4, local).use { server ->
            val endpoint = DeviceEndpoint(local.hostAddress, server.localPort)
            val first = RouteAttempt()
            first.verify { dialer.connect(endpoint, DIRECT, deadline(1000), first) {}.close() }
            assertTrue(routes.plan(endpoint, DIRECT)!!.systemFirst)
            val second = RouteAttempt()
            assertFailsWith<SocketException> {
                second.verify {
                    dialer.connect(endpoint, DIRECT, deadline(1000), second) {}.close()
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
            dialer.connect(endpoint, RELAY, deadline(2000), trackSocket = tracked::add).use {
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
            dialer.connect(DeviceEndpoint("pending.example"), RELAY, deadline(5000)) { error("unexpected handoff") }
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
        val attempt = RouteAttempt()
        assertFailsWith<SocketException> {
            dialer.connect(DeviceEndpoint("changing.example"), DIRECT, deadline(1000), attempt) {}
        }
        assertEquals(1L, attempt.generation)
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
                TcpDialer(delayed).connect(DeviceEndpoint(local.hostAddress), DIRECT, deadline(50)) { error("late") }
            }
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
