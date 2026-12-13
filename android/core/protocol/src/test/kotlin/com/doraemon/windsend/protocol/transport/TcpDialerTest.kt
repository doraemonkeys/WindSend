package com.doraemon.windsend.protocol.transport

import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.discovery.LanProbePlan
import com.doraemon.windsend.protocol.discovery.NioLanTcpProber
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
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

class TcpDialerTest {
    @Test
    fun `a rejected network bind closes the socket and falls back on a tracked fresh socket`() = runBlocking {
        val recorder = DiagnosticRecorder()
        val sockets = mutableListOf<Socket>()
        val route = TestRoute { throw SecurityException("VPN policy") }
        val dialer = TcpDialer(SocketRouteSelector { _, _ -> route }, recorder)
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
        val dialer = TcpDialer(SocketRouteSelector { _, _ -> route })
        assertFailsWith<CancellationException> {
            dialer.connect(DeviceEndpoint(loopback.hostAddress), ConnectionMode.RELAY, deadline(), sockets::add)
        }
        assertTrue(sockets.single().isClosed)
    }

    @Test
    fun `an expired deadline prevents both the preferred and default attempts`() = runBlocking {
        val dialer = TcpDialer(SocketRouteSelector { _, _ -> error("route selection after deadline") })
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
                val summary = NioLanTcpProber(routes = routes).scanReachable(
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

    private class TestRoute(val onBind: (Socket) -> Unit) : SocketRoute {
        override val name = "test"
        override fun bind(socket: Socket) = onBind(socket)
        override fun resolve(host: String) = error("unexpected DNS lookup")
    }

    private val loopback = InetAddress.getByName("127.0.0.1")
    private fun deadline() = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
}
