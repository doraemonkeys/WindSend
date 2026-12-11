package com.doraemon.windsend.transfer

import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.io.ResolvedUploadBatch
import com.doraemon.windsend.protocol.RouteAction
import com.doraemon.windsend.protocol.RouteResponseHead
import com.doraemon.windsend.protocol.WireFrameCodec
import com.doraemon.windsend.protocol.client.WindSendSession
import com.doraemon.windsend.protocol.crypto.AesGcmCipher
import com.doraemon.windsend.protocol.crypto.AuthHeaderGenerator
import com.doraemon.windsend.protocol.device.DeviceActionExecutor
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.device.DeviceRuntimeRegistry
import com.doraemon.windsend.protocol.discovery.DeviceDiscoveryService
import com.doraemon.windsend.protocol.io.ByteArrayByteSource
import com.doraemon.windsend.protocol.tls.TransportConnection
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transfer.FileUploader
import com.doraemon.windsend.protocol.transfer.OpenedSession
import com.doraemon.windsend.protocol.transfer.SessionConnector
import com.doraemon.windsend.protocol.transfer.UploadPlan
import com.doraemon.windsend.protocol.transfer.UploadReadMode
import com.doraemon.windsend.protocol.transfer.UploadSourceEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.security.cert.X509Certificate
import java.util.concurrent.Executors

class TransferCoordinatorTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun formattingCoversBytesSpeedAndPercentages() {
        assertEquals("0 B", TransferFormatting.formatBytes(0L))
        assertEquals("512 B", TransferFormatting.formatBytes(512L))
        assertEquals("2.0 KB", TransferFormatting.formatBytes(2048L))
        assertEquals("1.5 MB", TransferFormatting.formatBytes(1024L * 1024L * 3 / 2))
        assertEquals("2.00 GB", TransferFormatting.formatBytes(2L * 1024L * 1024L * 1024L))
        assertEquals("10.0 MB/s", TransferFormatting.formatSpeed(10L * 1024L * 1024L))
        assertEquals(0, TransferFormatting.formatPercent(-0.2f))
        assertEquals(42, TransferFormatting.formatPercent(0.424f))
        assertEquals(100, TransferFormatting.formatPercent(1.5f))
    }

    @Test
    fun enforcesPerDeviceConcurrencyAndCleansTempSpoolFilesOnCancel() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val spoolFile = tempFolder.newFile("spool.tmp")
        spoolFile.writeBytes(ByteArray(256) { 1 })
        val gate = CompletableDeferred<Unit>()

        try {
            val coordinator = createCoordinator(
                scope = scope,
                profiles = mapOf("dev-1" to sampleProfile("dev-1", "Desktop-A")),
                connector = SessionConnector { error("Should cancel before connect") },
            )

            val firstHandle = coordinator.startUpload(
                deviceId = "dev-1",
                resolveBatch = {
                    val batch = ResolvedUploadBatch(
                        plan = UploadPlan(
                            files = listOf(
                                UploadSourceEntry(
                                    relativePath = "a.bin",
                                    displayName = "a.bin",
                                    sizeBytes = 256L,
                                    readMode = UploadReadMode.TEMP_SPOOL,
                                    openSource = { ByteArrayByteSource(ByteArray(256)) },
                                ),
                            ),
                        ),
                        tempSpoolFiles = listOf(spoolFile),
                    )
                    // Wait until test checks busy guard and cancels.
                    try {
                        gate.await()
                    } catch (err: Throwable) {
                        batch.close()
                        throw err
                    }
                    batch
                },
            )

            // Same device must reject concurrent overlapping transfer cleanly.
            val busyHandle = coordinator.startUpload(
                deviceId = "dev-1",
                resolveBatch = { ResolvedUploadBatch(UploadPlan(emptyList())) },
            )
            val busyOutcome = busyHandle.awaitOutcome()
            assertTrue(busyOutcome is TransferOutcome.Failed)
            assertTrue(coordinator.activeTransfers.value.containsKey("dev-1"))

            firstHandle.cancel()
            val cancelledOutcome = firstHandle.awaitOutcome()
            assertTrue(cancelledOutcome is TransferOutcome.Cancelled)
            assertFalse(coordinator.activeTransfers.value.containsKey("dev-1"))
            assertFalse("Temp spool file must be deleted when cancelled", spoolFile.exists())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun runsTransfersToDistinctDevicesConcurrentlyAndUpdatesProgress() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val serverPool = Executors.newCachedThreadPool()
        val dev1 = sampleProfile("dev-1", "Desktop-A")
        val dev2 = sampleProfile("dev-2", "Desktop-B")

        try {
            val coordinator = createCoordinator(
                scope = scope,
                profiles = mapOf(dev1.id to dev1, dev2.id to dev2),
                connector = SessionConnector {
                    val transport = createInMemoryAutoAckTransport(serverPool)
                    val cipher = AesGcmCipher.fromHex(TEST_SECRET_HEX)
                    val session = WindSendSession(
                        connection = transport,
                        localDeviceName = "Pixel-Unit",
                        targetIp = "127.0.0.1",
                        cipher = cipher,
                        authGenerator = AuthHeaderGenerator(cipher),
                    )
                    OpenedSession(session, ConnectionMode.DIRECT)
                },
            )

            val payload = ByteArray(8 * 1024) { 42 }
            val h1 = coordinator.startUpload(
                deviceId = dev1.id,
                resolveBatch = {
                    delay(20)
                    ResolvedUploadBatch(singleFilePlan("doc1.bin", payload))
                },
            )
            val h2 = coordinator.startUpload(
                deviceId = dev2.id,
                resolveBatch = {
                    delay(20)
                    ResolvedUploadBatch(singleFilePlan("doc2.bin", payload))
                },
            )

            val o1 = h1.awaitOutcome()
            val o2 = h2.awaitOutcome()
            assertTrue("Expected success on dev1, got $o1", o1 is TransferOutcome.Success)
            assertTrue("Expected success on dev2, got $o2", o2 is TransferOutcome.Success)
            assertEquals(1, (o1 as TransferOutcome.Success).result.fileCount)
            assertEquals(payload.size.toLong(), o1.result.totalBytes)
            assertTrue(coordinator.activeTransfers.value.isEmpty())
        } finally {
            scope.cancel()
            serverPool.shutdownNow()
        }
    }

    private fun createCoordinator(
        scope: CoroutineScope,
        profiles: Map<String, DeviceProfile>,
        connector: SessionConnector,
    ): TransferCoordinator {
        val diagnostics = DiagnosticRecorder()
        val discovery = object : DeviceDiscoveryService {
            override suspend fun discover(localDeviceName: String, port: Int, probeTimeoutMs: Int) =
                error("unused")

            override suspend fun pairAt(endpoint: DeviceEndpoint, localDeviceName: String, timeoutMs: Int) =
                error("unused")

            override suspend fun findServer(
                profile: DeviceProfile,
                localDeviceName: String,
                probeTimeoutMs: Int,
            ): String? = null
        }
        val executor = DeviceActionExecutor(discovery, DeviceRuntimeRegistry(), diagnostics)
        return TransferCoordinator(
            scope = scope,
            actionExecutor = executor,
            uploader = FileUploader(diagnostics = diagnostics),
            resolveProfile = { id -> profiles[id] },
            onIpDiscovered = { profile, newIp -> profile.withUpdatedIp(newIp) },
            localDeviceNameProvider = { "Pixel-Unit" },
            connectorFactory = { _, _ -> connector },
        )
    }

    private fun singleFilePlan(name: String, payload: ByteArray): UploadPlan {
        return UploadPlan(
            files = listOf(
                UploadSourceEntry(
                    relativePath = name,
                    displayName = name,
                    sizeBytes = payload.size.toLong(),
                    readMode = UploadReadMode.FILE_CHANNEL,
                    openSource = { ByteArrayByteSource(payload) },
                ),
            ),
        )
    }

    private fun sampleProfile(id: String, name: String): DeviceProfile {
        return DeviceProfile(
            id = id,
            name = name,
            ip = "127.0.0.1",
            secretKeyHex = TEST_SECRET_HEX,
            trustedCertificatePem = "-----BEGIN CERTIFICATE-----\nFAKE\n-----END CERTIFICATE-----",
            autoSelect = false,
        )
    }

    private fun createInMemoryAutoAckTransport(executor: java.util.concurrent.ExecutorService): TransportConnection {
        val clientOut = PipedOutputStream()
        val serverIn = PipedInputStream(clientOut, 64 * 1024)
        val serverOut = PipedOutputStream()
        val clientIn = PipedInputStream(serverOut, 64 * 1024)

        executor.submit {
            runCatching {
                while (true) {
                    val head = WireFrameCodec.readRequestHead(serverIn)
                    if (head.action == RouteAction.END_CONNECTION) break
                    if (head.dataLen > 0L) {
                        WireFrameCodec.readExactBytes(serverIn, head.dataLen.toInt())
                    }
                    WireFrameCodec.writeResponseFrame(
                        output = serverOut,
                        head = RouteResponseHead(code = RouteResponseHead.HTTP_OK, msg = "ok"),
                    )
                }
            }
            runCatching { serverIn.close() }
            runCatching { serverOut.close() }
        }

        return object : TransportConnection {
            override val input = clientIn
            override val output = clientOut
            override val peerCertificates: List<X509Certificate> = emptyList()
            override val sniHost: String = "127.0.0.1"

            override fun setReadTimeoutMillis(timeoutMs: Int) = Unit

            override fun close() {
                runCatching { clientOut.close() }
                runCatching { clientIn.close() }
            }
        }
    }

    companion object {
        private const val TEST_SECRET_HEX =
            "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"
    }
}
