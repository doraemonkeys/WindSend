package com.doraemon.windsend.protocol.transfer

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.client.ClientTimeouts
import com.doraemon.windsend.protocol.client.MockWindSendTlsServer
import com.doraemon.windsend.protocol.client.WindSendClient
import com.doraemon.windsend.protocol.client.mapSessionIoError
import com.doraemon.windsend.protocol.device.DeviceActionExecutor
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.device.DeviceRuntimeRegistry
import com.doraemon.windsend.protocol.discovery.DeviceDiscoveryService
import com.doraemon.windsend.protocol.io.ByteArrayByteSource
import com.doraemon.windsend.protocol.io.FileChannelByteSource
import com.doraemon.windsend.protocol.io.PositionedByteSource
import com.doraemon.windsend.protocol.io.SequentialStreamByteSource
import com.doraemon.windsend.protocol.tls.JvmTlsSocketConnector
import com.doraemon.windsend.protocol.tls.TestCertificateAuthority
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.WritableByteChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

class FileUploaderTlsIntegrationTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `single small file reuses warm TLS connection from uploadInfo`() = runBlocking {
        val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "peer-upload.internal")
        MockWindSendTlsServer(certPair).use { server ->
            val diagnostics = DiagnosticRecorder()
            val client = WindSendClient(JvmTlsSocketConnector(), diagnostics)
            val uploader = FileUploader(diagnostics = diagnostics, minPartBytes = 64 * 1024L)
            val profile = createProfile(certPair.caPem, server.port)
            val payload = ByteArray(16 * 1024) { ((it * 31) and 0xFF).toByte() }

            val plan = UploadPlan(
                files = listOf(
                    UploadSourceEntry(
                        relativePath = "photo.jpg",
                        displayName = "photo.jpg",
                        sizeBytes = payload.size.toLong(),
                        readMode = UploadReadMode.FILE_CHANNEL,
                        openSource = { ByteArrayByteSource(payload) },
                    ),
                ),
            )

            val result = uploader.upload(
                plan = plan,
                deviceId = profile.id,
                connector = client.sessionConnector(profile, "Pixel-9"),
                maxConcurrency = 6,
            )

            assertEquals(1, result.fileCount)
            assertEquals(payload.size.toLong(), result.totalBytes)
            assertEquals(1, server.totalConnectionsAccepted.get(), "Small file must reuse uploadInfo TLS session")
            assertEquals(0, server.endConnectionCount.get(), "Direct upload must skip endConnection")
            assertTrue(result.reusedSessions >= 1)
            assertTrue(result.allZeroCopy)

            val uploaded = server.receivedUploads.values.single()
            assertEquals("photo.jpg", uploaded.path)
            assertArrayEquals(payload, uploaded.bytes)
            val sentOpInfo = server.receivedOpInfos[result.opId]
            assertNotNull(sentOpInfo)
            assertNull(sentOpInfo!!.uploadPaths, "uploadInfo must omit unused uploadPaths to avoid large JSON overhead")
        }
    }

    @Test
    fun `large FileChannel file uploads in parallel chunks and records zeroCopy diagnostics`() = runBlocking {
        val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "peer-upload.internal")
        MockWindSendTlsServer(certPair).use { server ->
            val diagnostics = DiagnosticRecorder()
            val client = WindSendClient(JvmTlsSocketConnector(), diagnostics)
            val uploader = FileUploader(
                diagnostics = diagnostics,
                minPartBytes = 64 * 1024L,
                streamBufferBytes = 16 * 1024,
            )
            val profile = createProfile(certPair.caPem, server.port)

            val payload = ByteArray(512 * 1024 + 137) { ((it * 17 + 9) and 0xFF).toByte() }
            val filePath = tempDir.resolve("clip.mp4")
            Files.write(filePath, payload)

            val progressEvents = CopyOnWriteArrayList<TransferProgressSnapshot>()
            val plan = UploadPlan(
                files = listOf(
                    UploadSourceEntry(
                        relativePath = "Videos/clip.mp4",
                        displayName = "clip.mp4",
                        sizeBytes = payload.size.toLong(),
                        readMode = UploadReadMode.FILE_CHANNEL,
                        openSource = { FileChannelByteSource.open(filePath) },
                    ),
                ),
            )

            val result = uploader.upload(
                plan = plan,
                deviceId = profile.id,
                connector = client.sessionConnector(profile, "Pixel-9"),
                maxConcurrency = 4,
                onProgress = { progressEvents.add(it) },
            )

            val uploaded = server.receivedUploads.values.single()
            assertEquals("Videos/clip.mp4", uploaded.path)
            assertEquals(4, uploaded.ranges.size, "Expected 4 parallel chunks")
            assertArrayEquals(payload, uploaded.bytes)
            assertTrue(result.peakConnections in 1..4)
            assertTrue(progressEvents.isNotEmpty())
            assertEquals(payload.size.toLong(), progressEvents.last().transferredBytes)
            assertEquals(1, progressEvents.last().completedFiles)

            val completeEvent = diagnostics.recentEvents().last { it.event == "transfer.upload.complete" }
            assertEquals("true", completeEvent.fields["zeroCopy"])
            assertEquals("direct", completeEvent.fields["connectionMode"])
            assertNotNull(completeEvent.fields["throughputMbps"])
        }
    }

    @Test
    fun `handles empty files, empty directories only, and non-seekable sequential streams`() = runBlocking {
        val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "peer-upload.internal")
        MockWindSendTlsServer(certPair).use { server ->
            val diagnostics = DiagnosticRecorder()
            val client = WindSendClient(JvmTlsSocketConnector(), diagnostics)
            val uploader = FileUploader(diagnostics = diagnostics, minPartBytes = 16 * 1024L)
            val profile = createProfile(certPair.caPem, server.port)

            // 1. Empty directory only
            val dirOnlyResult = uploader.upload(
                plan = UploadPlan(files = emptyList(), emptyDirs = listOf("EmptyRoot/Sub")),
                deviceId = profile.id,
                connector = client.sessionConnector(profile, "Pixel-9"),
                maxConcurrency = 4,
            )
            assertEquals(0, dirOnlyResult.fileCount)
            assertEquals(1, dirOnlyResult.emptyDirCount)
            assertEquals(listOf("EmptyRoot/Sub"), server.receivedOpInfos[dirOnlyResult.opId]?.emptyDirs)

            // 2. Empty file + non-seekable large pipe stream
            val pipeData = ByteArray(100 * 1024) { (it % 251).toByte() }
            val plan = UploadPlan(
                files = listOf(
                    UploadSourceEntry(
                        relativePath = "Folder/empty.txt",
                        displayName = "empty.txt",
                        sizeBytes = 0L,
                        readMode = UploadReadMode.FILE_CHANNEL,
                        openSource = { ByteArrayByteSource(ByteArray(0)) },
                    ),
                    UploadSourceEntry(
                        relativePath = "Folder/pipe.bin",
                        displayName = "pipe.bin",
                        sizeBytes = pipeData.size.toLong(),
                        readMode = UploadReadMode.SEQUENTIAL_STREAM,
                        openSource = {
                            SequentialStreamByteSource(
                                input = ByteArrayInputStream(pipeData),
                                sizeBytes = pipeData.size.toLong(),
                            )
                        },
                    ),
                ),
                emptyDirs = listOf("Folder/empty_sub"),
            )

            val mixedResult = uploader.upload(
                plan = plan,
                deviceId = profile.id,
                connector = client.sessionConnector(profile, "Pixel-9"),
                maxConcurrency = 4,
            )
            assertEquals(2, mixedResult.fileCount)
            assertEquals(1, mixedResult.emptyDirCount)

            val byPath = server.receivedUploads.values.associateBy { it.path }
            val emptyUploaded = byPath.getValue("Folder/empty.txt")
            assertEquals(0L, emptyUploaded.expectedSize)
            assertEquals(listOf(0L to 0L), emptyUploaded.ranges)

            val pipeUploaded = byPath.getValue("Folder/pipe.bin")
            assertEquals(1, pipeUploaded.ranges.size, "Sequential stream must stay single-chunk")
            assertArrayEquals(pipeData, pipeUploaded.bytes)
        }
    }

    @Test
    fun `cancelling a stalled EOF check releases the pipe without sending the final bytes`() = runBlocking {
        val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "peer-upload.internal")
        MockWindSendTlsServer(certPair).use { server ->
            val diagnostics = DiagnosticRecorder()
            val client = WindSendClient(JvmTlsSocketConnector(), diagnostics)
            val profile = createProfile(certPair.caPem, server.port)
            val probing = CompletableDeferred<Unit>()
            val released = CountDownLatch(1)
            val closes = AtomicInteger()
            val input = object : ByteArrayInputStream("ABCD".toByteArray()) {
                override fun read(): Int {
                    probing.complete(Unit)
                    released.await()
                    return -1
                }

                override fun close() {
                    closes.incrementAndGet()
                    released.countDown()
                }
            }
            val entry = UploadSourceEntry(
                relativePath = "pipe.bin",
                displayName = "pipe.bin",
                sizeBytes = 4,
                // Exercise the multipart planner when an apparently seekable file opens as a pipe.
                readMode = UploadReadMode.FILE_CHANNEL,
                openSource = { SequentialStreamByteSource(input, 4, eofTimeoutMs = 30_000) },
            )
            val job = launch(Dispatchers.Default) {
                FileUploader(diagnostics, minPartBytes = 2, streamBufferBytes = 2).upload(
                    plan = UploadPlan(listOf(entry)),
                    deviceId = profile.id,
                    connector = client.sessionConnector(profile, "Pixel-9"),
                    maxConcurrency = 2,
                )
            }
            try {
                withTimeout(5_000) { probing.await() }
                withTimeout(2_000) { job.cancelAndJoin() }
                assertEquals(1, closes.get())
                assertTrue(server.receivedUploads.isEmpty())
                val events = diagnostics.recentEvents()
                val cancelled = events.single { it.event == "transfer.upload.cancelled" }
                assertEquals(DiagnosticErrorKind.CANCELLED, cancelled.errorKind)
                assertEquals("2", cancelled.fields["transferredBytes"])
                assertFalse(events.any { it.event == "transfer.upload.failed" || it.event == "transfer.upload.complete" })
            } finally {
                released.countDown()
            }
        }
    }

    @Test
    fun `cancelling mid-transfer aborts promptly, closes sources, and logs CANCELLED`() = runBlocking {
        val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "peer-upload.internal")
        MockWindSendTlsServer(certPair).use { server ->
            server.filePartDelayMs.set(4_000L)
            val diagnostics = DiagnosticRecorder()
            val client = WindSendClient(JvmTlsSocketConnector(), diagnostics)
            val uploader = FileUploader(diagnostics = diagnostics, minPartBytes = 16 * 1024L)
            val profile = createProfile(certPair.caPem, server.port)

            val sourceClosed = AtomicBoolean(false)
            val payload = ByteArray(64 * 1024) { 7 }
            val plan = UploadPlan(
                files = listOf(
                    UploadSourceEntry(
                        relativePath = "slow.bin",
                        displayName = "slow.bin",
                        sizeBytes = payload.size.toLong(),
                        readMode = UploadReadMode.FILE_CHANNEL,
                        openSource = { ClosingByteSource(ByteArrayByteSource(payload), sourceClosed) },
                    ),
                ),
            )

            var caught: Throwable? = null
            val job = launch(Dispatchers.Default) {
                try {
                    uploader.upload(
                        plan = plan,
                        deviceId = profile.id,
                        connector = client.sessionConnector(profile, "Pixel-9"),
                        maxConcurrency = 2,
                        timeouts = ClientTimeouts(transferReadMs = 10_000),
                    )
                } catch (err: Throwable) {
                    caught = err
                }
            }
            delay(150L)
            job.cancel()
            job.join()

            assertInstanceOf(CancellationException::class.java, caught)
            assertTrue(sourceClosed.get(), "ByteSource must be closed on cancellation")
            val cancelEvent = diagnostics.recentEvents().last { it.event == "transfer.upload.cancelled" }
            assertEquals(DiagnosticErrorKind.CANCELLED, cancelEvent.errorKind)
        }
    }

    @Test
    fun `executor rediscovers stale IP on initial connect, skips rediscovery after uploadInfo ACK`() = runBlocking {
        val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "peer-upload.internal")
        MockWindSendTlsServer(certPair).use { server ->
            val diagnostics = DiagnosticRecorder()
            val client = WindSendClient(JvmTlsSocketConnector(), diagnostics)
            val uploader = FileUploader(diagnostics = diagnostics)
            val rediscoveryCalls = AtomicInteger(0)

            val fakeDiscovery = object : DeviceDiscoveryService {
                override suspend fun discover(localDeviceName: String, port: Int, probeTimeoutMs: Int) =
                    error("unused")

                override suspend fun pairAt(
                    endpoint: com.doraemon.windsend.protocol.device.DeviceEndpoint,
                    localDeviceName: String,
                    timeoutMs: Int,
                ) = error("unused")

                override suspend fun findServer(
                    profile: DeviceProfile,
                    localDeviceName: String,
                    probeTimeoutMs: Int,
                ): String {
                    rediscoveryCalls.incrementAndGet()
                    return "127.0.0.1"
                }
            }
            val executor = DeviceActionExecutor(fakeDiscovery, DeviceRuntimeRegistry(), diagnostics)

            // 1. Stale IP before uploadInfo succeeds -> rediscovers and retries with re-opened source.
            val staleProfile = createProfile(certPair.caPem, server.port, ip = "127.0.0.254")
            val opens = AtomicInteger(0)
            val payload = "retry-payload".toByteArray()
            val plan = UploadPlan(
                files = listOf(
                    UploadSourceEntry(
                        relativePath = "retry.txt",
                        displayName = "retry.txt",
                        sizeBytes = payload.size.toLong(),
                        readMode = UploadReadMode.FILE_CHANNEL,
                        openSource = {
                            opens.incrementAndGet()
                            ByteArrayByteSource(payload)
                        },
                    ),
                ),
            )

            var activeProfile = staleProfile
            var opAccepted = false
            val result = executor.execute(
                deviceId = staleProfile.id,
                actionName = "pasteFile",
                localDeviceName = "Pixel-9",
                resolveProfile = { activeProfile },
                onIpDiscovered = { p, newIp -> p.withUpdatedIp(newIp).also { activeProfile = it } },
                shouldRediscover = { err -> !opAccepted && err.errorKind.triggersLanRediscovery },
            ) { current ->
                opAccepted = false
                uploader.upload(
                    plan = plan,
                    deviceId = current.id,
                    connector = client.sessionConnector(
                        profile = current,
                        localDeviceName = "Pixel-9",
                        timeouts = ClientTimeouts(connectMs = 300),
                    ),
                    maxConcurrency = 2,
                    timeouts = ClientTimeouts(connectMs = 300, readMs = 1_000, transferReadMs = 2_000),
                    onOperationAccepted = { opAccepted = true },
                )
            }

            assertEquals(1, rediscoveryCalls.get())
            assertEquals("127.0.0.1", activeProfile.ip)
            assertEquals(1, result.fileCount)
            assertEquals(1, opens.get(), "Lazy source should only open after uploadInfo succeeds")

            // 2. Disconnect AFTER uploadInfo ACK -> should NOT trigger pointless LAN rediscovery.
            server.dropConnectionOnFilePart.set(true)
            var acceptedSecond = false
            val failed = runCatching {
                executor.execute(
                    deviceId = activeProfile.id,
                    actionName = "pasteFile",
                    localDeviceName = "Pixel-9",
                    resolveProfile = { activeProfile },
                    onIpDiscovered = { p, newIp -> p.withUpdatedIp(newIp) },
                    shouldRediscover = { err -> !acceptedSecond && err.errorKind.triggersLanRediscovery },
                ) { current ->
                    acceptedSecond = false
                    uploader.upload(
                        plan = plan,
                        deviceId = current.id,
                        connector = client.sessionConnector(current, "Pixel-9"),
                        maxConcurrency = 2,
                        onOperationAccepted = { acceptedSecond = true },
                    )
                }
            }
            assertTrue(failed.isFailure)
            assertTrue(acceptedSecond)
            assertEquals(1, rediscoveryCalls.get(), "Mid-transfer drop after uploadInfo ACK must not scan LAN")
        }
    }

    @Test
    fun `source read error surfaces as IoSource and closes source cleanly`() = runBlocking {
        val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "peer-upload.internal")
        MockWindSendTlsServer(certPair).use { server ->
            val diagnostics = DiagnosticRecorder()
            val client = WindSendClient(JvmTlsSocketConnector(), diagnostics)
            val uploader = FileUploader(diagnostics = diagnostics)
            val profile = createProfile(certPair.caPem, server.port)
            val closed = AtomicBoolean(false)

            val brokenSource = object : PositionedByteSource {
                override val sizeBytes: Long = 1024L
                override fun readAt(position: Long, destination: ByteBuffer): Int {
                    throw IOException("Simulated SAF disconnect")
                }

                override fun transferRangeTo(
                    position: Long,
                    count: Long,
                    target: WritableByteChannel,
                    scratchBufferSize: Int,
                ): Long = throw IOException("unused")

                override fun close() {
                    closed.set(true)
                }
            }

            val plan = UploadPlan(
                files = listOf(
                    UploadSourceEntry(
                        relativePath = "broken.dat",
                        displayName = "broken.dat",
                        sizeBytes = 1024L,
                        readMode = UploadReadMode.FILE_CHANNEL,
                        openSource = { brokenSource },
                    ),
                ),
            )

            val failure = runCatching {
                uploader.upload(
                    plan = plan,
                    deviceId = profile.id,
                    connector = client.sessionConnector(profile, "Pixel-9"),
                    maxConcurrency = 2,
                )
            }.exceptionOrNull()

            assertInstanceOf(ProtocolException.IoSource::class.java, failure)
            assertFalse(failure!!.let { (it as ProtocolException).errorKind.triggersLanRediscovery })
            assertTrue(closed.get())
        }
    }

    @Test
    fun `cancelling multi-chunk upload never closes shared source while a worker is still reading`() = runBlocking {
        val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "peer-upload.internal")
        MockWindSendTlsServer(certPair).use { server ->
            val diagnostics = DiagnosticRecorder()
            val client = WindSendClient(JvmTlsSocketConnector(), diagnostics)
            val uploader = FileUploader(
                diagnostics = diagnostics,
                minPartBytes = 16 * 1024L,
                streamBufferBytes = 4 * 1024,
            )
            val profile = createProfile(certPair.caPem, server.port)
            val payload = ByteArray(128 * 1024) { 3 }
            val inFlightReads = AtomicInteger(0)
            val closedWhileReading = AtomicBoolean(false)
            val closed = AtomicBoolean(false)
            val readStarted = kotlinx.coroutines.CompletableDeferred<Unit>()

            val trackedSource = object : PositionedByteSource {
                private val delegate = ByteArrayByteSource(payload)
                override val sizeBytes: Long = delegate.sizeBytes

                override fun readAt(position: Long, destination: ByteBuffer): Int {
                    inFlightReads.incrementAndGet()
                    try {
                        readStarted.complete(Unit)
                        Thread.sleep(60)
                        return delegate.readAt(position, destination)
                    } finally {
                        inFlightReads.decrementAndGet()
                    }
                }

                override fun transferRangeTo(
                    position: Long,
                    count: Long,
                    target: WritableByteChannel,
                    scratchBufferSize: Int,
                ): Long = delegate.transferRangeTo(position, count, target, scratchBufferSize)

                override fun close() {
                    if (inFlightReads.get() > 0) {
                        closedWhileReading.set(true)
                    }
                    closed.set(true)
                    delegate.close()
                }
            }

            val plan = UploadPlan(
                files = listOf(
                    UploadSourceEntry(
                        relativePath = "chunked.bin",
                        displayName = "chunked.bin",
                        sizeBytes = payload.size.toLong(),
                        readMode = UploadReadMode.FILE_CHANNEL,
                        openSource = { trackedSource },
                    ),
                ),
            )

            // Concurrency = 2 with 4 chunks forces chunk #3's workerPermits.acquire() to suspend
            // while chunks #1 and #2 are actively inside readAt().
            val job = launch(Dispatchers.Default) {
                runCatching {
                    uploader.upload(
                        plan = plan,
                        deviceId = profile.id,
                        connector = client.sessionConnector(profile, "Pixel-9"),
                        maxConcurrency = 2,
                    )
                }
            }
            readStarted.await()
            job.cancel()
            job.join()

            assertTrue(closed.get(), "Shared source must still be closed after workers join")
            assertFalse(closedWhileReading.get(), "Shared source must never be closed while a worker is still reading")
        }
    }

    @Test
    fun `adapts to live source size when SAF cursor metadata is stale without failing batch`() = runBlocking {
        val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "peer-upload.internal")
        MockWindSendTlsServer(certPair).use { server ->
            val diagnostics = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.DEBUG)
            val client = WindSendClient(JvmTlsSocketConnector(), diagnostics)
            val uploader = FileUploader(
                diagnostics = diagnostics,
                minPartBytes = 4 * 1024L,
                streamBufferBytes = 2 * 1024,
            )
            val profile = createProfile(certPair.caPem, server.port)

            val grownPayload = ByteArray(12 * 1024) { ((it * 13 + 5) and 0xFF).toByte() }
            val shrunkPayload = ByteArray(3 * 1024) { ((it * 7 + 1) and 0xFF).toByte() }
            val plan = UploadPlan(
                files = listOf(
                    // Planned as small single-chunk (2 KiB) but live source grew to 12 KiB.
                    UploadSourceEntry(
                        relativePath = "folder/grown.bin",
                        displayName = "grown.bin",
                        sizeBytes = 2 * 1024L,
                        readMode = UploadReadMode.FILE_CHANNEL,
                        openSource = { ByteArrayByteSource(grownPayload) },
                    ),
                    // Planned as multi-chunk (16 KiB) but live source shrank to 3 KiB.
                    UploadSourceEntry(
                        relativePath = "folder/shrunk.bin",
                        displayName = "shrunk.bin",
                        sizeBytes = 16 * 1024L,
                        readMode = UploadReadMode.FILE_CHANNEL,
                        openSource = { ByteArrayByteSource(shrunkPayload) },
                    ),
                ),
            )

            val result = uploader.upload(
                plan = plan,
                deviceId = profile.id,
                connector = client.sessionConnector(profile, "Pixel-9"),
                maxConcurrency = 3,
            )

            assertEquals(2, result.fileCount)
            assertEquals((grownPayload.size + shrunkPayload.size).toLong(), result.totalBytes)
            val byPath = server.receivedUploads.values.associateBy { it.path }
            assertArrayEquals(grownPayload, byPath.getValue("folder/grown.bin").bytes)
            assertArrayEquals(shrunkPayload, byPath.getValue("folder/shrunk.bin").bytes)
            val adjustedEvents = diagnostics.recentEvents()
                .filter { it.event == "transfer.upload.source_size_adjusted" }
            assertEquals(2, adjustedEvents.size)
        }
    }

    @Test
    fun `mapSessionIoError classifies post-handshake SSLException as NetworkUnreachable`() {
        val resetErr = mapSessionIoError(SSLException("Read error: I/O error during system call, Connection reset by peer"))
        assertInstanceOf(ProtocolException.NetworkUnreachable::class.java, resetErr)
        assertEquals(DiagnosticErrorKind.NETWORK_UNREACHABLE, resetErr.errorKind)
        assertTrue(resetErr.errorKind.triggersLanRediscovery)

        val handshakeErr = mapSessionIoError(SSLHandshakeException("Certificate pinning failed"))
        assertInstanceOf(ProtocolException.TlsHandshake::class.java, handshakeErr)
        assertFalse(handshakeErr.errorKind.triggersLanRediscovery)

        val unverifiedErr = mapSessionIoError(SSLPeerUnverifiedException("Hostname mismatch"))
        assertInstanceOf(ProtocolException.TlsHandshake::class.java, unverifiedErr)
        assertFalse(unverifiedErr.errorKind.triggersLanRediscovery)
    }

    private fun createProfile(
        caPem: String,
        port: Int,
        ip: String = "127.0.0.1",
    ): DeviceProfile {
        return DeviceProfile(
            id = "dev-1",
            name = "Desktop-RS",
            ip = ip,
            port = port,
            secretKeyHex = MockWindSendTlsServer.DEFAULT_SECRET_KEY_HEX,
            trustedCertificatePem = caPem,
            autoSelect = true,
        )
    }

    private class ClosingByteSource(
        private val delegate: PositionedByteSource,
        private val closedFlag: AtomicBoolean,
    ) : PositionedByteSource by delegate {
        override fun close() {
            closedFlag.set(true)
            delegate.close()
        }
    }
}
