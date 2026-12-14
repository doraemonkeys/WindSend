package com.doraemon.windsend.protocol.transfer

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.PathType
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.RouteTransferInfo
import com.doraemon.windsend.protocol.client.ClientTimeouts
import com.doraemon.windsend.protocol.client.MockWindSendTlsServer
import com.doraemon.windsend.protocol.client.WindSendClient
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.io.FileChannelByteSink
import com.doraemon.windsend.protocol.io.SequentialStreamByteSink
import com.doraemon.windsend.protocol.tls.JvmTlsSocketConnector
import com.doraemon.windsend.protocol.tls.TestCertificateAuthority
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class FileDownloaderTlsIntegrationTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `DownloadPlan handles Windows separators, nested dirs without doubling basename, and traversal sanitization`() {
        val items = listOf(
            // Standalone image -> IMAGES bucket
            RouteTransferInfo(
                remotePath = """C:\Users\Alice\Desktop\Shot.PNG""",
                size = 2048L,
                type = PathType.FILE,
                savePath = "",
            ),
            // Standalone document -> FILES bucket
            RouteTransferInfo(
                remotePath = """C:\Users\Alice\Desktop\notes.pdf""",
                size = 4096L,
                type = PathType.FILE,
                savePath = "",
            ),
            // Copied folder root dir (savePath == "")
            RouteTransferInfo(
                remotePath = """C:\Users\Alice\Work\MyProj""",
                size = 0L,
                type = PathType.DIR,
                savePath = "",
            ),
            // Nested empty dir from copy.rs (savePath already includes dir basename)
            RouteTransferInfo(
                remotePath = "C:/Users/Alice/Work/MyProj/sub/empty_dir",
                size = 0L,
                type = PathType.DIR,
                savePath = """MyProj\sub\empty_dir""",
            ),
            // Image inside copied folder MUST stay inside FILES bucket to preserve folder tree
            RouteTransferInfo(
                remotePath = "C:/Users/Alice/Work/MyProj/assets/logo.png",
                size = 1024L,
                type = PathType.FILE,
                savePath = """MyProj\assets""",
            ),
            // Malicious traversal segments stripped cleanly
            RouteTransferInfo(
                remotePath = """..\..\evil.txt""",
                size = 10L,
                type = PathType.FILE,
                savePath = """..\escape\safe""",
            ),
        )

        val plan = DownloadPlan.fromServerItems(items)

        assertEquals(listOf("MyProj", "MyProj/sub/empty_dir"), plan.directories)
        assertEquals(4, plan.files.size)
        assertEquals(2048L + 4096L + 1024L + 10L, plan.totalBytes)

        val shot = plan.files[0]
        assertEquals("""C:\Users\Alice\Desktop\Shot.PNG""", shot.remotePath)
        assertEquals("Shot.PNG", shot.fileName)
        assertEquals("", shot.relativeParentDir)
        assertEquals(DownloadTargetBucket.IMAGES, shot.bucket)

        val notes = plan.files[1]
        assertEquals(DownloadTargetBucket.FILES, notes.bucket)

        val logo = plan.files[2]
        assertEquals("MyProj/assets", logo.relativeParentDir)
        assertEquals("MyProj/assets/logo.png", logo.relativePath)
        assertEquals(DownloadTargetBucket.FILES, logo.bucket)

        val sanitized = plan.files[3]
        assertEquals("escape/safe", sanitized.relativeParentDir)
        assertEquals("evil.txt", sanitized.fileName)
    }

    @Test
    fun `large seekable file downloads in parallel chunks over pinned TLS and verifies exact bytes`() = runBlocking {
        val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "peer-download.internal")
        MockWindSendTlsServer(certPair).use { server ->
            val remotePath = """C:\Users\Test\Videos\movie.mp4"""
            val payload = ByteArray(512 * 1024 + 271) { ((it * 29 + 7) and 0xFF).toByte() }
            server.downloadableFiles[remotePath] = payload

            val diagnostics = DiagnosticRecorder()
            val client = WindSendClient(JvmTlsSocketConnector(), diagnostics)
            val downloader = FileDownloader(
                diagnostics = diagnostics,
                minPartBytes = 64 * 1024L,
                streamBufferBytes = 16 * 1024,
            )
            val profile = createProfile(certPair.caPem, server.port)
            val plan = DownloadPlan.fromServerItems(
                listOf(RouteTransferInfo(remotePath = remotePath, size = payload.size.toLong(), type = PathType.FILE)),
            )

            val progressEvents = CopyOnWriteArrayList<TransferProgressSnapshot>()
            val result = downloader.download(
                plan = plan,
                deviceId = profile.id,
                connector = client.sessionConnector(profile, "Pixel-9"),
                destinationFactory = tempDirDestinationFactory(tempDir, seekable = true),
                maxConcurrency = 4,
                onProgress = { progressEvents.add(it) },
            )

            assertEquals(1, result.fileCount)
            assertEquals(payload.size.toLong(), result.totalBytes)
            assertEquals(4, server.downloadRequests.size, "Expected 4 parallel range downloads")
            assertTrue(server.downloadRequests.all { it.first == remotePath }, "Server must receive exact remotePath")
            assertEquals(0, server.endConnectionCount.get(), "Direct download must skip endConnection")
            assertTrue(progressEvents.isNotEmpty())
            assertEquals(payload.size.toLong(), progressEvents.last().transferredBytes)

            val savedFile = tempDir.resolve("files/movie.mp4")
            assertTrue(Files.exists(savedFile))
            assertArrayEquals(payload, Files.readAllBytes(savedFile))
        }
    }

    @Test
    fun `non-seekable sink automatically falls back to single sequential chunk without temp copy`() = runBlocking {
        val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "peer-download.internal")
        MockWindSendTlsServer(certPair).use { server ->
            val remotePath = "/home/user/archive.bin"
            val payload = ByteArray(300 * 1024 + 19) { ((it * 13 + 3) and 0xFF).toByte() }
            server.downloadableFiles[remotePath] = payload

            val diagnostics = DiagnosticRecorder()
            val client = WindSendClient(JvmTlsSocketConnector(), diagnostics)
            val downloader = FileDownloader(
                diagnostics = diagnostics,
                minPartBytes = 64 * 1024L,
                streamBufferBytes = 16 * 1024,
            )
            val profile = createProfile(certPair.caPem, server.port)
            val plan = DownloadPlan.fromServerItems(
                listOf(RouteTransferInfo(remotePath = remotePath, size = payload.size.toLong(), type = PathType.FILE)),
            )

            val result = downloader.download(
                plan = plan,
                deviceId = profile.id,
                connector = client.sessionConnector(profile, "Pixel-9"),
                destinationFactory = tempDirDestinationFactory(tempDir, seekable = false),
                maxConcurrency = 4,
            )

            assertEquals(1, result.fileCount)
            assertEquals(1, server.downloadRequests.size, "Non-seekable sink must stream in a single sequential range")
            assertEquals(0L to payload.size.toLong(), server.downloadRequests.single().let { it.second to it.third })
            assertArrayEquals(payload, Files.readAllBytes(tempDir.resolve("files/archive.bin")))
        }
    }

    @Test
    fun `downloads mixed folder with empty dirs, zero-byte files, and reuses warm sessions for small files`() = runBlocking {
        val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "peer-download.internal")
        MockWindSendTlsServer(certPair).use { server ->
            val f1 = """C:\Docs\Proj\readme.txt"""
            val f2 = """C:\Docs\Proj\empty.txt"""
            val f3 = """C:\Docs\Proj\sub\pic.png"""
            server.downloadableFiles[f1] = "hello readme".toByteArray()
            server.downloadableFiles[f2] = ByteArray(0)
            server.downloadableFiles[f3] = ByteArray(8 * 1024) { (it % 199).toByte() }

            val diagnostics = DiagnosticRecorder()
            val client = WindSendClient(JvmTlsSocketConnector(), diagnostics)
            val downloader = FileDownloader(diagnostics = diagnostics, minPartBytes = 64 * 1024L)
            val profile = createProfile(certPair.caPem, server.port)

            val plan = DownloadPlan.fromServerItems(
                listOf(
                    RouteTransferInfo(remotePath = """C:\Docs\Proj""", size = 0L, type = PathType.DIR, savePath = ""),
                    RouteTransferInfo(remotePath = "C:/Docs/Proj/empty_folder", size = 0L, type = PathType.DIR, savePath = """Proj\empty_folder"""),
                    RouteTransferInfo(remotePath = f1, size = 12L, type = PathType.FILE, savePath = "Proj"),
                    RouteTransferInfo(remotePath = f2, size = 0L, type = PathType.FILE, savePath = "Proj"),
                    RouteTransferInfo(remotePath = f3, size = 8 * 1024L, type = PathType.FILE, savePath = """Proj\sub"""),
                ),
            )

            val result = downloader.download(
                plan = plan,
                deviceId = profile.id,
                connector = client.sessionConnector(profile, "Pixel-9"),
                destinationFactory = tempDirDestinationFactory(tempDir, seekable = true),
                maxConcurrency = 1,
            )

            assertEquals(3, result.fileCount)
            assertEquals(2, result.createdDirectoryCount)
            assertEquals(0, result.skippedEmptyDirectoryCount)
            assertEquals(1, server.totalConnectionsAccepted.get(), "Sequential small files must reuse 1 warm TLS session")
            assertEquals(2, server.downloadRequests.size, "0-byte file should not waste a network round-trip")
            assertTrue(Files.isDirectory(tempDir.resolve("files/Proj/empty_folder")))
            assertArrayEquals("hello readme".toByteArray(), Files.readAllBytes(tempDir.resolve("files/Proj/readme.txt")))
            assertEquals(0L, Files.size(tempDir.resolve("files/Proj/empty.txt")))
            assertArrayEquals(server.downloadableFiles[f3], Files.readAllBytes(tempDir.resolve("files/Proj/sub/pic.png")))
        }
    }

    @Test
    fun `cancelling or truncated download aborts sink and leaves no partial file behind`() = runBlocking {
        val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "peer-download.internal")
        MockWindSendTlsServer(certPair).use { server ->
            val remotePath = "/tmp/huge.bin"
            server.downloadableFiles[remotePath] = ByteArray(256 * 1024) { 5 }
            server.filePartDelayMs.set(3_000L)

            val diagnostics = DiagnosticRecorder()
            val client = WindSendClient(JvmTlsSocketConnector(), diagnostics)
            val downloader = FileDownloader(diagnostics = diagnostics, minPartBytes = 64 * 1024L)
            val profile = createProfile(certPair.caPem, server.port)
            val plan = DownloadPlan.fromServerItems(
                listOf(RouteTransferInfo(remotePath = remotePath, size = 256 * 1024L, type = PathType.FILE)),
            )

            var caught: Throwable? = null
            val job = launch(Dispatchers.Default) {
                try {
                    downloader.download(
                        plan = plan,
                        deviceId = profile.id,
                        connector = client.sessionConnector(profile, "Pixel-9"),
                        destinationFactory = tempDirDestinationFactory(tempDir, seekable = true),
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
            assertFalse(
                Files.exists(tempDir.resolve("files/huge.bin")),
                "Cancelled download must abort and delete partial file",
            )
            val cancelEvent = diagnostics.recentEvents().last { it.event == "transfer.download.cancelled" }
            assertEquals(DiagnosticErrorKind.CANCELLED, cancelEvent.errorKind)

            // Truncated stream mid-body must fail with Framing and clean up partial file too.
            server.filePartDelayMs.set(0L)
            server.truncateDownloadBytes.set(1024L)
            val failure = runCatching {
                downloader.download(
                    plan = plan,
                    deviceId = profile.id,
                    connector = client.sessionConnector(profile, "Pixel-9"),
                    destinationFactory = tempDirDestinationFactory(tempDir, seekable = true),
                    maxConcurrency = 2,
                )
            }.exceptionOrNull()

            assertInstanceOf(ProtocolException.Framing::class.java, failure)
            assertFalse(
                Files.exists(tempDir.resolve("files/huge.bin")),
                "Truncated download must abort and delete partial file",
            )
        }
    }

    @Test
    fun `tracks skipped empty directories separately and maps storage SecurityException to StoragePermission`() =
        runBlocking {
            val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "peer-download.internal")
            MockWindSendTlsServer(certPair).use { server ->
                val diagnostics = DiagnosticRecorder()
                val client = WindSendClient(JvmTlsSocketConnector(), diagnostics)
                val downloader = FileDownloader(diagnostics = diagnostics)
                val profile = createProfile(certPair.caPem, server.port)

                val emptyDirsPlan = DownloadPlan.fromServerItems(
                    listOf(
                        RouteTransferInfo(remotePath = """C:\EmptyA""", size = 0L, type = PathType.DIR, savePath = ""),
                        RouteTransferInfo(
                            remotePath = """C:\EmptyA\Nested""",
                            size = 0L,
                            type = PathType.DIR,
                            savePath = """EmptyA\Nested""",
                        ),
                    ),
                )
                val mediaStoreSkippingFactory = object : DownloadDestinationFactory {
                    override suspend fun createDirectory(relativePath: String): Boolean = false
                    override suspend fun openFileSink(entry: DownloadFileEntry): OpenedDownloadTarget = error("unused")
                }

                val skippedResult = downloader.download(
                    plan = emptyDirsPlan,
                    deviceId = profile.id,
                    connector = client.sessionConnector(profile, "Pixel-9"),
                    destinationFactory = mediaStoreSkippingFactory,
                    maxConcurrency = 1,
                )
                assertEquals(0, skippedResult.fileCount)
                assertEquals(0, skippedResult.createdDirectoryCount)
                assertEquals(2, skippedResult.skippedEmptyDirectoryCount)

                val deniedFactory = object : DownloadDestinationFactory {
                    override suspend fun createDirectory(relativePath: String): Boolean {
                        throw SecurityException("SAF grant revoked")
                    }

                    override suspend fun openFileSink(entry: DownloadFileEntry): OpenedDownloadTarget = error("unused")
                }
                val permFailure = runCatching {
                    downloader.download(
                        plan = emptyDirsPlan,
                        deviceId = profile.id,
                        connector = client.sessionConnector(profile, "Pixel-9"),
                        destinationFactory = deniedFactory,
                        maxConcurrency = 1,
                    )
                }.exceptionOrNull()

                val storageErr = assertInstanceOf(ProtocolException.StoragePermission::class.java, permFailure)
                assertEquals(DiagnosticErrorKind.STORAGE_PERMISSION, storageErr.errorKind)
            }
        }

    @Test
    fun `defers directory creation until files succeed and excludes populated directories from MediaStore skip count`() =
        runBlocking {
            val certPair = TestCertificateAuthority.generateWindSendPair(fakeDomain = "peer-download.internal")
            MockWindSendTlsServer(certPair).use { server ->
                val f1 = """C:\Docs\Proj\readme.txt"""
                server.downloadableFiles[f1] = "hello".toByteArray()

                val diagnostics = DiagnosticRecorder()
                val client = WindSendClient(JvmTlsSocketConnector(), diagnostics)
                val downloader = FileDownloader(diagnostics = diagnostics)
                val profile = createProfile(certPair.caPem, server.port)

                val mixedPlan = DownloadPlan.fromServerItems(
                    listOf(
                        RouteTransferInfo(remotePath = """C:\Docs\Proj""", size = 0L, type = PathType.DIR, savePath = ""),
                        RouteTransferInfo(
                            remotePath = """C:\Docs\Proj\empty_only""",
                            size = 0L,
                            type = PathType.DIR,
                            savePath = """Proj\empty_only""",
                        ),
                        RouteTransferInfo(remotePath = f1, size = 5L, type = PathType.FILE, savePath = "Proj"),
                    ),
                )

                // 1. Failing connect must NOT create any directories prematurely.
                val createdBeforeFailure = CopyOnWriteArrayList<String>()
                val spyFactory = object : DownloadDestinationFactory {
                    override suspend fun createDirectory(relativePath: String): Boolean {
                        createdBeforeFailure.add(relativePath)
                        return true
                    }

                    override suspend fun openFileSink(entry: DownloadFileEntry): OpenedDownloadTarget {
                        return tempDirDestinationFactory(tempDir.resolve("fail-case"), seekable = true).openFileSink(entry)
                    }
                }
                val failingConnector = SessionConnector { request ->
                    assertEquals(SessionRequest.Required(ConnectionPreference.AUTO), request)
                    throw ProtocolException.NetworkUnreachable("stale ip")
                }
                val connectErr = runCatching {
                    downloader.download(
                        plan = mixedPlan,
                        deviceId = profile.id,
                        connector = failingConnector,
                        destinationFactory = spyFactory,
                        maxConcurrency = 1,
                    )
                }.exceptionOrNull()
                assertInstanceOf(ProtocolException.NetworkUnreachable::class.java, connectErr)
                assertTrue(createdBeforeFailure.isEmpty(), "Directories must not be created before network downloads succeed")

                // 2. Under MediaStore (createDirectory == false), populated parent dirs count as created
                //    via file RELATIVE_PATH; only genuinely empty dirs count as skippedEmptyDirectoryCount.
                val requestedEmptyDirs = CopyOnWriteArrayList<String>()
                val mediaStoreFactory = object : DownloadDestinationFactory {
                    private val delegate = tempDirDestinationFactory(tempDir.resolve("mediastore-case"), seekable = true)
                    override suspend fun createDirectory(relativePath: String): Boolean {
                        requestedEmptyDirs.add(relativePath)
                        return false
                    }

                    override suspend fun openFileSink(entry: DownloadFileEntry): OpenedDownloadTarget {
                        return delegate.openFileSink(entry)
                    }
                }
                val mixedMediaStoreResult = downloader.download(
                    plan = mixedPlan,
                    deviceId = profile.id,
                    connector = client.sessionConnector(profile, "Pixel-9"),
                    destinationFactory = mediaStoreFactory,
                    maxConcurrency = 1,
                )
                assertEquals(listOf("Proj/empty_only"), requestedEmptyDirs)
                assertEquals(1, mixedMediaStoreResult.createdDirectoryCount)
                assertEquals(0, mixedMediaStoreResult.createdEmptyDirectoryCount)
                assertEquals(1, mixedMediaStoreResult.skippedEmptyDirectoryCount)
                assertEquals(2, mixedMediaStoreResult.totalRequestedDirectoryCount)

                // 3. Populated-only folder under MediaStore must report 0 skipped empty directories.
                val populatedOnlyPlan = DownloadPlan.fromServerItems(
                    listOf(
                        RouteTransferInfo(remotePath = """C:\Docs\Proj""", size = 0L, type = PathType.DIR, savePath = ""),
                        RouteTransferInfo(remotePath = f1, size = 5L, type = PathType.FILE, savePath = "Proj"),
                    ),
                )
                requestedEmptyDirs.clear()
                val populatedResult = downloader.download(
                    plan = populatedOnlyPlan,
                    deviceId = profile.id,
                    connector = client.sessionConnector(profile, "Pixel-9"),
                    destinationFactory = mediaStoreFactory,
                    maxConcurrency = 1,
                )
                assertTrue(requestedEmptyDirs.isEmpty())
                assertEquals(1, populatedResult.createdDirectoryCount)
                assertEquals(0, populatedResult.createdEmptyDirectoryCount)
                assertEquals(0, populatedResult.skippedEmptyDirectoryCount)
            }
        }

    private fun tempDirDestinationFactory(root: Path, seekable: Boolean): DownloadDestinationFactory {
        val counter = AtomicInteger(0)
        return object : DownloadDestinationFactory {
            override suspend fun createDirectory(relativePath: String): Boolean {
                Files.createDirectories(root.resolve("files").resolve(relativePath))
                return true
            }

            override suspend fun openFileSink(entry: DownloadFileEntry): OpenedDownloadTarget {
                val baseDir = if (entry.bucket == DownloadTargetBucket.IMAGES) {
                    root.resolve("images")
                } else {
                    root.resolve("files")
                }
                val targetPath = baseDir.resolve(entry.relativePath)
                targetPath.parent?.let { Files.createDirectories(it) }
                val sink = if (seekable) {
                    FileChannelByteSink.create(targetPath)
                } else {
                    SequentialStreamByteSink(
                        output = FileOutputStream(targetPath.toFile()),
                        onAbort = { runCatching { Files.deleteIfExists(targetPath) } },
                    )
                }
                val descriptor = SavedDownloadItem(
                    displayName = entry.fileName,
                    relativePath = entry.relativePath,
                    sizeBytes = entry.sizeBytes,
                    bucket = entry.bucket,
                    locationUri = targetPath.toUri().toString(),
                    mimeType = "application/octet-stream",
                )
                counter.incrementAndGet()
                return OpenedDownloadTarget(sink = sink, descriptor = descriptor)
            }
        }
    }

    private fun createProfile(caPem: String, port: Int): DeviceProfile {
        return DeviceProfile(
            id = "dev-dl-1",
            name = "Desktop-RS",
            ip = "127.0.0.1",
            port = port,
            secretKeyHex = MockWindSendTlsServer.DEFAULT_SECRET_KEY_HEX,
            trustedCertificatePem = caPem,
            autoSelect = false,
        )
    }
}
