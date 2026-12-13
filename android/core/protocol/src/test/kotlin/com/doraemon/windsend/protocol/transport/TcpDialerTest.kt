package com.doraemon.windsend.protocol.transport

import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.discovery.LanProbePlan
import com.doraemon.windsend.protocol.discovery.NioLanTcpProber
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TcpDialerTest {
    @Test
    fun `a rejected network bind closes the socket and falls back on a tracked fresh socket`() = runBlocking {
        val recorder = DiagnosticRecorder()
        val sockets = mutableListOf<Socket>()
        val route = TestRoute { throw SecurityException("VPN policy") }
        val dialer = TcpDialer(TcpRoutes(SocketRouteSelector { _, _ -> route }), recorder)
        ServerSocket(0, 1, loopback).use { server ->
            val endpoint = DeviceEndpoint(loopback.hostAddress, server.localPort)
            dialer.connect(endpoint, ConnectionMode.DIRECT, deadline(), sockets::add).use { live ->
                assertEquals(2, sockets.size)
                assertTrue(sockets.first().isClosed)
                assertTrue(live === sockets.last() && live.isConnected)
            }
        }
        assertEquals("tcp.network.fallback_default", recorder.recentEvents().single().event)
    }

    @Test
    fun `cancellation never starts a second dial`() = runBlocking {
        val sockets = mutableListOf<Socket>()
        val route = TestRoute { throw CancellationException("cancelled") }
        val dialer = TcpDialer(TcpRoutes(SocketRouteSelector { _, _ -> route }))
        assertFailsWith<CancellationException> {
            dialer.connect(DeviceEndpoint(loopback.hostAddress), ConnectionMode.RELAY, deadline(), sockets::add)
        }
        assertTrue(sockets.single().isClosed)
    }

    @Test
    fun `an expired deadline prevents both the preferred and default attempts`() = runBlocking {
        val dialer = TcpDialer(TcpRoutes(SocketRouteSelector { _, _ -> error("route selection after deadline") }))
        val sockets = mutableListOf<Socket>()
        assertFailsWith<SocketTimeoutException> {
            dialer.connect(DeviceEndpoint(loopback.hostAddress), ConnectionMode.DIRECT, System.nanoTime(), sockets::add)
        }
        assertTrue(sockets.isEmpty())
    }

    @Test
    fun `discovery binds before connect and can still probe when binding is denied`() = runBlocking {
        for (denied in listOf(false, true)) {
            var binds = 0
            val route = TestRoute { socket ->
                binds++
                assertFalse(socket.isConnected)
                if (denied) throw SocketException("binding denied")
            }
            val routes = SocketRouteSelector { host, mode ->
                assertEquals(loopback.hostAddress, host)
                assertEquals(ConnectionMode.DIRECT, mode)
                route
            }
            ServerSocket(0, 1, loopback).use { server ->
                val summary = NioLanTcpProber(routes = TcpRoutes(routes)).scanReachable(
                    plan = LanProbePlan(listOf(loopback.hostAddress), emptyList()),
                    port = server.localPort,
                    tcpConnectTimeoutMs = 600,
                    scanDeadlineMs = 1_500,
                ) {}
                assertEquals(1, summary.tcpHits)
                assertEquals(1, binds)
            }
        }
    }

    @Test
    fun `slow network DNS cannot hold the caller or starve the system lookup`() = runBlocking {
        val blocker = CountDownLatch(1)
        val legacyDns = BlockingDns()
        val started = CountDownLatch(1)
        val route = TestRoute(lookup = {
            legacyDns.resolve {
                started.countDown()
                // Simulate a native resolver that will not return on thread interruption.
                while (blocker.count > 0) {
                    try {
                        if (!blocker.await(4, TimeUnit.SECONDS)) break
                    } catch (_: InterruptedException) {
                        continue
                    }
                }
                loopback
            }
        }) {}
        val dialer = TcpDialer(TcpRoutes(SocketRouteSelector { _, _ -> route }))
        val sockets = mutableListOf<Socket>()
        try {
            ServerSocket(0).use { server ->
                val endpoint = DeviceEndpoint("localhost", server.localPort)
                dialer.connect(endpoint, ConnectionMode.RELAY, deadline(), sockets::add).use { live ->
                    assertTrue(live.isConnected)
                    assertEquals(0L, started.count)
                    assertEquals(2, sockets.size)
                    assertTrue(sockets.first().isClosed)
                }
            }
        } finally {
            blocker.countDown()
        }
    }

    @Test
    fun `caller cancellation during DNS closes the socket without trying the system route`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val route = TestRoute(lookup = {
            entered.complete(Unit)
            awaitCancellation()
        }) {}
        val sockets = mutableListOf<Socket>()
        val dialer = TcpDialer(TcpRoutes(SocketRouteSelector { _, _ -> route }))
        val job = async {
            dialer.connect(DeviceEndpoint("localhost"), ConnectionMode.RELAY, deadline(), sockets::add)
        }
        withTimeout(1_000) { entered.await() }
        job.cancelAndJoin()
        assertTrue(sockets.single().isClosed)
    }

    @Test
    fun `a working fallback is remembered only for the same endpoint mode and network until expiry`() = runBlocking {
        var now = 0L
        var binds = 0
        fun rejectedRoute() = TestRoute {
            binds++
            throw SocketException("network unavailable")
        }
        var selected = rejectedRoute()
        val routes = TcpRoutes(SocketRouteSelector { _, _ -> selected }) { now }
        val dialer = TcpDialer(routes)
        ServerSocket(0, 16, loopback).use { server ->
            val endpoint = DeviceEndpoint(loopback.hostAddress, server.localPort)
            suspend fun connect(mode: ConnectionMode = ConnectionMode.DIRECT) {
                dialer.connect(endpoint, mode, deadline()) {}.close()
            }
            connect()
            now = TimeUnit.SECONDS.toNanos(25)
            connect()
            assertEquals(1, binds)
            assertFalse(routes.plan(endpoint.copy(port = 1), ConnectionMode.DIRECT)!!.systemFirst)
            connect(ConnectionMode.RELAY)
            assertEquals(2, binds)
            now = TimeUnit.SECONDS.toNanos(31)
            connect()
            assertEquals(3, binds)
            selected = rejectedRoute()
            connect()
            assertEquals(4, binds)
        }
    }

    @Test
    fun `a stale cached default cannot authorize a physical retry after revocation`() {
        var selected: SocketRoute? = TestRoute {}
        val routes = TcpRoutes(SocketRouteSelector { _, _ -> selected })
        val endpoint = DeviceEndpoint(loopback.hostAddress)
        fun plan() = routes.plan(endpoint, ConnectionMode.DIRECT)
        val original = requireNotNull(plan())
        assertFalse(original.systemFirst)
        // Both attempts failing must not promote the system network.
        assertFalse(requireNotNull(plan()).systemFirst)
        routes.connected(original, original.fallbackRoute)
        val cached = requireNotNull(plan())
        assertTrue(cached.systemFirst)
        assertTrue(routes.canRetry(cached))
        routes.connected(cached, cached.fallbackRoute)
        assertFalse(requireNotNull(plan()).systemFirst)
        selected = null
        assertFalse(routes.canRetry(cached))
        assertNull(plan())
    }

    @Test
    fun `discovery retries a failed bound channel and reuses the winning path for verification`() = runBlocking {
        var binds = 0
        val route = TestRoute {
            binds++
            it.close()
        }
        val routes = TcpRoutes(SocketRouteSelector { _, _ -> route })
        val prober = NioLanTcpProber(maxConcurrentSockets = 1, routes = routes)
        ServerSocket(0, 4, loopback).use { server ->
            val endpoint = DeviceEndpoint(loopback.hostAddress, server.localPort)
            val hits = mutableListOf<String>()
            val summary = prober.scanReachable(
                LanProbePlan(listOf(endpoint.host), emptyList()), endpoint.port, 600, 1_500,
            ) { hits.add(it.ip) }
            assertEquals(1, summary.probesStarted)
            assertEquals(1, summary.routeRetries)
            assertEquals(listOf(endpoint.host), hits)
            TcpDialer(routes).connect(endpoint, ConnectionMode.DIRECT, deadline()) {}.close()
            assertEquals(1, binds)
        }
    }

    private class TestRoute(
        val lookup: suspend () -> InetAddress = { error("unexpected DNS lookup") },
        val onBind: (Socket) -> Unit,
    ) : SocketRoute {
        override val name = "test"
        override fun bind(socket: Socket) = onBind(socket)
        override suspend fun resolve(host: String) = lookup()
    }

    private val loopback = InetAddress.getByName("127.0.0.1")
    private fun deadline() = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
}
