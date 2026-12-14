package com.doraemon.windsend.protocol.transport

import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.RouteAction
import com.doraemon.windsend.protocol.client.CopyPayload
import com.doraemon.windsend.protocol.client.MockWindSendTlsServer
import com.doraemon.windsend.protocol.client.SyncClipboardInput
import com.doraemon.windsend.protocol.client.SyncClipboardPayload
import com.doraemon.windsend.protocol.client.WindSendClient
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.io.ByteArrayByteSource
import com.doraemon.windsend.protocol.tls.JvmTlsSocketConnector
import com.doraemon.windsend.protocol.tls.TestCertificateAuthority
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transfer.DownloadFileEntry
import com.doraemon.windsend.protocol.transfer.DownloadPlan
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import com.doraemon.windsend.protocol.transfer.FileDownloader
import com.doraemon.windsend.protocol.transfer.FileUploader
import com.doraemon.windsend.protocol.transfer.InMemoryFileDestination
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
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RoutedDeliveryTest {
    private val local = InetAddress.getByName("127.0.0.1")
    private val diagnostics = DiagnosticRecorder()

    private fun systemDialer() = TcpDialer(
        systemDns = HostResolver { _, _ -> error("Unexpected lookup") },
        dialDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) = error("Unexpected route race")
        },
    )

    @Test
    fun `system routing dials a literal LAN address without DNS, route timers or competing workers`() = runBlocking {
        val dialer = systemDialer()
        ServerSocket(0, 2, local).use { server ->
            val endpoint = DeviceEndpoint(local.hostAddress, server.localPort)
            val sockets = mutableListOf<Socket>()
            // A timer or route readiness suspension would return control before completion.
            val dial = async(start = CoroutineStart.UNDISPATCHED) {
                val deadline = ConnectionDeadline.after(2_000)
                dialer.dialForTest(endpoint, ConnectionMode.DIRECT, deadline, trackSocket = sockets::add).value.use {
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
    fun `healthy LAN copies and swaps need only one request each`() = runBlocking {
        withPeer(systemDialer(), local.hostAddress) { client, profile, peer ->
            peer.clipboardText.set("desktop")
            val image = byteArrayOf(1, 2, 3)
            assertEquals(CopyPayload.Text("desktop"), client.copy(profile, "Pixel"))
            assertEquals(
                SyncClipboardPayload.Text("desktop"),
                client.syncClipboard(profile, SyncClipboardInput.Text("phone"), "Pixel"),
            )
            assertEquals(
                SyncClipboardPayload.Text("phone"),
                client.syncClipboard(profile, SyncClipboardInput.Image(image), "Pixel"),
            )
            val copied = assertIs<CopyPayload.Image>(client.copy(profile, "Pixel"))
            assertContentEquals(image, copied.pngBytes)

            val expected = listOf(RouteAction.COPY, RouteAction.SYNC_TEXT, RouteAction.SYNC_TEXT, RouteAction.COPY)
            assertEquals(expected, peer.receivedActions)
            val connections = peer.totalConnectionsAccepted.get()
            assertTrue(connections <= expected.size, "$connections connections for ${expected.size} LAN requests")
        }
    }

    @Test
    fun `concurrent routes submit one clipboard write`() = withCompetingRoutes { client, profile, peer ->
        client.pasteText(profile, "sample", "Pixel")
        assertEquals(listOf(RouteAction.PASTE_TEXT), peer.receivedActions)
        assertEquals("sample", peer.clipboardText.get())
    }

    @Test
    fun `concurrent routes swap text once and return the previous desktop image`() =
        withCompetingRoutes { client, profile, peer ->
            val image = byteArrayOf(1, 2, 3)
            peer.clipboardImage.set("desktop.png" to image)
            val previous = client.syncClipboard(profile, SyncClipboardInput.Text("phone"), "Pixel")

            assertEquals(listOf(RouteAction.SYNC_TEXT), peer.receivedActions)
            assertEquals(SyncClipboardPayload.Image("desktop.png", image), previous)
            assertEquals("phone", peer.clipboardText.get())
            assertNull(peer.clipboardImage.get())
        }

    @Test
    fun `concurrent routes swap an image once and return the previous desktop text`() =
        withCompetingRoutes { client, profile, peer ->
            peer.clipboardText.set("desktop")
            val image = byteArrayOf(1, 2, 3)
            val previous = client.syncClipboard(profile, SyncClipboardInput.Image(image), "Pixel")

            assertEquals(listOf(RouteAction.SYNC_TEXT), peer.receivedActions)
            assertEquals(SyncClipboardPayload.Text("desktop"), previous)
            assertContentEquals(image, peer.clipboardImage.get()?.second)
        }

    @Test
    fun `concurrent routes preserve parallel uploads without replaying metadata or ranges`() =
        withCompetingRoutes { client, profile, peer ->
            val payload = multipartPayload()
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

    @Test
    fun `concurrent routes download each range exactly once`() = withCompetingRoutes { client, profile, peer ->
        val payload = multipartPayload()
        val entry = DownloadFileEntry("sample.bin", "sample.bin", "", payload.size.toLong(), DownloadTargetBucket.FILES)
        peer.downloadableFiles[entry.remotePath] = payload
        val destination = InMemoryFileDestination(entry)

        FileDownloader(diagnostics, minPartBytes = PART_BYTES.toLong()).download(
            plan = DownloadPlan(listOf(entry)),
            deviceId = profile.id,
            connector = client.sessionConnector(profile, "Pixel"),
            destinationFactory = destination,
            maxConcurrency = PARTS,
        )

        assertTrue(destination.sink.isCommitted)
        assertContentEquals(payload, destination.sink.toByteArray())
        val expected = List(PARTS) { Triple(entry.remotePath, it * PART_BYTES.toLong(), (it + 1) * PART_BYTES.toLong()) }
        assertEquals(expected, peer.downloadRequests.sortedBy { it.second })
        assertEquals(List(PARTS) { RouteAction.DOWNLOAD }, peer.receivedActions)
    }

    // Identical byte patterns in every range would hide out-of-order placement.
    private fun multipartPayload() = ByteArray(PART_BYTES * PARTS) { (it / PART_BYTES + it).toByte() }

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
