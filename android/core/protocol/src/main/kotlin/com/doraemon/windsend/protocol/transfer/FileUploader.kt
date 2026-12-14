package com.doraemon.windsend.protocol.transfer

import com.doraemon.windsend.diagnostics.DiagnosticClock
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.SystemDiagnosticClock
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.client.ClientTimeouts
import com.doraemon.windsend.protocol.io.PositionedByteSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.IOException
import java.security.SecureRandom
import java.util.Collections
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToLong

/**
 * Multi-worker zero-copy streaming file uploader aligned with `windSend-rs/src/route/paste.rs`.
 *
 * Key design properties:
 * - Sends `uploadInfo` first on a single pooled session, which naturally probes direct vs relay
 *   mode and warms connection #1 before chunk workers fan out.
 * - Opens file descriptors lazily and caps live workers + buffers strictly to [maxConcurrency],
 *   preventing Android FD exhaustion (`EMFILE`) and multi-hundred-megabyte JVM heap spikes.
 * - Shares a single seekable [PositionedByteSource] across parallel chunks of a large file via
 *   thread-safe positional reads (`FileChannel.read(buf, pos)`), closing it immediately when its
 *   last chunk finishes or on cancellation.
 */
class FileUploader(
    private val diagnostics: DiagnosticRecorder,
    private val clock: DiagnosticClock = SystemDiagnosticClock,
    private val idGenerator: () -> Long = ::nextNonZeroUnsigned32,
    private val minPartBytes: Long = ChunkPlanner.MIN_MULTIPART_BYTES,
    private val streamBufferBytes: Int = ChunkPlanner.STREAM_BUFFER_BYTES,
) {
    init {
        require(minPartBytes > 0L) { "minPartBytes must be > 0, got $minPartBytes" }
        require(streamBufferBytes > 0) { "streamBufferBytes must be > 0, got $streamBufferBytes" }
    }

    suspend fun upload(
        plan: UploadPlan,
        deviceId: String,
        connector: SessionConnector,
        maxConcurrency: Int,
        connectionPreference: ConnectionPreference = ConnectionPreference.AUTO,
        maxRelayConnections: Int = SessionPool.DEFAULT_MAX_RELAY_CONNECTIONS,
        timeouts: ClientTimeouts = ClientTimeouts(),
        onOperationAccepted: (ConnectionMode) -> Unit = {},
        onProgress: (TransferProgressSnapshot) -> Unit = {},
    ): UploadResult {
        require(!plan.isEmpty) { "UploadPlan must contain at least one file or empty directory" }
        val effectiveConcurrency = maxConcurrency.coerceAtLeast(1)
        val opId = idGenerator()
        val startNanos = clock.monotonicNanos()

        val trace = diagnostics.startOperation(
            stage = DiagnosticStage.TRANSFER,
            event = "transfer.upload.start",
            opId = currentDiagnosticOpId(),
            deviceId = deviceId,
            fields = mapOf(
                "protocolOpId" to opId.toString(),
                "fileCount" to plan.totalFiles.toString(),
                "emptyDirCount" to plan.emptyDirs.size.toString(),
                "totalBytes" to plan.totalBytes.toString(),
                "concurrency" to effectiveConcurrency.toString(),
                "zeroCopy" to (plan.spoolFallbackFileCount == 0).toString(),
                "zeroCopyFiles" to plan.zeroCopyFileCount.toString(),
                "spoolFallbackFiles" to plan.spoolFallbackFileCount.toString(),
            ),
        )

        val bufferPool = BoundedBufferPool(
            maxBuffers = effectiveConcurrency,
            bufferSize = streamBufferBytes,
        )
        val transferredBytes = AtomicLong(0L)
        val effectiveTotalBytes = AtomicLong(plan.totalBytes)
        val completedFiles = AtomicInteger(0)
        val activeUploads = AtomicInteger(0)
        val throttler = ProgressThrottler()
        val openSources = Collections.synchronizedSet(mutableSetOf<Closeable>())

        fun emitProgress(currentFileName: String, force: Boolean = false) {
            val snapshot = throttler.recordAndMaybeEmit(
                nowNanos = clock.monotonicNanos(),
                transferredBytes = transferredBytes.get(),
                totalBytes = effectiveTotalBytes.get(),
                completedFiles = completedFiles.get(),
                totalFiles = plan.totalFiles,
                currentFileName = currentFileName,
                activeConnections = activeUploads.get().coerceAtLeast(1),
                force = force,
            )
            if (snapshot != null) {
                onProgress(snapshot)
            }
        }

        return withContext(DiagnosticOperationContext(trace.opId)) {
            val pool = SessionPool(
                scope = this,
                connector = connector,
                maxDirectConnections = effectiveConcurrency,
                maxRelayConnections = maxRelayConnections,
                relayEndTimeoutMs = timeouts.probeMs,
                trace = trace,
            )
            try {
                val opInfo = plan.toOperationInfo()
                val probeMode = sendOperationInfoWithPool(
                    pool = pool,
                    preference = connectionPreference,
                    opId = opId,
                    opInfo = opInfo,
                    readTimeoutMs = timeouts.readMs,
                )
                onOperationAccepted(probeMode)
                trace.milestone(
                    event = "transfer.upload.info_accepted",
                    level = DiagnosticLevel.DEBUG,
                    fields = mapOf("connectionMode" to probeMode.wireTag),
                )

                if (plan.files.isEmpty()) {
                    emitProgress(currentFileName = plan.emptyDirs.firstOrNull().orEmpty(), force = true)
                } else {
                    val workerPermits = Semaphore(effectiveConcurrency)
                    val usedFileIds = HashSet<Long>(plan.files.size * 2)
                    emitProgress(currentFileName = plan.files.first().displayName, force = true)

                    coroutineScope {
                        for (entry in plan.files) {
                            ensureActive()
                            val fileId = nextUniqueId(usedFileIds)
                            val maySplit = effectiveConcurrency > 1 &&
                                entry.readMode != UploadReadMode.SEQUENTIAL_STREAM &&
                                entry.sizeBytes >= minPartBytes * 2L

                            if (!maySplit) {
                                workerPermits.acquire()
                                launch {
                                    try {
                                        uploadSingleChunkFile(
                                            entry = entry,
                                            opId = opId,
                                            fileId = fileId,
                                            pool = pool,
                                            preference = connectionPreference,
                                            bufferPool = bufferPool,
                                            readTimeoutMs = timeouts.transferReadMs,
                                            openSources = openSources,
                                            activeUploads = activeUploads,
                                            effectiveTotalBytes = effectiveTotalBytes,
                                            onBytesDelta = { delta ->
                                                transferredBytes.addAndGet(delta.toLong())
                                                emitProgress(entry.displayName)
                                            },
                                        )
                                        completedFiles.incrementAndGet()
                                        emitProgress(entry.displayName, force = true)
                                    } finally {
                                        workerPermits.release()
                                    }
                                }
                            } else {
                                // Hold the first permit before opening the source so FD count stays
                                // strictly bounded by effectiveConcurrency even for large file lists.
                                workerPermits.acquire()
                                val openedSource = try {
                                    openSourceForUpload(entry, effectiveTotalBytes)
                                } catch (err: Throwable) {
                                    workerPermits.release()
                                    throw err
                                }
                                val source = openedSource.source
                                val actualFileSize = openedSource.actualSize
                                openSources.add(source)
                                val chunks = ChunkPlanner.plan(
                                    fileSize = actualFileSize,
                                    supportsRandomAccess = source.supportsRandomAccess,
                                    maxConcurrency = effectiveConcurrency,
                                    minPartBytes = minPartBytes,
                                )
                                val remainingChunks = AtomicInteger(chunks.size)
                                val sourceClosed = AtomicBoolean(false)

                                fun closeSharedSourceOnce() {
                                    if (sourceClosed.compareAndSet(false, true)) {
                                        openSources.remove(source)
                                        runCatching { source.close() }
                                    }
                                }

                                var firstPermitConsumed = false
                                try {
                                    chunks.forEachIndexed { index, chunk ->
                                        if (index > 0) {
                                            workerPermits.acquire()
                                        } else {
                                            firstPermitConsumed = true
                                        }
                                        launch {
                                            try {
                                                uploadRangeWithPool(
                                                    entry = entry,
                                                    actualFileSize = actualFileSize,
                                                    opId = opId,
                                                    fileId = fileId,
                                                    chunk = chunk,
                                                    source = source,
                                                    pool = pool,
                                                    preference = connectionPreference,
                                                    bufferPool = bufferPool,
                                                    readTimeoutMs = timeouts.transferReadMs,
                                                    activeUploads = activeUploads,
                                                    onBytesDelta = { delta ->
                                                        transferredBytes.addAndGet(delta.toLong())
                                                        emitProgress(entry.displayName)
                                                    },
                                                )
                                                if (remainingChunks.decrementAndGet() == 0) {
                                                    closeSharedSourceOnce()
                                                    completedFiles.incrementAndGet()
                                                    emitProgress(entry.displayName, force = true)
                                                }
                                            } finally {
                                                workerPermits.release()
                                            }
                                        }
                                    }
                                } catch (err: Throwable) {
                                    if (!firstPermitConsumed) {
                                        workerPermits.release()
                                    }
                                    // Leave shared source in openSources so the outer NonCancellable
                                    // finally closes it only after coroutineScope joins all sibling workers.
                                    throw err
                                }
                            }
                        }
                    }
                }

                val poolStats = pool.stats()
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(
                    (clock.monotonicNanos() - startNanos).coerceAtLeast(0L),
                )
                val finalTotalBytes = effectiveTotalBytes.get()
                val avgBytesPerSec = computeAverageBytesPerSecond(finalTotalBytes, elapsedMs)
                val result = UploadResult(
                    opId = opId,
                    fileCount = plan.totalFiles,
                    emptyDirCount = plan.emptyDirs.size,
                    totalBytes = finalTotalBytes,
                    elapsedMs = elapsedMs,
                    averageBytesPerSecond = avgBytesPerSec,
                    peakConnections = poolStats.peakConnections,
                    reusedSessions = poolStats.reusedCount,
                    connectionMode = poolStats.mode ?: probeMode,
                    allZeroCopy = plan.spoolFallbackFileCount == 0,
                )

                trace.complete(
                    event = "transfer.upload.complete",
                    fields = mapOf(
                        "protocolOpId" to opId.toString(),
                        "fileCount" to result.fileCount.toString(),
                        "emptyDirCount" to result.emptyDirCount.toString(),
                        "totalBytes" to result.totalBytes.toString(),
                        "zeroCopy" to result.allZeroCopy.toString(),
                        "peakConnections" to result.peakConnections.toString(),
                        "reusedSessions" to result.reusedSessions.toString(),
                        "connectionMode" to result.connectionMode.wireTag,
                        "throughputMbps" to formatMbps(avgBytesPerSec),
                    ),
                )
                result
            } catch (err: CancellationException) {
                trace.fail(
                    errorKind = DiagnosticErrorKind.CANCELLED,
                    event = "transfer.upload.cancelled",
                    fields = mapOf(
                        "protocolOpId" to opId.toString(),
                        "transferredBytes" to transferredBytes.get().toString(),
                        "totalBytes" to effectiveTotalBytes.get().toString(),
                    ),
                )
                throw err
            } catch (err: Throwable) {
                val errorKind = (err as? ProtocolException)?.errorKind ?: DiagnosticErrorKind.UNKNOWN
                trace.fail(
                    errorKind = errorKind,
                    event = "transfer.upload.failed",
                    throwable = err,
                    fields = buildMap {
                        put("protocolOpId", opId.toString())
                        put("transferredBytes", transferredBytes.get().toString())
                        put("totalBytes", effectiveTotalBytes.get().toString())
                        if (err is ProtocolException.UploadLength) {
                            put("fileId", err.fileId.toString())
                            put("lengthFailure", err.failure.reason.name)
                            put("declaredBytes", err.failure.declaredBytes.toString())
                            put("failureOffset", err.failure.failureOffset.toString())
                        }
                    },
                )
                throw err
            } finally {
                withContext(NonCancellable) {
                    val leakedSources = synchronized(openSources) {
                        openSources.toList().also { openSources.clear() }
                    }
                    for (source in leakedSources) {
                        runCatching { source.close() }
                    }
                    pool.close()
                }
            }
        }
    }

    private suspend fun sendOperationInfoWithPool(
        pool: SessionPool,
        preference: ConnectionPreference,
        opId: Long,
        opInfo: com.doraemon.windsend.protocol.UploadOperationInfo,
        readTimeoutMs: Int,
    ): ConnectionMode {
        val opened = pool.acquire(preference)
        var healthy = false
        return try {
            opened.session.sendUploadOperationInfo(
                opId = opId,
                info = opInfo,
                readTimeoutMs = readTimeoutMs,
            )
            healthy = true
            opened.mode
        } finally {
            if (healthy) {
                pool.release(opened)
            } else {
                pool.discard(opened)
            }
        }
    }

    private suspend fun uploadSingleChunkFile(
        entry: UploadSourceEntry,
        opId: Long,
        fileId: Long,
        pool: SessionPool,
        preference: ConnectionPreference,
        bufferPool: BoundedBufferPool,
        readTimeoutMs: Int,
        openSources: MutableSet<Closeable>,
        activeUploads: AtomicInteger,
        effectiveTotalBytes: AtomicLong,
        onBytesDelta: (Int) -> Unit,
    ) {
        val openedSource = openSourceForUpload(entry, effectiveTotalBytes)
        val source = openedSource.source
        openSources.add(source)
        try {
            uploadRangeWithPool(
                entry = entry,
                actualFileSize = openedSource.actualSize,
                opId = opId,
                fileId = fileId,
                chunk = ChunkRange(0L, openedSource.actualSize),
                source = source,
                pool = pool,
                preference = preference,
                bufferPool = bufferPool,
                readTimeoutMs = readTimeoutMs,
                activeUploads = activeUploads,
                onBytesDelta = onBytesDelta,
            )
        } finally {
            openSources.remove(source)
            runCatching { source.close() }
        }
    }

    private suspend fun uploadRangeWithPool(
        entry: UploadSourceEntry,
        actualFileSize: Long,
        opId: Long,
        fileId: Long,
        chunk: ChunkRange,
        source: PositionedByteSource,
        pool: SessionPool,
        preference: ConnectionPreference,
        bufferPool: BoundedBufferPool,
        readTimeoutMs: Int,
        activeUploads: AtomicInteger,
        onBytesDelta: (Int) -> Unit,
    ) {
        val opened = pool.acquire(preference)
        val buffer = bufferPool.borrow()
        var healthy = false
        activeUploads.incrementAndGet()
        try {
            opened.session.uploadFilePart(
                opId = opId,
                fileId = fileId,
                relativePath = entry.relativePath,
                fileSize = actualFileSize,
                start = chunk.start,
                end = chunk.end,
                source = source,
                buffer = buffer,
                readTimeoutMs = readTimeoutMs,
                onBytesWritten = onBytesDelta,
            )
            healthy = true
        } finally {
            activeUploads.decrementAndGet()
            bufferPool.recycle(buffer)
            if (healthy) {
                pool.release(opened)
            } else {
                pool.discard(opened)
            }
        }
    }

    private suspend fun openSourceForUpload(
        entry: UploadSourceEntry,
        effectiveTotalBytes: AtomicLong,
    ): OpenedUploadSource {
        val source = try {
            entry.openSource()
        } catch (err: ProtocolException) {
            throw err
        } catch (err: IOException) {
            throw ProtocolException.IoSource(
                "Unable to open '${entry.displayName}': ${err.message ?: err::class.java.simpleName}",
                err,
            )
        } catch (err: SecurityException) {
            throw ProtocolException.StoragePermission(
                "Read permission denied for '${entry.displayName}'",
                err,
            )
        }
        val actualSize = try {
            source.sizeBytes
        } catch (err: Throwable) {
            runCatching { source.close() }
            throw ProtocolException.IoSource("Unable to read size of '${entry.displayName}'", err)
        }
        if (actualSize < 0L) {
            runCatching { source.close() }
            throw ProtocolException.IoSource(
                "Source '${entry.displayName}' reported negative size ($actualSize)",
            )
        }
        if (actualSize != entry.sizeBytes) {
            // Adapt lazily to the live FileChannel size instead of aborting the batch when SAF
            // folders report stale COLUMN_SIZE metadata; desktop windSend-rs validates each file's
            // completeness strictly against that file's wire head.fileSize.
            val delta = actualSize - entry.sizeBytes
            effectiveTotalBytes.updateAndGet { (it + delta).coerceAtLeast(0L) }
            diagnostics.record(
                level = DiagnosticLevel.DEBUG,
                stage = DiagnosticStage.TRANSFER,
                event = "transfer.upload.source_size_adjusted",
                opId = currentDiagnosticOpId(),
                fields = mapOf(
                    "fileName" to entry.displayName,
                    "plannedBytes" to entry.sizeBytes.toString(),
                    "actualBytes" to actualSize.toString(),
                ),
            )
        }
        return OpenedUploadSource(source = source, actualSize = actualSize)
    }

    private data class OpenedUploadSource(
        val source: PositionedByteSource,
        val actualSize: Long,
    )

    private fun nextUniqueId(used: MutableSet<Long>): Long {
        while (true) {
            val candidate = idGenerator()
            if (used.add(candidate)) return candidate
        }
    }

    private fun computeAverageBytesPerSecond(totalBytes: Long, elapsedMs: Long): Long {
        if (totalBytes <= 0L) return 0L
        val safeElapsedMs = elapsedMs.coerceAtLeast(1L)
        return ((totalBytes.toDouble() * 1_000.0) / safeElapsedMs.toDouble()).roundToLong()
    }

    private fun formatMbps(bytesPerSecond: Long): String {
        val mbps = (bytesPerSecond.toDouble() * 8.0) / 1_000_000.0
        return String.format(Locale.US, "%.2f", mbps)
    }

    private class BoundedBufferPool(
        private val maxBuffers: Int,
        private val bufferSize: Int,
    ) {
        private val lock = Any()
        private val available = ArrayDeque<ByteArray>(maxBuffers)

        fun borrow(): ByteArray {
            synchronized(lock) {
                if (available.isNotEmpty()) return available.removeLast()
            }
            return ByteArray(bufferSize)
        }

        fun recycle(buffer: ByteArray) {
            synchronized(lock) {
                if (available.size < maxBuffers) {
                    available.addLast(buffer)
                }
            }
        }
    }

    companion object {
        private val random: SecureRandom by lazy { SecureRandom() }

        fun nextNonZeroUnsigned32(): Long {
            val unsigned = random.nextInt().toUInt().toLong()
            return if (unsigned == 0L) 1L else unsigned
        }
    }
}
