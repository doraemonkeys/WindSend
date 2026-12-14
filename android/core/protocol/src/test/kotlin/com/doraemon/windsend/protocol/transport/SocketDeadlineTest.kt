package com.doraemon.windsend.protocol.transport

import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.tls.JvmTlsSocketConnector
import com.doraemon.windsend.protocol.tls.TestCertificateAuthority
import com.doraemon.windsend.protocol.tls.TlsTrustPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SocketDeadlineTest {
    @Test
    fun `submillisecond budgets never become an unlimited socket timeout`() {
        var now = Long.MAX_VALUE
        val deadline = ConnectionDeadline.after(1) { now }
        now += 999_999
        val timeout = deadline.snapshotReadTimeout("test")
        now++
        assertFailsWith<SocketTimeoutException> { deadline.snapshotReadTimeout("test") }
        assertEquals(1, timeout.millis)
    }

    @Test
    fun `expiry closes a socket blocked on a partial response without relying on its read timeout`() =
        withLoopback { client, peer ->
            peer.getOutputStream().write(1)
            // A fallback read timeout keeps the fixture bounded if cancellation regresses.
            client.soTimeout = 5_000
            withTimeout(3_000) {
                assertFailsWith<SocketTimeoutException> {
                    ConnectionDeadline.after(300).withSocketDeadline(Dispatchers.IO, client) {
                        assertEquals(1, client.getInputStream().read())
                        client.getInputStream().read()
                    }
                }
            }
            assertTrue(client.isClosed)
        }

    @Test
    fun `cancelling while the desktop is silent closes a bridged socket during TLS`() =
        withLoopback { client, peer ->
            val cert = TestCertificateAuthority.generateWindSendPair(fakeDomain = "silent.internal")
            val connector = JvmTlsSocketConnector()
            withTimeout(3_000) {
                val connection = async {
                    connector.upgradeToTls(
                        client, DeviceEndpoint("127.0.0.1", peer.localPort),
                        TlsTrustPolicy.PinnedCa(cert.caPem), ConnectionDeadline.after(10_000),
                    )
                }
                peer.soTimeout = 3_000
                // Reading the first TLS byte guarantees the client has entered the handshake.
                assertTrue(withContext(Dispatchers.IO) { peer.getInputStream().read() } >= 0)
                connection.cancelAndJoin()
                assertTrue(connection.isCancelled)
            }
            assertTrue(client.isClosed)
        }

    private fun withLoopback(block: suspend (Socket, Socket) -> Unit) = runBlocking {
        val address = InetAddress.getLoopbackAddress()
        ServerSocket(0, 1, address).use { listener ->
            Socket(address, listener.localPort).use { client ->
                listener.accept().use { peer -> block(client, peer) }
            }
        }
    }
}
