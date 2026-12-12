package com.doraemon.windsend.transfer

import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.RequestTiming
import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.history.HistoryFileItem
import com.doraemon.windsend.history.HistoryUriAccess
import com.doraemon.windsend.history.TransferHistoryRecorder
import com.doraemon.windsend.io.FolderScanException
import com.doraemon.windsend.io.ResolvedUploadBatch
import com.doraemon.windsend.protocol.PathType
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.RouteAction
import com.doraemon.windsend.protocol.RouteDataType
import com.doraemon.windsend.protocol.RouteResponseHead
import com.doraemon.windsend.protocol.RouteTransferInfo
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
import com.doraemon.windsend.protocol.io.FileChannelByteSink
import com.doraemon.windsend.protocol.io.SequentialStreamByteSource
import com.doraemon.windsend.protocol.io.StreamLengthException
import com.doraemon.windsend.protocol.tls.TransportConnection
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transfer.DownloadDestinationFactory
import com.doraemon.windsend.protocol.transfer.DownloadFileEntry
import com.doraemon.windsend.protocol.transfer.DownloadPlan
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import com.doraemon.windsend.protocol.transfer.FileDownloader
import com.doraemon.windsend.protocol.transfer.FileUploader
import com.doraemon.windsend.protocol.transfer.OpenedDownloadTarget
import com.doraemon.windsend.protocol.transfer.OpenedSession
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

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

            // Same device must reject concurrent overlapping upload or download cleanly AND emit
            // a global completion event so fire-and-forget callers surface user feedback.
            val emittedEvents = mutableListOf<TransferCompletionEvent>()
            val collector = scope.launch {
                coordinator.completionEvents.collect { event ->
                    synchronized(emittedEvents) { emittedEvents.add(event) }
                }
            }
            delay(20L)

            val busyUpload = coordinator.startUpload(
                deviceId = "dev-1",
                resolveBatch = { ResolvedUploadBatch(UploadPlan(emptyList())) },
            ).awaitOutcome()
            assertTrue(busyUpload is TransferOutcome.Failed)
            assertEquals(TransferFailureKind.DEVICE_BUSY_LOCAL, (busyUpload as TransferOutcome.Failed).failureKind)
            assertTrue(!busyUpload.diagnosticOpId.isNullOrBlank())

            val busyDownload = coordinator.startDownload(
                deviceId = "dev-1",
                plan = singleDownloadPlan("/tmp/a.txt", 10L),
            ).awaitOutcome()
            assertTrue(busyDownload is TransferOutcome.Failed)
            assertEquals(TransferDirection.DOWNLOAD, busyDownload.direction)
            assertEquals(TransferFailureKind.DEVICE_BUSY_LOCAL, (busyDownload as TransferOutcome.Failed).failureKind)
            delay(20L)
            val failedEventCount = synchronized(emittedEvents) {
                emittedEvents.count { it.outcome is TransferOutcome.Failed }
            }
            assertEquals(2, failedEventCount)
            collector.cancel()
            assertTrue(coordinator.activeTransfers.value.containsKey("dev-1"))

            firstHandle.cancel()
            val cancelledOutcome = firstHandle.awaitOutcome()
            assertTrue(cancelledOutcome is TransferOutcome.Cancelled)
            assertEquals(TransferDirection.UPLOAD, cancelledOutcome.direction)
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
            val activeTransitions = mutableListOf<Boolean>()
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
                executionObserver = TransferExecutionObserver { activeMap ->
                    val hasActive = activeMap.isNotEmpty()
                    synchronized(activeTransitions) {
                        if (activeTransitions.lastOrNull() != hasActive) {
                            activeTransitions.add(hasActive)
                        }
                    }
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
            val uploaded1 = ((o1 as TransferOutcome.Success).completed as CompletedTransfer.Uploaded).result
            assertEquals(1, uploaded1.fileCount)
            assertEquals(payload.size.toLong(), uploaded1.totalBytes)
            assertTrue(coordinator.activeTransfers.value.isEmpty())
            assertEquals(listOf(true, false), activeTransitions)
        } finally {
            scope.cancel()
            serverPool.shutdownNow()
        }
    }

    @Test
    fun downloadsSingleImageAndMirrorsToClipboardCallback() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val serverPool = Executors.newCachedThreadPool()
        val dev = sampleProfile("dev-dl", "Desktop-Win")
        val remoteImagePath = """C:\Users\Alice\Pictures\shot.png"""
        val imagePayload = ByteArray(12 * 1024) { ((it * 7 + 3) and 0xFF).toByte() }
        val clipboardMirrors = AtomicInteger(0)
        val outputRoot = tempFolder.newFolder("downloads")

        try {
            val coordinator = createCoordinator(
                scope = scope,
                profiles = mapOf(dev.id to dev),
                connector = SessionConnector {
                    val transport = createInMemoryAutoAckTransport(
                        executor = serverPool,
                        downloadableFiles = mapOf(remoteImagePath to imagePayload),
                    )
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
                destinationFactory = tempDestinationFactory(outputRoot),
                downloadClipboard = DownloadClipboard { saved, _ ->
                    assertEquals("shot.png", saved.displayName)
                    assertEquals(DownloadTargetBucket.IMAGES, saved.bucket)
                    clipboardMirrors.incrementAndGet()
                    DownloadClipboardResult.FILE
                },
            )

            val outcome = coordinator.startDownload(
                deviceId = dev.id,
                plan = singleDownloadPlan(remoteImagePath, imagePayload.size.toLong()),
            ).awaitOutcome()

            assertTrue("Expected download success, got $outcome", outcome is TransferOutcome.Success)
            val success = outcome as TransferOutcome.Success
            assertEquals(TransferDirection.DOWNLOAD, success.direction)
            val downloaded = success.completed as CompletedTransfer.Downloaded
            assertEquals(DownloadClipboardResult.FILE, downloaded.clipboard)
            assertEquals(1, clipboardMirrors.get())
            assertEquals(1, downloaded.result.fileCount)
            assertArrayEquals(imagePayload, File(outputRoot, "images/shot.png").readBytes())
            assertTrue(coordinator.activeTransfers.value.isEmpty())
        } finally {
            scope.cancel()
            serverPool.shutdownNow()
        }
    }

    @Test
    fun preservesTypedErrorKindsAndCorrelatedOpIdAcrossPrepareAndTransferFailures() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val diagnostics = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.DEBUG)
        val dev = sampleProfile("dev-err", "Desktop-Err")

        try {
            val coordinator = createCoordinator(
                scope = scope,
                profiles = mapOf(dev.id to dev),
                connector = SessionConnector {
                    throw ProtocolException.RelayDeviceOffline("peer offline")
                },
                diagnostics = diagnostics,
            )

            // 1. Pre-executor storage permission error during resolveBatch
            val permOutcome = coordinator.startUpload(
                deviceId = dev.id,
                operation = DiagnosticOperationContext("op-perm-1"),
                resolveBatch = { throw SecurityException("SAF grant revoked") },
            ).awaitOutcome() as TransferOutcome.Failed
            assertEquals(TransferFailureKind.PROTOCOL_OR_IO, permOutcome.failureKind)
            assertEquals(DiagnosticErrorKind.STORAGE_PERMISSION, permOutcome.errorKind)
            assertEquals("op-perm-1", permOutcome.diagnosticOpId)
            val permEvents = diagnostics.recentEvents(query = "op-perm-1")
            assertTrue(permEvents.any { it.event == "transfer.upload.prepare_failed" && it.errorKind == DiagnosticErrorKind.STORAGE_PERMISSION })

            // 2. Protocol failure during transfer keeps RelayDeviceOffline and single opId across layers
            val payload = ByteArray(1024) { 9 }
            val relayOutcome = coordinator.startUpload(
                deviceId = dev.id,
                operation = DiagnosticOperationContext("op-relay-2", RequestTiming("file_picker", selectedNanos = System.nanoTime())),
                resolveBatch = { ResolvedUploadBatch(singleFilePlan("a.bin", payload)) },
            ).awaitOutcome() as TransferOutcome.Failed
            assertEquals(TransferFailureKind.PROTOCOL_OR_IO, relayOutcome.failureKind)
            assertEquals(DiagnosticErrorKind.RELAY_DEVICE_OFFLINE, relayOutcome.errorKind)
            assertEquals("op-relay-2", relayOutcome.diagnosticOpId)
            val relayEvents = diagnostics.recentEvents(query = "op-relay-2").map { it.event }
            val dispatch = diagnostics.recentEvents(query = "op-relay-2").single { it.event == "device_action.pasteFile.start" }
            assertEquals("file_picker", dispatch.fields["entry"])
            assertTrue(dispatch.fields.getValue("selectionToRequestMs").toLong() >= 0L)
            assertTrue("transfer.upload.start" in relayEvents)
            assertTrue("transfer.upload.failed" in relayEvents)
            assertTrue("device_action.pasteFile.failed" in relayEvents)

            // 3. Missing device returns typed DEVICE_NOT_FOUND
            val missing = coordinator.startUpload(
                deviceId = "does-not-exist",
                resolveBatch = { ResolvedUploadBatch(UploadPlan(emptyList())) },
            ).awaitOutcome() as TransferOutcome.Failed
            assertEquals(TransferFailureKind.DEVICE_NOT_FOUND, missing.failureKind)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun incorrectOrUnconfirmedStreamLengthsFailWithCorrelatedSourceDiagnostics() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val serverPool = Executors.newCachedThreadPool()
        val diagnostics = DiagnosticRecorder()
        val dev = sampleProfile("dev-stream", "Desktop")
        try {
            val coordinator = createCoordinator(
                scope = scope,
                profiles = mapOf(dev.id to dev),
                connector = SessionConnector {
                    val cipher = AesGcmCipher.fromHex(TEST_SECRET_HEX)
                    val session = WindSendSession(
                        connection = createInMemoryAutoAckTransport(serverPool),
                        localDeviceName = "Pixel-Unit",
                        targetIp = "127.0.0.1",
                        cipher = cipher,
                        authGenerator = AuthHeaderGenerator(cipher),
                    )
                    OpenedSession(session, ConnectionMode.DIRECT)
                },
                diagnostics = diagnostics,
            )

            for ((content, reason) in listOf(
                "ABC" to StreamLengthException.Reason.EARLY_EOF,
                "ABCDEF" to StreamLengthException.Reason.EXTRA_DATA,
                "ABCD" to StreamLengthException.Reason.EOF_TIMEOUT,
            )) {
                val opId = "op-stream-$reason"
                val input = PipedInputStream()
                val writer = PipedOutputStream(input)
                writer.write(content.toByteArray())
                val stall = reason == StreamLengthException.Reason.EOF_TIMEOUT
                if (!stall) writer.close()
                val entry = UploadSourceEntry(
                    relativePath = "folder/item.bin",
                    displayName = "item.bin",
                    sizeBytes = 4,
                    // A folder entry may only reveal its pipe when the source is opened.
                    readMode = UploadReadMode.FILE_CHANNEL,
                    openSource = { SequentialStreamByteSource(input, 4, eofTimeoutMs = if (stall) 100 else 5_000) },
                )
                val result = writer.use {
                    coordinator.startUpload(
                        deviceId = dev.id,
                        operation = DiagnosticOperationContext(opId),
                        resolveBatch = { ResolvedUploadBatch(UploadPlan(listOf(entry))) },
                    ).awaitOutcome()
                } as TransferOutcome.Failed
                val expected = if (stall) {
                    TransferFailureKind.SOURCE_EOF_TIMEOUT
                } else {
                    TransferFailureKind.SOURCE_LENGTH_MISMATCH
                }
                assertEquals(expected, result.failureKind)
                assertEquals(DiagnosticErrorKind.IO_SOURCE, result.errorKind)
                assertEquals(opId, result.diagnosticOpId)
                val events = diagnostics.recentEvents().filter { it.opId == opId }
                val failure = events.single { it.event == "transfer.upload.failed" }
                assertEquals(reason.name, failure.fields["lengthFailure"])
                assertEquals("4", failure.fields["declaredBytes"])
                assertEquals(minOf(4, content.length).toString(), failure.fields["failureOffset"])
                assertTrue(failure.fields.getValue("fileId").toLong() > 0)
                val start = events.single { it.event == "transfer.upload.start" }
                assertEquals(start.fields.getValue("protocolOpId"), failure.fields["protocolOpId"])
                assertFalse(events.any { it.event == "transfer.upload.complete" })
                assertTrue(coordinator.activeTransfers.value.isEmpty())
            }
        } finally {
            scope.cancel()
            serverPool.shutdownNow()
        }
    }

    @Test
    fun incompleteFolderScansNeverStartAnUploadAndReportTheScanContext() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val diagnostics = DiagnosticRecorder()
        val dev = sampleProfile("dev-folder", "Desktop")
        val connections = AtomicInteger()
        try {
            val coordinator = createCoordinator(
                scope = scope,
                profiles = mapOf(dev.id to dev),
                connector = SessionConnector {
                    connections.incrementAndGet()
                    error("Incomplete scans cannot be uploaded")
                },
                diagnostics = diagnostics,
            )
            for ((reason, expected) in listOf(
                FolderScanException.Reason.LOADING to TransferFailureKind.FOLDER_NOT_READY,
                FolderScanException.Reason.PARTIAL_DOCUMENT to TransferFailureKind.FOLDER_NOT_READY,
                FolderScanException.Reason.PROVIDER_ERROR to TransferFailureKind.FOLDER_UNREADABLE,
                FolderScanException.Reason.PERMISSION_DENIED to TransferFailureKind.FOLDER_PERMISSION_DENIED,
            )) {
                val opId = "folder-${reason.name}"
                val result = coordinator.startUpload(
                    deviceId = dev.id,
                    startKind = TransferStartKind.FOLDER_UPLOAD,
                    operation = DiagnosticOperationContext(opId),
                    resolveBatch = { throw FolderScanException(reason, directoryIndex = 3, rowsRead = 2) },
                ).awaitOutcome() as TransferOutcome.Failed
                assertEquals(expected, result.failureKind)
                val kind = if (expected == TransferFailureKind.FOLDER_PERMISSION_DENIED) {
                    DiagnosticErrorKind.STORAGE_PERMISSION
                } else {
                    DiagnosticErrorKind.IO_SOURCE
                }
                assertEquals(kind, result.errorKind)
                assertEquals(opId, result.diagnosticOpId)
                val failure = diagnostics.recentEvents().single {
                    it.opId == opId && it.event == "transfer.upload.prepare_failed"
                }
                assertEquals(reason.name, failure.fields["scanReason"])
                assertEquals("3", failure.fields["directoryIndex"])
                assertEquals("2", failure.fields["rowsRead"])
                assertTrue(coordinator.activeTransfers.value.isEmpty())
            }
            assertEquals(0, connections.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancellingLazyTransferBeforeStartReleasesDeviceLockCleanly() = runBlocking {
        // Already-cancelled scope forces CoroutineStart.LAZY job to cancel before its body can run.
        val cancelledScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        cancelledScope.cancel()
        val dev = sampleProfile("dev-lazy", "Desktop-Lazy")
        val observerSnapshots = mutableListOf<Boolean>()
        val coordinator = createCoordinator(
            scope = cancelledScope,
            profiles = mapOf(dev.id to dev),
            connector = SessionConnector { error("Should never dial on cancelled scope") },
            executionObserver = TransferExecutionObserver { active ->
                synchronized(observerSnapshots) { observerSnapshots.add(active.isNotEmpty()) }
            },
        )

        val handle = coordinator.startUpload(
            deviceId = dev.id,
            resolveBatch = { ResolvedUploadBatch(singleFilePlan("a.bin", ByteArray(16))) },
        )
        val outcome = handle.awaitOutcome()
        assertTrue("Expected Cancelled outcome, got $outcome", outcome is TransferOutcome.Cancelled)
        assertFalse(
            "Device must not stay locked in activeTransfers when LAZY job cancels before start()",
            coordinator.activeTransfers.value.containsKey(dev.id),
        )
        // A second attempt on the same device must NOT hit DEVICE_BUSY_LOCAL.
        val second = coordinator.startUpload(
            deviceId = dev.id,
            resolveBatch = { ResolvedUploadBatch(singleFilePlan("b.bin", ByteArray(16))) },
        ).awaitOutcome()
        assertTrue("Expected Cancelled instead of DEVICE_BUSY_LOCAL, got $second", second is TransferOutcome.Cancelled)
    }

    @Test
    fun tracksConnectionModeAndAwaitsEnvironmentBeforeDialing() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val serverPool = Executors.newCachedThreadPool()
        val dev = sampleProfile("dev-relay-badge", "Desktop-Relay")
        val envGate = CompletableDeferred<Unit>()
        val envAwaited = AtomicInteger(0)
        val observedModes = mutableListOf<ConnectionMode?>()

        try {
            val coordinator = createCoordinator(
                scope = scope,
                profiles = mapOf(dev.id to dev),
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
                    OpenedSession(session, ConnectionMode.RELAY)
                },
                awaitEnvironmentReady = {
                    envAwaited.incrementAndGet()
                    envGate.await()
                },
            )
            val collector = scope.launch {
                coordinator.activeTransfers.collect { map ->
                    map[dev.id]?.connectionMode?.let { mode ->
                        synchronized(observedModes) { observedModes.add(mode) }
                    }
                }
            }

            val handle = coordinator.startUpload(
                deviceId = dev.id,
                resolveBatch = { ResolvedUploadBatch(singleFilePlan("relay.bin", ByteArray(4096) { 5 })) },
            )
            delay(30L)
            assertEquals(1, envAwaited.get())
            envGate.complete(Unit)

            val outcome = handle.awaitOutcome()
            collector.cancel()
            assertTrue("Expected Success, got $outcome", outcome is TransferOutcome.Success)
            assertTrue(
                "ActiveTransferState must expose ConnectionMode.RELAY for non-blocking UI badge",
                synchronized(observedModes) { ConnectionMode.RELAY in observedModes },
            )
        } finally {
            scope.cancel()
            serverPool.shutdownNow()
        }
    }

    @Test
    fun deliversSynchronousRejectionDirectlyToCompletionCallbackAndSharedActiveStore() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val sharedStore = MutableStateFlow<Map<String, ActiveTransferState>>(emptyMap())
        val delivered = mutableListOf<TransferCompletionEvent>()
        try {
            val coordinator = createCoordinator(
                scope = scope,
                profiles = emptyMap(),
                connector = SessionConnector { error("unused") },
                onCompletionEvent = { event -> synchronized(delivered) { delivered.add(event) } },
                activeTransfersStore = sharedStore,
            )

            val outcome = coordinator.startUpload(
                deviceId = "missing-dev",
                resolveBatch = { ResolvedUploadBatch(UploadPlan(emptyList())) },
            ).awaitOutcome()

            assertTrue(outcome is TransferOutcome.Failed)
            assertEquals(1, delivered.size)
            assertEquals(TransferFailureKind.DEVICE_NOT_FOUND, (delivered.first().outcome as TransferOutcome.Failed).failureKind)
            assertTrue(sharedStore.value.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun recordsOutgoingUploadAndIncomingDownloadExactlyOnceInHistoryRecorder() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val serverPool = Executors.newCachedThreadPool()
        val dev = sampleProfile("dev-hist", "Desktop-Hist")
        val remotePath = """C:\Temp\report.txt"""
        val fileBytes = ByteArray(2048) { (it and 0xFF).toByte() }
        val outputRoot = tempFolder.newFolder("hist-dl")
        val recordedTransfers = mutableListOf<Triple<HistoryDirection, List<HistoryFileItem>, String?>>()
        val fakeHistory = object : TransferHistoryRecorder {
            override fun recordTextAsync(
                direction: HistoryDirection,
                peerDeviceId: String,
                peerDeviceName: String,
                text: String,
                diagnosticOpId: String?,
            ) = Unit

            override fun recordClipboardImageAsync(
                direction: HistoryDirection,
                peerDeviceId: String,
                peerDeviceName: String,
                fileName: String,
                sizeBytes: Long,
                mimeType: String,
                locationUri: String?,
                uriAccess: HistoryUriAccess,
                diagnosticOpId: String?,
            ) = Unit

            override fun recordFileTransferAsync(
                direction: HistoryDirection,
                peerDeviceId: String,
                peerDeviceName: String,
                items: List<HistoryFileItem>,
                totalBytes: Long,
                totalFileCount: Int,
                totalDirectoryCount: Int,
                diagnosticOpId: String?,
            ) {
                synchronized(recordedTransfers) {
                    recordedTransfers.add(Triple(direction, items, diagnosticOpId))
                }
            }
        }

        try {
            val coordinator = createCoordinator(
                scope = scope,
                profiles = mapOf(dev.id to dev),
                connector = SessionConnector {
                    val transport = createInMemoryAutoAckTransport(
                        executor = serverPool,
                        downloadableFiles = mapOf(remotePath to fileBytes),
                    )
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
                destinationFactory = tempDestinationFactory(outputRoot),
                historyRecorder = fakeHistory,
                downloadClipboard = DownloadClipboard { item, _ ->
                    assertEquals("report.txt", item.displayName)
                    throw SecurityException("revoked grant")
                },
            )

            val uploadOutcome = coordinator.startUpload(
                deviceId = dev.id,
                operation = DiagnosticOperationContext("op-up-hist"),
                emitGlobalCompletionEvent = false,
                resolveBatch = { ResolvedUploadBatch(singleFilePlan("notes.txt", ByteArray(512))) },
            ).awaitOutcome()
            assertTrue(uploadOutcome is TransferOutcome.Success)

            val downloadOutcome = coordinator.startDownload(
                deviceId = dev.id,
                operation = DiagnosticOperationContext("op-dl-hist"),
                plan = singleDownloadPlan(remotePath, fileBytes.size.toLong()),
            ).awaitOutcome()
            assertTrue(downloadOutcome is TransferOutcome.Success)
            val completed = (downloadOutcome as TransferOutcome.Success).completed as CompletedTransfer.Downloaded
            assertEquals(DownloadClipboardResult.FAILED, completed.clipboard)
            assertArrayEquals(fileBytes, File(outputRoot, "files/report.txt").readBytes())

            val snapshot = synchronized(recordedTransfers) { recordedTransfers.toList() }
            assertEquals(2, snapshot.size)
            assertEquals(HistoryDirection.OUTGOING, snapshot[0].first)
            assertEquals("notes.txt", snapshot[0].second.single().name)
            assertEquals("op-up-hist", snapshot[0].third)

            assertEquals(HistoryDirection.INCOMING, snapshot[1].first)
            assertEquals("report.txt", snapshot[1].second.single().name)
            assertEquals(HistoryUriAccess.PERSISTENT, snapshot[1].second.single().uriAccess)
            assertEquals("op-dl-hist", snapshot[1].third)
        } finally {
            scope.cancel()
            serverPool.shutdownNow()
        }
    }

    @Test
    fun retainsUploadContentUrisDuringActiveTransferAndClearsOnFinish() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val serverPool = Executors.newCachedThreadPool()
        val dev = sampleProfile("dev-uri", "Desktop-Uri")
        val releaseResolve = CompletableDeferred<Unit>()
        val observedDuringObserver = mutableListOf<List<String>>()
        lateinit var coordinator: TransferCoordinator

        try {
            coordinator = createCoordinator(
                scope = scope,
                profiles = mapOf(dev.id to dev),
                connector = SessionConnector {
                    val transport = createInMemoryAutoAckTransport(executor = serverPool)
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
                executionObserver = TransferExecutionObserver {
                    observedDuringObserver.add(coordinator.activeRetainedUriStrings())
                },
            )

            val handle = coordinator.startUpload(
                deviceId = dev.id,
                retainedUriStrings = listOf("content://media/1", "content://media/2"),
                resolveBatch = {
                    releaseResolve.await()
                    ResolvedUploadBatch(singleFilePlan("pic.jpg", ByteArray(256)))
                },
            )
            assertEquals(
                listOf("content://media/1", "content://media/2"),
                coordinator.activeRetainedUriStrings(),
            )
            releaseResolve.complete(Unit)
            val outcome = handle.awaitOutcome()
            assertTrue("Expected upload success, got $outcome", outcome is TransferOutcome.Success)
            assertTrue(
                "First observer notification on start must already see retained content URIs for FGS auto-promotion",
                observedDuringObserver.first() == listOf("content://media/1", "content://media/2"),
            )
            assertTrue(
                "Retained URIs must clear on transfer finalization",
                coordinator.activeRetainedUriStrings().isEmpty(),
            )
        } finally {
            scope.cancel()
            serverPool.shutdownNow()
        }
    }

    @Test
    fun restoredUploadClaimsDeviceAndUrisBeforeResolvingTheSavedIdOnce() = runBlocking {
        val devices = MutableStateFlow<DeviceStoreState>(DeviceStoreState.Loading)
        val target = sampleProfile("saved", "Desktop")
        val diagnostics = DiagnosticRecorder()
        val coordinator = createCoordinator(
            scope = this,
            devices = devices,
            diagnostics = diagnostics,
            connector = SessionConnector { error("empty batch") },
        )
        var resolutions = 0
        val grants = listOf("content://test/restored")
        val handle = coordinator.startUpload(
            deviceId = target.id,
            retainedUriStrings = grants,
            operation = DiagnosticOperationContext("picker-id"),
            resolveBatch = {
                resolutions++
                assertEquals(target.name, coordinator.activeTransfers.value[target.id]?.deviceName)
                ResolvedUploadBatch(UploadPlan(emptyList()))
            },
        )
        yield()
        assertEquals(0, resolutions)
        assertEquals(TransferPhase.PREPARING, coordinator.activeTransfers.value[target.id]?.phase)
        assertEquals(null, coordinator.activeTransfers.value[target.id]?.deviceName)
        assertEquals(grants, coordinator.activeRetainedUriStrings())
        val duplicate = coordinator.startUpload(target.id, { error("duplicate") }).awaitOutcome()
        assertEquals(TransferFailureKind.DEVICE_BUSY_LOCAL, (duplicate as TransferOutcome.Failed).failureKind)
        devices.value = DeviceStoreState.Ready(listOf(sampleProfile("other", "Desk"), target))
        val result = handle.awaitOutcome() as TransferOutcome.Failed
        assertEquals(TransferFailureKind.NO_FILES_TO_UPLOAD, result.failureKind)
        assertEquals("picker-id", result.diagnosticOpId)
        assertEquals(1, resolutions)
        assertEquals(1, diagnostics.recentEvents(query = "transfer.awaiting_devices").size)
        assertTrue(coordinator.activeRetainedUriStrings().isEmpty())
    }

    @Test
    fun cancellationFailureAndDeletionWhileLoadingCannotSendToAnotherPeer() = runBlocking {
        val devices = MutableStateFlow<DeviceStoreState>(DeviceStoreState.Loading)
        val coordinator = createCoordinator(scope = this, devices = devices, connector = SessionConnector { error("unused") })
        fun start() = coordinator.startUpload("saved", { error("must not read files") })
        val cancelled = start()
        yield()
        cancelled.cancel()
        assertTrue(cancelled.awaitOutcome() is TransferOutcome.Cancelled)
        assertTrue(coordinator.activeTransfers.value.isEmpty())

        val failed = start()
        yield()
        devices.value = DeviceStoreState.Failed
        assertEquals(TransferFailureKind.DEVICE_LOAD_FAILED, (failed.awaitOutcome() as TransferOutcome.Failed).failureKind)
        devices.value = DeviceStoreState.Loading
        val missing = start()
        yield()
        devices.value = DeviceStoreState.Ready(listOf(sampleProfile("other", "Desk")))
        assertEquals(TransferFailureKind.DEVICE_NOT_FOUND, (missing.awaitOutcome() as TransferOutcome.Failed).failureKind)
        assertTrue(coordinator.activeTransfers.value.isEmpty())
    }

    private fun createCoordinator(
        scope: CoroutineScope,
        profiles: Map<String, DeviceProfile> = emptyMap(),
        devices: MutableStateFlow<DeviceStoreState> = MutableStateFlow(DeviceStoreState.Ready(profiles.values.toList())),
        connector: SessionConnector,
        destinationFactory: DownloadDestinationFactory = tempDestinationFactory(tempFolder.newFolder()),
        downloadClipboard: DownloadClipboard = DownloadClipboard { _, _ -> DownloadClipboardResult.FAILED },
        awaitEnvironmentReady: suspend (DeviceProfile) -> Unit = {},
        executionObserver: TransferExecutionObserver = TransferExecutionObserver.NoOp,
        diagnostics: DiagnosticRecorder = DiagnosticRecorder(),
        onCompletionEvent: (TransferCompletionEvent) -> Unit = {},
        historyRecorder: TransferHistoryRecorder = TransferHistoryRecorder.NoOp,
        activeTransfersStore: MutableStateFlow<Map<String, ActiveTransferState>> = MutableStateFlow(emptyMap()),
    ): TransferCoordinator {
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
            downloader = FileDownloader(diagnostics = diagnostics),
            destinationFactoryProvider = { destinationFactory },
            devices = devices,
            onIpDiscovered = { profile, newIp -> profile.withUpdatedIp(newIp) },
            localDeviceNameProvider = { "Pixel-Unit" },
            connectorFactory = { _, _, _ -> connector },
            downloadClipboard = downloadClipboard,
            awaitEnvironmentReady = awaitEnvironmentReady,
            executionObserver = executionObserver,
            diagnostics = diagnostics,
            onCompletionEvent = onCompletionEvent,
            historyRecorder = historyRecorder,
            activeTransfersStore = activeTransfersStore,
        )
    }

    private fun tempDestinationFactory(root: File): DownloadDestinationFactory {
        return object : DownloadDestinationFactory {
            override suspend fun createDirectory(relativePath: String): Boolean {
                File(root, "files/$relativePath").mkdirs()
                return true
            }

            override suspend fun openFileSink(entry: DownloadFileEntry): OpenedDownloadTarget {
                val sub = if (entry.bucket == DownloadTargetBucket.IMAGES) "images" else "files"
                val target = File(root, "$sub/${entry.relativePath}")
                val sink = FileChannelByteSink.create(target.toPath())
                return OpenedDownloadTarget(
                    sink = sink,
                    descriptor = SavedDownloadItem(
                        displayName = entry.fileName,
                        relativePath = entry.relativePath,
                        sizeBytes = entry.sizeBytes,
                        bucket = entry.bucket,
                        locationUri = target.toURI().toString(),
                        mimeType = if (entry.bucket == DownloadTargetBucket.IMAGES) "image/png" else "application/octet-stream",
                    ),
                )
            }
        }
    }

    private fun singleDownloadPlan(remotePath: String, size: Long): DownloadPlan =
        DownloadPlan.fromServerItems(listOf(RouteTransferInfo(remotePath, size, PathType.FILE)))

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

    private fun createInMemoryAutoAckTransport(
        executor: java.util.concurrent.ExecutorService,
        downloadableFiles: Map<String, ByteArray> = emptyMap(),
    ): TransportConnection {
        val clientOut = PipedOutputStream()
        val serverIn = PipedInputStream(clientOut, 64 * 1024)
        val serverOut = PipedOutputStream()
        val clientIn = PipedInputStream(serverOut, 64 * 1024)

        executor.submit {
            runCatching {
                while (true) {
                    val head = WireFrameCodec.readRequestHead(serverIn)
                    if (head.action == RouteAction.END_CONNECTION) break
                    if (head.action == RouteAction.DOWNLOAD) {
                        val payload = downloadableFiles[head.path]
                        if (payload == null) {
                            WireFrameCodec.writeResponseFrame(
                                output = serverOut,
                                head = RouteResponseHead(code = RouteResponseHead.HTTP_BAD_REQUEST, msg = "missing"),
                            )
                        } else {
                            val slice = payload.copyOfRange(head.start.toInt(), head.end.toInt())
                            WireFrameCodec.writeResponseFrame(
                                output = serverOut,
                                head = RouteResponseHead(
                                    code = RouteResponseHead.HTTP_OK,
                                    msg = "start download",
                                    dataType = RouteDataType.BINARY,
                                    dataLen = slice.size.toLong(),
                                ),
                                body = slice,
                            )
                        }
                        continue
                    }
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
