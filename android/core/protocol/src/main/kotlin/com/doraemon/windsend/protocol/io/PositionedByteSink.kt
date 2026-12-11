package com.doraemon.windsend.protocol.io

import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-copy-ready byte destination abstraction for streaming file downloads.
 *
 * Mirrors [PositionedByteSource] inside `:core:protocol` so Android's `MediaStore` / SAF
 * `ParcelFileDescriptor` (`FileChannel`) can receive parallel out-of-order range writes directly
 * without staging through temporary files or buffering multi-megabyte chunks in JVM heap.
 *
 * Lifecycle contract:
 * - Call [commit] once after all bytes are written, then [close].
 * - Call [abort] on cancellation or any I/O failure to delete incomplete files / pending rows.
 */
interface PositionedByteSink : Closeable {
    /**
     * Whether concurrent out-of-order [writeAt] calls are supported. Seekable file channels return
     * `true` (enabling parallel multi-chunk downloads); non-seekable streams return `false` and
     * must be written monotonically from offset `0` in a single chunk.
     */
    val supportsRandomAccess: Boolean
        get() = true

    /**
     * Writes up to `source.remaining()` bytes starting at [position] without mutating any shared
     * cursor (for random-access sinks), returning the number of bytes written.
     */
    @Throws(IOException::class)
    fun writeAt(position: Long, source: ByteBuffer): Int

    /**
     * Finalizes the destination after every byte has been written (e.g., flushes metadata or
     * clears Android `MediaStore.IS_PENDING`).
     */
    @Throws(IOException::class)
    fun commit()

    /**
     * Releases resources and removes any partially written artifact after failure or cancellation.
     * Implementations must be idempotent and safe to call even if already closed.
     */
    fun abort()
}

private enum class SinkLifecycle {
    OPEN,
    COMMITTED,
    ABORTED,
}

/**
 * [PositionedByteSink] backed directly by a NIO [FileChannel].
 *
 * Positional `channel.write(source, position)` maps to OS `pwrite`, making concurrent writes to
 * disjoint `[start, end)` chunk ranges thread-safe without external locking.
 */
class FileChannelByteSink(
    private val channel: FileChannel,
    private val owner: Closeable? = null,
    private val onCommit: () -> Unit = {},
    private val onAbort: () -> Unit = {},
) : PositionedByteSink {
    private val closed = AtomicBoolean(false)
    private val lifecycleLock = Any()
    private var lifecycle: SinkLifecycle = SinkLifecycle.OPEN

    override val supportsRandomAccess: Boolean = true

    override fun writeAt(position: Long, source: ByteBuffer): Int {
        require(position >= 0L) { "Write position must be non-negative, got $position" }
        return channel.write(source, position)
    }

    override fun commit() {
        synchronized(lifecycleLock) {
            when (lifecycle) {
                SinkLifecycle.COMMITTED -> return
                SinkLifecycle.ABORTED -> throw IOException("Cannot commit an aborted sink")
                SinkLifecycle.OPEN -> Unit
            }
            try {
                closeChannels()
                onCommit()
                lifecycle = SinkLifecycle.COMMITTED
            } catch (err: Throwable) {
                // Mark ABORTED and run onAbort immediately so failed close/IS_PENDING updates never
                // leave corrupt files or pending MediaStore rows behind even if caller skips abort().
                lifecycle = SinkLifecycle.ABORTED
                runCatching { closeChannels() }
                runCatching { onAbort() }
                throw err
            }
        }
    }

    override fun abort() {
        synchronized(lifecycleLock) {
            if (lifecycle != SinkLifecycle.OPEN) return
            lifecycle = SinkLifecycle.ABORTED
            runCatching { closeChannels() }
            runCatching { onAbort() }
        }
    }

    override fun close() {
        closeChannels()
    }

    private fun closeChannels() {
        if (!closed.compareAndSet(false, true)) return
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
        fun create(
            path: Path,
            onCommit: () -> Unit = {},
            onAbort: () -> Unit = { runCatching { Files.deleteIfExists(path) } },
        ): FileChannelByteSink {
            path.parent?.let { Files.createDirectories(it) }
            val channel = FileChannel.open(
                path,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
            )
            return FileChannelByteSink(
                channel = channel,
                onCommit = onCommit,
                onAbort = onAbort,
            )
        }
    }
}

/**
 * Sequential-only [PositionedByteSink] for non-seekable streams (such as third-party Android SAF
 * providers that do not expose a seekable `"rw"` file descriptor).
 */
class SequentialStreamByteSink(
    private val output: OutputStream,
    private val owner: Closeable? = null,
    private val onCommit: () -> Unit = {},
    private val onAbort: () -> Unit = {},
) : PositionedByteSink {
    private var cursor: Long = 0L
    private val closed = AtomicBoolean(false)
    private val lifecycleLock = Any()
    private var lifecycle: SinkLifecycle = SinkLifecycle.OPEN

    override val supportsRandomAccess: Boolean = false

    override fun writeAt(position: Long, source: ByteBuffer): Int {
        require(position >= 0L) { "Write position must be non-negative, got $position" }
        check(position == cursor) {
            "SequentialStreamByteSink requires monotonic writes (expected $cursor, got $position)"
        }
        val toWrite = source.remaining()
        if (toWrite == 0) return 0
        if (source.hasArray()) {
            val offset = source.arrayOffset() + source.position()
            output.write(source.array(), offset, toWrite)
            source.position(source.position() + toWrite)
        } else {
            val scratch = ByteArray(toWrite)
            source.get(scratch)
            output.write(scratch)
        }
        cursor += toWrite
        return toWrite
    }

    override fun commit() {
        synchronized(lifecycleLock) {
            when (lifecycle) {
                SinkLifecycle.COMMITTED -> return
                SinkLifecycle.ABORTED -> throw IOException("Cannot commit an aborted sink")
                SinkLifecycle.OPEN -> Unit
            }
            try {
                output.flush()
                closeStreams()
                onCommit()
                lifecycle = SinkLifecycle.COMMITTED
            } catch (err: Throwable) {
                lifecycle = SinkLifecycle.ABORTED
                runCatching { closeStreams() }
                runCatching { onAbort() }
                throw err
            }
        }
    }

    override fun abort() {
        synchronized(lifecycleLock) {
            if (lifecycle != SinkLifecycle.OPEN) return
            lifecycle = SinkLifecycle.ABORTED
            runCatching { closeStreams() }
            runCatching { onAbort() }
        }
    }

    override fun close() {
        closeStreams()
    }

    private fun closeStreams() {
        if (!closed.compareAndSet(false, true)) return
        var firstError: Throwable? = null
        try {
            output.close()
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

/**
 * In-memory [PositionedByteSink] supporting concurrent positional writes for unit tests.
 */
class ByteArrayByteSink(
    sizeBytes: Int,
) : PositionedByteSink {
    init {
        require(sizeBytes >= 0) { "sizeBytes must be non-negative, got $sizeBytes" }
    }

    private val bytes = ByteArray(sizeBytes)
    private val committedFlag = AtomicBoolean(false)
    private val abortedFlag = AtomicBoolean(false)

    val isCommitted: Boolean get() = committedFlag.get()
    val isAborted: Boolean get() = abortedFlag.get()

    fun toByteArray(): ByteArray = bytes.copyOf()

    override fun writeAt(position: Long, source: ByteBuffer): Int {
        require(position >= 0L) { "Write position must be non-negative, got $position" }
        val remaining = source.remaining()
        if (remaining == 0) return 0
        if (position + remaining > bytes.size.toLong()) {
            throw IOException("Write range [$position, ${position + remaining}) exceeds capacity ${bytes.size}")
        }
        source.get(bytes, position.toInt(), remaining)
        return remaining
    }

    override fun commit() {
        committedFlag.set(true)
    }

    override fun abort() {
        abortedFlag.set(true)
    }

    override fun close() = Unit
}
