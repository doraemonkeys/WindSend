package com.doraemon.windsend.protocol.io

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.channels.WritableByteChannel
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

class StreamLengthException(
    val reason: Reason,
    val declaredBytes: Long,
    val failureOffset: Long,
    cause: Throwable? = null,
) : IOException(
    when (reason) {
        Reason.EARLY_EOF -> "Stream ended after $failureOffset of $declaredBytes declared bytes"
        Reason.EXTRA_DATA -> "Stream contains more than $declaredBytes declared bytes"
        Reason.EOF_TIMEOUT -> "Timed out confirming EOF after $declaredBytes declared bytes"
    },
    cause,
) {
    enum class Reason { EARLY_EOF, EXTRA_DATA, EOF_TIMEOUT }
}

/**
 * A provider's length is a claim. Once the peer receives that many bytes it can commit the file,
 * so the final read must prove EOF before returning its buffer to any writer.
 */
class SequentialStreamByteSource(
    private val input: InputStream,
    override val sizeBytes: Long,
    private val owner: Closeable? = null,
    private val eofTimeoutMs: Long = DEFAULT_EOF_TIMEOUT_MS,
) : PositionedByteSource {
    init {
        require(sizeBytes >= 0L) { "sizeBytes must be non-negative, got $sizeBytes" }
        require(eofTimeoutMs > 0L) { "eofTimeoutMs must be positive, got $eofTimeoutMs" }
    }

    override val supportsRandomAccess: Boolean = false
    private var cursor = 0L
    private val closed = AtomicBoolean()
    private val eofProbe = FutureTask { input.read() }

    override fun readAt(position: Long, destination: ByteBuffer): Int {
        check(position == cursor) {
            "SequentialStreamByteSource requires monotonic reads (expected $cursor, got $position)"
        }
        if (!destination.hasRemaining()) return 0
        if (cursor == sizeBytes) {
            verifyEnd()
            return -1
        }

        val count = minOf(destination.remaining().toLong(), sizeBytes - cursor).toInt()
        val arrayBacked = destination.hasArray()
        val bytes = if (arrayBacked) destination.array() else ByteArray(count)
        val offset = if (arrayBacked) destination.arrayOffset() + destination.position() else 0
        val read = input.read(bytes, offset, count)
        if (read < 0) {
            throw StreamLengthException(StreamLengthException.Reason.EARLY_EOF, sizeBytes, cursor)
        }
        if (read == 0) throw IOException("Stream made no progress at offset $cursor")
        cursor += read
        if (cursor == sizeBytes) verifyEnd()

        if (arrayBacked) {
            destination.position(destination.position() + read)
        } else {
            destination.put(bytes, 0, read)
        }
        return read
    }

    private fun verifyEnd() {
        // A provider may keep its pipe open indefinitely. Only the one-byte probe runs separately,
        // so a late read cannot touch a recycled transfer buffer or write to an abandoned session.
        if (!eofProbe.isDone) probeExecutor.execute(eofProbe)
        val next = try {
            eofProbe.get(eofTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (err: TimeoutException) {
            eofProbe.cancel(true)
            throw StreamLengthException(StreamLengthException.Reason.EOF_TIMEOUT, sizeBytes, cursor, err)
        } catch (err: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Interrupted while confirming stream length").apply { initCause(err) }
        } catch (err: ExecutionException) {
            val cause = err.cause
            if (cause is Error) throw cause
            if (cause is IOException) throw cause
            throw IOException("Failed to confirm stream length", cause)
        }
        if (next != -1) {
            throw StreamLengthException(StreamLengthException.Reason.EXTRA_DATA, sizeBytes, cursor)
        }
    }

    override fun transferRangeTo(
        position: Long,
        count: Long,
        target: WritableByteChannel,
        scratchBufferSize: Int,
    ): Long {
        require(position >= 0L && count >= 0L)
        require(scratchBufferSize > 0)
        if (count == 0L) {
            if (sizeBytes == 0L) verifyEnd()
            return 0L
        }
        val buffer = ByteBuffer.allocate(minOf(count, scratchBufferSize.toLong()).toInt())
        var transferred = 0L
        while (transferred < count) {
            buffer.clear()
            buffer.limit(minOf(buffer.capacity().toLong(), count - transferred).toInt())
            val read = readAt(position + transferred, buffer)
            if (read < 0) break
            buffer.flip()
            while (buffer.hasRemaining()) {
                if (target.write(buffer) <= 0) throw IOException("WritableByteChannel accepted 0 bytes during transfer")
            }
            transferred += read
        }
        return transferred
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        eofProbe.cancel(true)
        owner.use { input.close() }
    }

    private companion object {
        // Bound only the wait for a writer to close after its last byte, independent of file size.
        const val DEFAULT_EOF_TIMEOUT_MS = 5_000L
        const val MAX_CONCURRENT_PROBES = 32

        // Upload workers may already occupy Dispatchers.IO while waiting for a provider.
        val probeExecutor = Dispatchers.IO.limitedParallelism(MAX_CONCURRENT_PROBES).asExecutor()
    }
}
