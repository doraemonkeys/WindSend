package com.doraemon.windsend.diagnostics

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Asynchronous single-writer JSONL sink with bounded size rotation and drop-oldest backpressure.
 *
 * Construction performs zero disk I/O so cold-start and hot transfer paths never stall on file
 * system initialization or log rotation.
 */
class RollingJsonlSink(
    private val directory: File,
    private val baseFileName: String = DEFAULT_BASE_FILE_NAME,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
    private val maxFiles: Int = DEFAULT_MAX_FILES,
    queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
) : Closeable {
    init {
        require(maxFileBytes > 0L) { "maxFileBytes must be positive" }
        require(maxFiles >= 1) { "maxFiles must be at least 1" }
        require(queueCapacity >= 1) { "queueCapacity must be at least 1" }
    }

    private sealed interface Command {
        data class Write(val event: DiagnosticEvent) : Command
        data class Flush(val latch: CountDownLatch) : Command
        data class Clear(val latch: CountDownLatch) : Command
        data object Shutdown : Command
    }

    // Constructed lazily on the writer thread so Application.onCreate never pays Json classloading.
    private val json: Json by lazy { Json { encodeDefaults = false } }
    private val queue = ArrayBlockingQueue<Command>(queueCapacity)
    private val closed = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val dropped = AtomicLong(0L)
    private val fileLock = Any()

    @Volatile
    private var workerThread: Thread? = null

    fun droppedCount(): Long = dropped.get()

    /**
     * Enqueues an event without blocking or running JSON serialization on the caller's thread. If
     * the bounded queue is full, drops the oldest pending write entry so high-frequency operations
     * remain unblocked.
     */
    fun enqueue(event: DiagnosticEvent) {
        if (closed.get()) return
        ensureWorkerStarted()
        val command = Command.Write(event)
        if (queue.offer(command)) {
            return
        }
        // Drop-oldest backpressure: evict one pending Write if possible without blocking.
        val evicted = queue.poll()
        if (evicted is Command.Write) {
            dropped.incrementAndGet()
        } else if (evicted != null) {
            // Re-queue control commands (Flush/Clear/Shutdown) rather than dropping them.
            queue.offer(evicted)
            dropped.incrementAndGet()
            return
        }
        if (!queue.offer(command)) {
            dropped.incrementAndGet()
        }
    }

    fun flush(timeoutMs: Long = DEFAULT_FLUSH_TIMEOUT_MS): Boolean {
        if (!started.get() || closed.get()) return true
        val latch = CountDownLatch(1)
        if (!offerControlCommand(Command.Flush(latch), timeoutMs)) {
            return false
        }
        return latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    fun clear(timeoutMs: Long = DEFAULT_FLUSH_TIMEOUT_MS): Boolean {
        if (closed.get()) return false
        if (!started.get()) {
            deleteAllLogFiles()
            return true
        }
        val latch = CountDownLatch(1)
        if (!offerControlCommand(Command.Clear(latch), timeoutMs)) {
            return false
        }
        return latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    data class TailLinesResult(
        val lines: List<String>,
        val totalLinesRead: Int,
        val truncatedToLimit: Boolean,
    )

    /**
     * Returns all persisted JSONL lines ordered from oldest rotated segment to the active file.
     */
    fun readAllLines(): List<String> {
        flush()
        synchronized(fileLock) {
            val files = orderedExistingFiles()
            if (files.isEmpty()) return emptyList()
            val lines = ArrayList<String>()
            for (file in files) {
                file.forEachLine(StandardCharsets.UTF_8) { line ->
                    if (line.isNotBlank()) {
                        lines.add(line)
                    }
                }
            }
            return lines
        }
    }

    /**
     * Returns up to the most recent [maxLines] persisted JSONL lines in chronological order
     * (oldest to newest within the retained tail) without holding unbounded history in RAM.
     */
    fun readRecentLines(maxLines: Int): TailLinesResult {
        require(maxLines >= 1) { "maxLines must be at least 1" }
        flush()
        synchronized(fileLock) {
            val files = orderedExistingFiles()
            if (files.isEmpty()) {
                return TailLinesResult(
                    lines = emptyList(),
                    totalLinesRead = 0,
                    truncatedToLimit = false,
                )
            }
            val tail = ArrayDeque<String>(minOf(maxLines, 256))
            var totalRead = 0
            var truncated = false
            for (file in files) {
                file.forEachLine(StandardCharsets.UTF_8) { line ->
                    if (line.isNotBlank()) {
                        totalRead++
                        if (tail.size == maxLines) {
                            tail.removeFirst()
                            truncated = true
                        }
                        tail.addLast(line)
                    }
                }
            }
            return TailLinesResult(
                lines = tail.toList(),
                totalLinesRead = totalRead,
                truncatedToLimit = truncated,
            )
        }
    }

    fun storageStats(): DiagnosticStorageStats {
        synchronized(fileLock) {
            val files = orderedExistingFiles()
            val totalBytes = files.sumOf { it.length() }
            return DiagnosticStorageStats(fileCount = files.size, totalBytes = totalBytes)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        if (!started.get()) return
        offerControlCommand(Command.Shutdown, DEFAULT_FLUSH_TIMEOUT_MS)
        workerThread?.join(DEFAULT_FLUSH_TIMEOUT_MS)
    }

    private fun ensureWorkerStarted() {
        if (started.compareAndSet(false, true)) {
            val thread = Thread(::runWriterLoop, "windsend-diagnostics-writer").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
            workerThread = thread
            thread.start()
        }
    }

    private fun offerControlCommand(command: Command, timeoutMs: Long): Boolean {
        if (queue.offer(command)) return true
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            val evicted = queue.poll()
            if (evicted is Command.Write) {
                dropped.incrementAndGet()
            } else if (evicted != null) {
                // Avoid starving another control command; wait briefly instead.
                queue.offer(evicted)
                Thread.yield()
                continue
            }
            if (queue.offer(command)) return true
        }
        return false
    }

    private fun runWriterLoop() {
        var writer: BufferedWriter? = null
        var activeFileBytes = 0L

        fun closeWriter() {
            runCatching { writer?.flush() }
            runCatching { writer?.close() }
            writer = null
        }

        fun ensureOpenWriter(): BufferedWriter? {
            if (writer != null) return writer
            return runCatching {
                if (!directory.exists()) {
                    directory.mkdirs()
                }
                val active = activeFile()
                activeFileBytes = if (active.exists()) active.length() else 0L
                BufferedWriter(
                    OutputStreamWriter(FileOutputStream(active, true), StandardCharsets.UTF_8),
                ).also { writer = it }
            }.getOrNull()
        }

        try {
            while (true) {
                val cmd = queue.take()
                when (cmd) {
                    is Command.Write -> {
                        val line = runCatching { json.encodeToString(cmd.event) }.getOrNull() ?: continue
                        synchronized(fileLock) {
                            val lineBytes = line.toByteArray(StandardCharsets.UTF_8).size + 1L
                            val active = activeFile()
                            val currentSize = if (writer != null) activeFileBytes else active.length()
                            if (currentSize > 0L && currentSize + lineBytes > maxFileBytes) {
                                closeWriter()
                                rotateFilesLocked()
                                activeFileBytes = 0L
                            }
                            val target = ensureOpenWriter() ?: return@synchronized
                            runCatching {
                                target.write(line)
                                target.newLine()
                                activeFileBytes += lineBytes
                                if (queue.isEmpty()) {
                                    target.flush()
                                }
                            }
                        }
                    }

                    is Command.Flush -> {
                        synchronized(fileLock) {
                            runCatching { writer?.flush() }
                        }
                        cmd.latch.countDown()
                    }

                    is Command.Clear -> {
                        synchronized(fileLock) {
                            closeWriter()
                            deleteAllLogFilesLocked()
                            activeFileBytes = 0L
                        }
                        cmd.latch.countDown()
                    }

                    Command.Shutdown -> {
                        synchronized(fileLock) {
                            closeWriter()
                        }
                        break
                    }
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            synchronized(fileLock) {
                closeWriter()
            }
        }
    }

    private fun activeFile(): File = File(directory, "$baseFileName.jsonl")

    private fun rotatedFile(index: Int): File = File(directory, "$baseFileName.$index.jsonl")

    private fun orderedExistingFiles(): List<File> {
        val result = ArrayList<File>(maxFiles)
        for (index in (maxFiles - 1) downTo 1) {
            val file = rotatedFile(index)
            if (file.exists()) {
                result.add(file)
            }
        }
        val active = activeFile()
        if (active.exists()) {
            result.add(active)
        }
        return result
    }

    private fun rotateFilesLocked() {
        if (maxFiles == 1) {
            activeFile().delete()
            return
        }
        rotatedFile(maxFiles - 1).delete()
        for (index in (maxFiles - 2) downTo 1) {
            val src = rotatedFile(index)
            if (src.exists()) {
                src.renameTo(rotatedFile(index + 1))
            }
        }
        val active = activeFile()
        if (active.exists()) {
            active.renameTo(rotatedFile(1))
        }
    }

    private fun deleteAllLogFiles() {
        synchronized(fileLock) {
            deleteAllLogFilesLocked()
        }
    }

    private fun deleteAllLogFilesLocked() {
        activeFile().delete()
        for (index in 1 until maxFiles) {
            rotatedFile(index).delete()
        }
    }

    companion object {
        const val DEFAULT_BASE_FILE_NAME: String = "windsend-events"
        const val DEFAULT_MAX_FILE_BYTES: Long = 512L * 1024L
        const val DEFAULT_MAX_FILES: Int = 5
        const val DEFAULT_QUEUE_CAPACITY: Int = 1024
        const val DEFAULT_FLUSH_TIMEOUT_MS: Long = 2000L
    }
}
