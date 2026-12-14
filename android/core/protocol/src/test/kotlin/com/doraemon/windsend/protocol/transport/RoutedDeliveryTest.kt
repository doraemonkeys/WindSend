package com.doraemon.windsend.protocol.transport

import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.RouteAction
import com.doraemon.windsend.protocol.client.MockWindSendTlsServer
import com.doraemon.windsend.protocol.client.WindSendClient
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RoutedDeliveryTest {
    private val local = InetAddress.getByName("127.0.0.1")
    private val diagnostics = DiagnosticRecorder()

    @Test
    fun `system routing dials a literal LAN address without DNS, route timers or competing workers`() = runBlocking {
        val dialer = TcpDialer(
            systemDns = HostResolver { _, _ -> error("Unexpected lookup") },
            dialDispatcher = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) = error("Unexpected route race")
            },
        )
        ServerSocket(0, 2, local).use { server ->
            val endpoint = DeviceEndpoint(local.hostAddress, server.localPort)
            val sockets = mutableListOf<Socket>()
            // A timer or route readiness suspension would return control before completion.
            val dial = async(start = CoroutineStart.UNDISPATCHED) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                dialer.connect(endpoint, ConnectionMode.DIRECT, deadline, trackSocket = sockets::add).use {
                    assertTrue(it === sockets.single() && it.isConnected)
                }
            }
            assertTrue(dial.isCompleted)
            dial.await()
        }
        withPeer(dialer, local.hostAddress) { client, profile, peer ->
            repeat(2) { client.pasteText(profile, "sample", "Pixel") }
            assertEquals(2, peer.totalConnectionsAccepted.get())
            assertEquals(List(2) { RouteAction.PASTE_TEXT }, peer.receivedActions)
        }
    }

    @Test
    fun `concurrent routes submit one clipboard write`() = withCompetingRoutes { client, profile, peer ->
        client.pasteText(profile, "sample", "Pixel")
        assertEquals(listOf(RouteAction.PASTE_TEXT), peer.receivedActions)
        assertEquals("sample", peer.clipboardText.get())
    }

    @Test
    fun `concurrent routes preserve parallel uploads without replaying metadata or ranges`() =
        withCompetingRoutes { client, profile, peer ->
            val payload = ByteArray(PART_BYTES * PARTS) { it.toByte() }
            val entry = UploadSourceEntry(
                relativePath = "sample.bin",
                displayName = "sample.bin",
                sizeBytes = payload.size.toLong(),
                readMode = UploadReadMode.MEMORY,
                openSource = { ByteArrayByteSource(payload) },
            )
            FileUploader(diagnostics, minPartBytes = PART_BYTES.toLong()).upload(
                plan = UploadPlan(files = listOf(entry)),
                deviceId = profile.id,
                connector = client.sessionConnector(profile, "Pixel"),
                maxConcurrency = PARTS,
            )
            val file = peer.receivedUploads.values.single()
            assertContentEquals(payload, file.bytes)
            val expected = List(PARTS) { it * PART_BYTES.toLong() to (it + 1) * PART_BYTES.toLong() }
            assertEquals(expected, file.ranges.sortedBy { it.first })
            assertEquals(1, peer.receivedOpInfos.size)
            assertEquals(1 + PARTS, peer.receivedActions.count { it == RouteAction.PASTE_FILE })
        }

    private fun withCompetingRoutes(
        action: suspend (WindSendClient, DeviceProfile, MockWindSendTlsServer) -> Unit,
    ) = runBlocking {
        val physicalStarted = CompletableDeferred<Unit>()
        val systemStarted = CompletableDeferred<Unit>()
        val physical = object : SocketRoute {
            override val name = "wifi"
            override fun bind(socket: Socket) = Unit
            override suspend fun resolve(host: String): InetAddress {
                physicalStarted.complete(Unit)
                systemStarted.await()
                return local
            }
        }
        val dialer = TcpDialer(
            routes = TcpRoutes(SocketRouteSelector { _, _ -> RouteIdentity(physical) }),
            systemDns = HostResolver { _, _ ->
                systemStarted.complete(Unit)
                local
            },
        )
        withPeer(dialer, "peer.internal", action)
        assertTrue(physicalStarted.isCompleted && systemStarted.isCompleted)
    }

    private suspend fun withPeer(
        dialer: TcpDialer,
        host: String,
        action: suspend (WindSendClient, DeviceProfile, MockWindSendTlsServer) -> Unit,
    ) {
        MockWindSendTlsServer(certs).use { peer ->
            val client = WindSendClient(JvmTlsSocketConnector(tcpDialer = dialer), diagnostics)
            val profile = DeviceProfile("pc", "Desktop", host, peer.port, peer.secretKeyHex, certs.caPem)
            action(client, profile, peer)
        }
    }

    private companion object {
        const val PART_BYTES = 64 * 1024
        const val PARTS = 4
        val certs by lazy { TestCertificateAuthority.generateWindSendPair(fakeDomain = "peer.internal") }
    }
}
