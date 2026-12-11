package com.doraemon.windsend.protocol.io

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.WritableByteChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * Zero-copy-ready byte source abstraction for file transfers.
 *
 * Defining positional `ByteBuffer` and channel-transfer reads inside `:core:protocol` allows
 * Android's `ContentResolver.openFileDescriptor` (`ParcelFileDescriptor` -> `FileChannel`) to feed
 * multi-worker chunk uploads directly without copying `content://` URIs into app cache or
 * duplicating byte arrays across layers.
 */
interface PositionedByteSource : Closeable {
    val sizeBytes: Long

    /**
     * Whether concurrent out-of-order [readAt] calls are supported. Seekable file channels return
     * `true` (enabling parallel multi-chunk uploads); non-seekable pipe streams return `false` and
     * must be streamed sequentially in a single `[0, sizeBytes)` range.
     */
    val supportsRandomAccess: Boolean
        get() = true

    /**
     * Reads up to `destination.remaining()` bytes starting at [position] without mutating any
     * shared cursor (for random-access sources), returning the number of bytes read or `-1` at EOF.
     */
    @Throws(IOException::class)
    fun readAt(position: Long, destination: ByteBuffer): Int

    /**
     * Transfers [count] bytes starting at [position] directly into [target], using OS-level
     * channel transfer when available.
     */
    @Throws(IOException::class)
    fun transferRangeTo(
        position: Long,
        count: Long,
        target: WritableByteChannel,
        scratchBufferSize: Int = DEFAULT_TRANSFER_BUFFER_BYTES,
    ): Long

    companion object {
        const val DEFAULT_TRANSFER_BUFFER_BYTES: Int = 64 * 1024
    }
}

/**
 * [PositionedByteSource] backed directly by a NIO [FileChannel].
 * Can wrap either a standard JVM file channel or an Android `FileInputStream(pfd.fileDescriptor).channel`.
 */
class FileChannelByteSource(
    private val channel: FileChannel,
    private val owner: Closeable? = null,
) : PositionedByteSource {
    override val sizeBytes: Long
        get() = channel.size()

    override fun readAt(position: Long, destination: ByteBuffer): Int {
        require(position >= 0L) { "Read position must be non-negative, got $position" }
        return channel.read(destination, position)
    }

    override fun transferRangeTo(
        position: Long,
        count: Long,
        target: WritableByteChannel,
        scratchBufferSize: Int,
    ): Long {
        require(position >= 0L) { "Transfer position must be non-negative, got $position" }
        require(count >= 0L) { "Transfer count must be non-negative, got $count" }
        if (count == 0L) return 0L

        var remaining = count
        var cursor = position
        var totalTransferred = 0L

        while (remaining > 0L) {
            val transferred = channel.transferTo(cursor, remaining, target)
            if (transferred > 0L) {
                cursor += transferred
                remaining -= transferred
                totalTransferred += transferred
                continue
            }
            // Fallback to a single reusable buffer when the OS returns 0 (e.g. non-file channels).
            val fallback = copyWithBuffer(cursor, remaining, target, scratchBufferSize)
            if (fallback == 0L) break
            cursor += fallback
            remaining -= fallback
            totalTransferred += fallback
        }
        return totalTransferred
    }

    private fun copyWithBuffer(
        startPosition: Long,
        maxBytes: Long,
        target: WritableByteChannel,
        bufferSize: Int,
    ): Long {
        val buf = ByteBuffer.allocate(minOf(maxBytes, bufferSize.toLong()).toInt())
        var cursor = startPosition
        var remaining = maxBytes
        var total = 0L
        while (remaining > 0L) {
            buf.clear()
            if (remaining < buf.capacity()) {
                buf.limit(remaining.toInt())
            }
            val read = channel.read(buf, cursor)
            if (read <= 0) break
            buf.flip()
            while (buf.hasRemaining()) {
                val written = target.write(buf)
                if (written <= 0) {
                    throw IOException("WritableByteChannel accepted 0 bytes during transfer")
                }
            }
            cursor += read
            remaining -= read
            total += read
        }
        return total
    }

    override fun close() {
        var firstError: Throwable? = null
        try {
            channel.close()
        } catch (err: Throwable) {
            firstError = err
        }
        if (owner != null) {
            try {
                owner.close()
            } catch (err: Throwable) {
                if (firstError == null) firstError = err else firstError.addSuppressed(err)
            }
        }
        if (firstError != null) {
            throw firstError
        }
    }

    companion object {
        fun open(path: Path): FileChannelByteSource {
            return FileChannelByteSource(FileChannel.open(path, StandardOpenOption.READ))
        }
    }
}

/**
 * In-memory [PositionedByteSource] supporting concurrent positional reads without extra copies.
 */
class ByteArrayByteSource(
    private val bytes: ByteArray,
) : PositionedByteSource {
    override val sizeBytes: Long
        get() = bytes.size.toLong()

    override fun readAt(position: Long, destination: ByteBuffer): Int {
        require(position >= 0L) { "Read position must be non-negative, got $position" }
        if (position >= bytes.size.toLong()) return -1
        val count = minOf(destination.remaining().toLong(), bytes.size.toLong() - position).toInt()
        if (count == 0) return 0
        destination.put(bytes, position.toInt(), count)
        return count
    }

    override fun transferRangeTo(
        position: Long,
        count: Long,
        target: WritableByteChannel,
        scratchBufferSize: Int,
    ): Long {
        require(position >= 0L) { "Transfer position must be non-negative, got $position" }
        require(count >= 0L) { "Transfer count must be non-negative, got $count" }
        if (count == 0L || position >= bytes.size.toLong()) return 0L
        val length = minOf(count, bytes.size.toLong() - position).toInt()
        val buf = ByteBuffer.wrap(bytes, position.toInt(), length)
        var total = 0L
        while (buf.hasRemaining()) {
            val written = target.write(buf)
            if (written <= 0) {
                throw IOException("WritableByteChannel accepted 0 bytes during transfer")
            }
            total += written
        }
        return total
    }

    override fun close() = Unit
}

/**
 * Sequential-only [PositionedByteSource] for non-seekable streams (such as Android virtual pipe
 * `content://` URIs whose byte length is known from metadata).
 *
 * Streams straight from [input] without writing a temporary file; callers must check
 * [supportsRandomAccess] and read monotonically from offset `0` in a single chunk.
 */
class SequentialStreamByteSource(
    private val input: InputStream,
    override val sizeBytes: Long,
    private val owner: Closeable? = null,
) : PositionedByteSource {
    init {
        require(sizeBytes >= 0L) { "sizeBytes must be non-negative, got $sizeBytes" }
    }

    private var cursor: Long = 0L

    override val supportsRandomAccess: Boolean = false

    override fun readAt(position: Long, destination: ByteBuffer): Int {
        require(position >= 0L) { "Read position must be non-negative, got $position" }
        check(position == cursor) {
            "SequentialStreamByteSource requires monotonic reads (expected $cursor, got $position)"
        }
        val toRead = destination.remaining()
        if (toRead == 0) return 0
        val read = if (destination.hasArray()) {
            val offset = destination.arrayOffset() + destination.position()
            val n = input.read(destination.array(), offset, toRead)
            if (n > 0) {
                destination.position(destination.position() + n)
            }
            n
        } else {
            val scratch = ByteArray(toRead)
            val n = input.read(scratch, 0, toRead)
            if (n > 0) {
                destination.put(scratch, 0, n)
            }
            n
        }
        if (read > 0) {
            cursor += read
        }
        return read
    }

    override fun transferRangeTo(
        position: Long,
        count: Long,
        target: WritableByteChannel,
        scratchBufferSize: Int,
    ): Long {
        require(position >= 0L) { "Transfer position must be non-negative, got $position" }
        require(count >= 0L) { "Transfer count must be non-negative, got $count" }
        if (count == 0L) return 0L
        val buf = ByteBuffer.allocate(minOf(count, scratchBufferSize.toLong()).toInt())
        var current = position
        var remaining = count
        var total = 0L
        while (remaining > 0L) {
            buf.clear()
            if (remaining < buf.capacity()) {
                buf.limit(remaining.toInt())
            }
            val read = readAt(current, buf)
            if (read <= 0) break
            buf.flip()
            while (buf.hasRemaining()) {
                val written = target.write(buf)
                if (written <= 0) {
                    throw IOException("WritableByteChannel accepted 0 bytes during transfer")
                }
            }
            current += read
            remaining -= read
            total += read
        }
        return total
    }

    override fun close() {
        var firstError: Throwable? = null
        try {
            input.close()
        } catch (err: Throwable) {
            firstError = err
        }
        if (owner != null) {
            try {
                owner.close()
            } catch (err: Throwable) {
                if (firstError == null) firstError = err else firstError.addSuppressed(err)
            }
        }
        if (firstError != null) {
            throw firstError
        }
    }
}
