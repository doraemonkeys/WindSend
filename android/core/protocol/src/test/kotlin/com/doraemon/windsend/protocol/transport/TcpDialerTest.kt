package com.doraemon.windsend.protocol.transport

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.client.ClientTimeouts
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.discovery.LanDiscoveryService
import com.doraemon.windsend.protocol.discovery.LanProbePlan
import com.doraemon.windsend.protocol.discovery.NioLanTcpProber
import com.doraemon.windsend.protocol.discovery.TcpReachableHost
import com.doraemon.windsend.protocol.discovery.TcpScanListener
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
    fun `a rejected bind falls back on a fresh tracked socket`() = runBlocking(DiagnosticOperationContext("bind-denied")) {
        val recorder = DiagnosticRecorder()
        val sockets = mutableListOf<Socket>()
        lateinit var rejected: Socket
        val route = TestRoute {
            rejected = it
            throw SecurityException("VPN policy")
        }
        val dialer = TcpDialer(TcpRoutes(SocketRouteSelector { _, _ -> RouteIdentity(route) }), recorder)
        ServerSocket(0, 1, loopback).use { server ->
            val endpoint = DeviceEndpoint(loopback.hostAddress, server.localPort)
            dialer.dialForTest(endpoint, ConnectionMode.DIRECT, deadline(), trackSocket = sockets::add).value.use { live ->
                assertTrue(rejected.isClosed)
                assertTrue(live === sockets.single() && live.isConnected)
            }
        }
        val event = recorder.recentEvents().single()
        assertEquals("bind-denied", event.opId)
        assertEquals(DiagnosticLevel.INFO, event.level)
        assertEquals("tcp.network.connected", event.event)
        assertEquals("BYPASS_POLICY", event.fields["firstSource"])
        assertEquals("FIRST_FAILED", event.fields["fallbackReason"])
        assertEquals("SecurityException", event.fields["firstErrorType"])
        assertEquals("SYSTEM", event.fields["selected"])
        assertEquals("system", event.fields["selectedNetwork"])
    }

    @Test
    fun `system-only dials never create route events even at trace level`() = runBlocking {
        val recorder = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.TRACE)
        val dialer = TcpDialer(diagnostics = recorder)
        ServerSocket(0, 1, loopback).use { server ->
            val endpoint = DeviceEndpoint(loopback.hostAddress, server.localPort)
            dialer.dialForTest(endpoint, ConnectionMode.DIRECT, deadline()) {}.value.close()
        }
        assertTrue(recorder.recentEvents().isEmpty())
    }

    @Test
    fun `cancellation never starts a second dial`() = runBlocking {
        val sockets = mutableListOf<Socket>()
        val route = TestRoute { sockets.add(it); throw CancellationException("cancelled") }
        val dialer = TcpDialer(TcpRoutes(SocketRouteSelector { _, _ -> RouteIdentity(route) }))
        assertFailsWith<CancellationException> {
            dialer.dialForTest(DeviceEndpoint(loopback.hostAddress), ConnectionMode.RELAY, deadline()) { error("unexpected handoff") }
        }
        assertTrue(sockets.single().isClosed)
    }

    @Test
    fun `an expired deadline prevents both the preferred and default attempts`() = runBlocking {
        val dialer = TcpDialer(TcpRoutes(SocketRouteSelector { _, _ -> error("route selection after deadline") }))
        val sockets = mutableListOf<Socket>()
        assertFailsWith<SocketTimeoutException> {
            dialer.dialForTest(DeviceEndpoint(loopback.hostAddress), ConnectionMode.DIRECT, ConnectionDeadline(0) { 0 }, trackSocket = sockets::add)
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
                RouteIdentity(route)
            }
            ServerSocket(0, 1, loopback).use { server ->
                val summary = NioLanTcpProber(routes = TcpRoutes(routes)).scanLoopback(server) {}
                assertEquals(if (denied) 1 else 0, summary.routeRetries)
                assertEquals(1, summary.tcpHits)
                assertEquals(1, binds)
            }
        }
    }

    @Test
    fun `discovery rechecks bypass after bind and falls back without a stale hint`() = runBlocking {
        lateinit var bound: Socket
        var allowPhysical = true
        val route = TestRoute { socket ->
            bound = socket
            allowPhysical = false
        }
        val routes = TcpRoutes(SocketRouteSelector { _, _ -> RouteIdentity(route.takeIf { allowPhysical }) })
        ServerSocket(0, 1, loopback).use { server ->
            val hits = mutableListOf<TcpReachableHost>()
            val summary = NioLanTcpProber(routes = routes).scanLoopback(server) { hits.add(it) }

            assertTrue(bound.isClosed)
            assertNull(bound.remoteSocketAddress, "The revoked socket must never connect")
            assertEquals(1, summary.routeRetries)
            assertEquals(1, summary.tcpHits)
            assertNull(hits.single().hint)
        }
    }

    @Test
    fun `slow network DNS cannot hold the caller or starve the system lookup`() = runBlocking {
        val blocker = CountDownLatch(1)
        val legacyDns = BlockingDns()
        val started = CountDownLatch(1)
        lateinit var bound: Socket
        val route = TestRoute(lookup = {
            legacyDns.resolveOnNetwork("localhost", 1L) {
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
        }) { bound = it }
        val dialer = TcpDialer(TcpRoutes(SocketRouteSelector { _, _ -> RouteIdentity(route) }))
        val sockets = mutableListOf<Socket>()
        try {
            ServerSocket(0).use { server ->
                val endpoint = DeviceEndpoint("localhost", server.localPort)
                dialer.dialForTest(endpoint, ConnectionMode.RELAY, deadline(), trackSocket = sockets::add).value.use { live ->
                    assertTrue(live.isConnected)
                    assertEquals(0L, started.count)
                    assertEquals(listOf(live), sockets)
                    assertTrue(bound.isClosed)
                }
            }
        } finally {
            blocker.countDown()
        }
    }

    @Test
    fun `caller cancellation during DNS closes the socket without trying the system route`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val sockets = mutableListOf<Socket>()
        val route = TestRoute(lookup = {
            entered.complete(Unit)
            awaitCancellation()
        }) { sockets.add(it) }
        val dialer = TcpDialer(TcpRoutes(SocketRouteSelector { _, _ -> RouteIdentity(route) }))
        val job = async {
            dialer.dialForTest(DeviceEndpoint("localhost"), ConnectionMode.RELAY, deadline()) { error("unexpected handoff") }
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
        val routes = TcpRoutes(SocketRouteSelector { _, _ -> RouteIdentity(selected) }) { now }
        val dialer = TcpDialer(routes)
        ServerSocket(0, 16, loopback).use { server ->
            val endpoint = DeviceEndpoint(loopback.hostAddress, server.localPort)
            suspend fun connect(mode: ConnectionMode = ConnectionMode.DIRECT) {
                val tcp = dialer.dialForTest(endpoint, mode, deadline()) {}
                tcp.verification.verify { tcp.value.close() }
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
        val routes = TcpRoutes(SocketRouteSelector { _, _ -> RouteIdentity(selected) })
        val endpoint = DeviceEndpoint(loopback.hostAddress)
        fun plan() = routes.plan(endpoint, ConnectionMode.DIRECT)
        val original = requireNotNull(plan())
        assertFalse(original.systemFirst)
        // Both attempts failing must not promote the system network.
        assertFalse(requireNotNull(plan()).systemFirst)
        routes.record(original, original.fallback, RouteOutcome.VERIFIED)
        val cached = requireNotNull(plan())
        assertTrue(cached.systemFirst)
        assertTrue(routes.current(cached))
        routes.record(cached, cached.fallback, RouteOutcome.VERIFIED)
        assertFalse(requireNotNull(plan()).systemFirst)
        selected = null
        assertFalse(routes.current(cached))
        assertNull(plan())
    }

    @Test
    fun `discovery retries a failed bound channel and reuses the winning path for verification`() = runBlocking {
        var binds = 0
        val route = TestRoute {
            binds++
            it.close()
        }
        val routes = TcpRoutes(SocketRouteSelector { _, _ -> RouteIdentity(route) })
        val prober = NioLanTcpProber(maxConcurrentSockets = 1, routes = routes)
        ServerSocket(0, 4, loopback).use { server ->
            val endpoint = DeviceEndpoint(loopback.hostAddress, server.localPort)
            val hits = mutableListOf<String>()
            var hint: RouteHint? = null
            val summary = prober.scanLoopback(server) {
                hits.add(it.ip)
                hint = it.hint
            }
            assertEquals(1, summary.probesStarted)
            assertEquals(1, summary.routeRetries)
            assertEquals(listOf(endpoint.host), hits)
            assertFalse(routes.plan(endpoint, ConnectionMode.DIRECT)!!.systemFirst)
            val recorder = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.DEBUG)
            TcpDialer(routes, recorder).dialForTest(endpoint, ConnectionMode.DIRECT, deadline(), hint) {}.value.close()
            val event = recorder.recentEvents().single()
            assertEquals(DiagnosticLevel.DEBUG, event.level)
            assertEquals("DISCOVERY_HINT", event.fields["firstSource"])
            assertEquals("false", event.fields["firstVerified"])
            assertEquals("SYSTEM", event.fields["selected"])
            assertFalse("fallbackReason" in event.fields)
            assertEquals(1, binds)
        }
    }

    private suspend fun NioLanTcpProber.scanLoopback(server: ServerSocket, listener: TcpScanListener) =
        scanReachable(
            plan = LanProbePlan(listOf(loopback.hostAddress), emptyList()),
            port = server.localPort,
            tcpConnectTimeoutMs = ClientTimeouts.DEFAULT_LAN_TCP_PROBE_TIMEOUT_MS,
            scanDeadlineMs = LanDiscoveryService.DEFAULT_SCAN_DEADLINE_MS,
            listener = listener,
        )

    private class TestRoute(
        val lookup: suspend () -> InetAddress = { error("unexpected DNS lookup") },
        val onBind: (Socket) -> Unit,
    ) : SocketRoute {
        override val name = "test"
        override fun bind(socket: Socket) = onBind(socket)
        override suspend fun resolve(host: String) = lookup()
    }

    private val loopback = InetAddress.getByName("127.0.0.1")
    private fun deadline() = ConnectionDeadline.after(2_000)
}

internal suspend fun TcpDialer.dialForTest(
    endpoint: DeviceEndpoint,
    mode: ConnectionMode,
    deadline: ConnectionDeadline,
    hint: RouteHint? = null,
    trackSocket: (Socket) -> Unit,
) = connect(selectTarget(endpoint, mode, deadline), hint, trackSocket)
