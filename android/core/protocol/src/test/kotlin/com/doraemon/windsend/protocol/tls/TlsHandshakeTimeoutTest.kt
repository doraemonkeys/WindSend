package com.doraemon.windsend.protocol.tls

import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.transport.ConnectionDeadline
import com.doraemon.windsend.protocol.transport.RouteIdentity
import com.doraemon.windsend.protocol.transport.SocketRoute
import com.doraemon.windsend.protocol.transport.SocketRouteSelector
import com.doraemon.windsend.protocol.transport.TcpDialer
import com.doraemon.windsend.protocol.transport.TcpRoutes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSocket
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TlsHandshakeTimeoutTest {
    private val local = InetAddress.getByName("127.0.0.1")
    private val nowNanos = AtomicLong()
    private val connector = JvmTlsSocketConnector(nowNanos = nowNanos::get)

    @Test
    fun `direct TLS accepts a verified handshake finishing after the TCP budget`() =
        withLateHandshake { endpoint, policy ->
            connector.connect(endpoint, policy, BUDGET_MS).getOrThrow().use {
                assertTrue(it.peerCertificates.isNotEmpty())
            }
        }

    @Test
    fun `bridged TLS still rejects a handshake finishing after the relay deadline`() =
        withLateHandshake { endpoint, policy ->
            Socket(local, endpoint.port).use { socket ->
                val deadline = ConnectionDeadline.after(BUDGET_MS.toLong(), nowNanos::get)
                assertFailsWith<ProtocolException.Timeout> {
                    connector.upgradeToTls(socket, endpoint, policy, deadline).close()
                }
                assertTrue(socket.isClosed)
            }
        }

    @Test
    fun `a silent direct peer gets only the time remaining after TCP per read`() {
        assertTrue(firstByteOnDirectTimeout(remainingMsAfterTcp = 300) >= 0)
    }

    @Test
    fun `no ClientHello is sent if TCP uses the entire budget`() {
        assertEquals(-1, firstByteOnDirectTimeout(remainingMsAfterTcp = 0))
    }

    private fun firstByteOnDirectTimeout(remainingMsAfterTcp: Int): Int = runBlocking {
        val route = object : SocketRoute {
            override val name = "loopback"
            var bound: Socket? = null
            override fun bind(socket: Socket) { bound = socket }
            override suspend fun resolve(host: String) = local
        }
        val routes = TcpRoutes(SocketRouteSelector { _, _ -> RouteIdentity(route) })
        // Advance at the TCP handoff, independent of the number of earlier clock reads.
        val elapsed = TimeUnit.MILLISECONDS.toNanos((LONG_CONNECT_MS - remainingMsAfterTcp).toLong())
        val client = JvmTlsSocketConnector(
            tcpDialer = TcpDialer(routes),
            nowNanos = { if (route.bound?.isConnected == true) elapsed else 0L },
        )
        ServerSocket(0, 1, local).use { listener ->
            val endpoint = DeviceEndpoint(local.hostAddress, listener.localPort)
            // Reusing the full connect timeout or passing zero to SO_TIMEOUT would hit this guard.
            withTimeout(FIXTURE_TIMEOUT_MS.toLong()) {
                val failure = assertFailsWith<ProtocolException.Timeout> {
                    client.connect(endpoint, TlsTrustPolicy.BootstrapPairing, LONG_CONNECT_MS).getOrThrow().close()
                }
                assertIs<SocketTimeoutException>(failure.cause)
            }
            listener.soTimeout = FIXTURE_TIMEOUT_MS
            listener.accept().use { peer ->
                peer.soTimeout = FIXTURE_TIMEOUT_MS
                peer.getInputStream().read()
            }
        }
    }

    private fun withLateHandshake(
        connect: suspend (DeviceEndpoint, TlsTrustPolicy.PinnedCa) -> Unit,
    ) = runBlocking {
        val cert = TestCertificateAuthority.generateWindSendPair()
        val factory = cert.buildServerSslContext().socketFactory
        ServerSocket(0, 1, local).use { listener ->
            listener.soTimeout = FIXTURE_TIMEOUT_MS
            launch(Dispatchers.IO) {
                listener.accept().use { peer ->
                    peer.soTimeout = FIXTURE_TIMEOUT_MS
                    // Advance the clock only after ClientHello, then replay its prefix to JSSE.
                    // This puts expiry inside a real handshake without depending on thread scheduling.
                    val prefix = peer.getInputStream().readNBytes(1)
                    assertEquals(1, prefix.size)
                    nowNanos.set(TimeUnit.MILLISECONDS.toNanos(BUDGET_MS + 1L))
                    (factory.createSocket(peer, ByteArrayInputStream(prefix), true) as SSLSocket).use {
                        it.startHandshake()
                    }
                }
            }
            connect(DeviceEndpoint(local.hostAddress, listener.localPort), TlsTrustPolicy.PinnedCa(cert.caPem))
        }
    }

    private companion object {
        const val BUDGET_MS = 2_000
        const val FIXTURE_TIMEOUT_MS = 5_000
        const val LONG_CONNECT_MS = 10_000
    }
}
