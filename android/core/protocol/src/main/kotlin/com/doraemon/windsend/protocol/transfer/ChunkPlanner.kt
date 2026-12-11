package com.doraemon.windsend.protocol.transfer

import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong

data class ChunkRange(
    val start: Long,
    val end: Long,
) {
    init {
        require(start >= 0L) { "Chunk start must be non-negative, got $start" }
        require(end >= start) { "Chunk end ($end) must be >= start ($start)" }
    }

    val length: Long get() = end - start
}

/**
 * Splits a file into contiguous, non-overlapping `[start, end)` byte ranges matching `windSend-rs`
 * completeness checks (`verify_file_completeness` in `windSend-rs/src/file.rs`).
 */
object ChunkPlanner {
    // 10 MiB minimum upload chunk threshold matches Flutter WindSend so small/medium files never
    // waste parallel handshakes while large videos saturate LAN Wi-Fi across workers.
    const val MIN_MULTIPART_BYTES: Long = 10L * 1024L * 1024L

    // 4 MiB minimum download chunk threshold allows medium-to-large files (8+ MiB) to fan out
    // across pooled connections while keeping small files on a single warm TLS session.
    const val MIN_DOWNLOAD_MULTIPART_BYTES: Long = 4L * 1024L * 1024L

    // 128 KiB per-worker reusable buffer caps 10 workers at 1.25 MiB total heap (vs 200 MiB in
    // Flutter) while keeping TLS writes large enough for high throughput and instant cancellation.
    const val STREAM_BUFFER_BYTES: Int = 128 * 1024

    fun plan(
        fileSize: Long,
        supportsRandomAccess: Boolean,
        maxConcurrency: Int,
        minPartBytes: Long = MIN_MULTIPART_BYTES,
    ): List<ChunkRange> {
        require(fileSize >= 0L) { "fileSize must be non-negative, got $fileSize" }
        require(maxConcurrency > 0) { "maxConcurrency must be > 0, got $maxConcurrency" }
        require(minPartBytes > 0L) { "minPartBytes must be > 0, got $minPartBytes" }

        if (fileSize == 0L) {
            return listOf(ChunkRange(0L, 0L))
        }
        if (!supportsRandomAccess || maxConcurrency == 1 || fileSize < minPartBytes * 2L) {
            return listOf(ChunkRange(0L, fileSize))
        }

        val maxChunksBySize = (fileSize / minPartBytes).coerceAtLeast(1L).toInt()
        val chunkCount = minOf(maxConcurrency, maxChunksBySize)
        if (chunkCount <= 1) {
            return listOf(ChunkRange(0L, fileSize))
        }

        val baseSize = fileSize / chunkCount
        val ranges = ArrayList<ChunkRange>(chunkCount)
        var cursor = 0L
        for (index in 0 until chunkCount) {
            val end = if (index == chunkCount - 1) fileSize else cursor + baseSize
            ranges.add(ChunkRange(start = cursor, end = end))
            cursor = end
        }
        return ranges
    }
}

/**
 * Throttles UI progress updates and computes smoothed rolling throughput so high-speed LAN uploads
 * do not flood Compose recompositions with thousands of callbacks per second.
 */
class ProgressThrottler(
    private val minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
    private val speedWindowMs: Long = DEFAULT_SPEED_WINDOW_MS,
) {
    private val lock = Any()
    private val samples = ArrayDeque<ByteSample>()
    private var lastEmitNanos: Long = 0L
    private var hasEmitted: Boolean = false

    fun recordAndMaybeEmit(
        nowNanos: Long,
        transferredBytes: Long,
        totalBytes: Long,
        completedFiles: Int,
        totalFiles: Int,
        currentFileName: String,
        activeConnections: Int,
        force: Boolean = false,
    ): TransferProgressSnapshot? {
        synchronized(lock) {
            if (samples.isEmpty()) {
                samples.addLast(ByteSample(nowNanos, transferredBytes))
            } else if (samples.last().bytes != transferredBytes || force) {
                samples.addLast(ByteSample(nowNanos, transferredBytes))
            }

            val windowNanos = TimeUnit.MILLISECONDS.toNanos(speedWindowMs)
            while (samples.size > 2 && nowNanos - samples.first().nanos > windowNanos) {
                samples.removeFirst()
            }

            val elapsedSinceLastMs = if (!hasEmitted) {
                Long.MAX_VALUE
            } else {
                TimeUnit.NANOSECONDS.toMillis((nowNanos - lastEmitNanos).coerceAtLeast(0L))
            }
            if (!force && hasEmitted && elapsedSinceLastMs < minIntervalMs) {
                return null
            }

            hasEmitted = true
            lastEmitNanos = nowNanos
            val speedBps = computeBytesPerSecondLocked(nowNanos, transferredBytes)
            return TransferProgressSnapshot(
                transferredBytes = transferredBytes,
                totalBytes = totalBytes,
                completedFiles = completedFiles,
                totalFiles = totalFiles,
                currentFileName = currentFileName,
                bytesPerSecond = speedBps,
                activeConnections = activeConnections,
            )
        }
    }

    private fun computeBytesPerSecondLocked(nowNanos: Long, currentBytes: Long): Long {
        val anchor = samples.firstOrNull() ?: return 0L
        val dtNanos = nowNanos - anchor.nanos
        val deltaBytes = (currentBytes - anchor.bytes).coerceAtLeast(0L)
        if (dtNanos <= 0L || deltaBytes == 0L) return 0L
        val seconds = dtNanos.toDouble() / NANOS_PER_SECOND
        if (seconds < MIN_SPEED_WINDOW_SECONDS) return 0L
        return (deltaBytes.toDouble() / seconds).roundToLong().coerceAtLeast(0L)
    }

    private data class ByteSample(val nanos: Long, val bytes: Long)

    companion object {
        const val DEFAULT_MIN_INTERVAL_MS: Long = 100L
        const val DEFAULT_SPEED_WINDOW_MS: Long = 1_500L
        private const val NANOS_PER_SECOND: Double = 1_000_000_000.0
        private const val MIN_SPEED_WINDOW_SECONDS: Double = 0.02
    }
}
