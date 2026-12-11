package com.doraemon.windsend.protocol.io

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class FileChannelByteSourceTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `supports concurrent positional reads and range transfer without shared cursor interference`() {
        val file = tempDir.resolve("payload.bin")
        val content = ByteArray(128 * 1024) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        Files.write(file, content)

        FileChannelByteSource.open(file).use { source ->
            assertEquals(content.size.toLong(), source.sizeBytes)

            val executor = Executors.newFixedThreadPool(4)
            try {
                val chunkSize = 16 * 1024
                val futures = (0 until 8).map { chunkIdx ->
                    executor.submit {
                        val start = chunkIdx * chunkSize
                        val buffer = ByteBuffer.allocate(chunkSize)
                        var offset = 0
                        while (buffer.hasRemaining()) {
                            val read = source.readAt((start + offset).toLong(), buffer)
                            assertTrue(read > 0)
                            offset += read
                        }
                        assertArrayEquals(
                            content.copyOfRange(start, start + chunkSize),
                            buffer.array(),
                        )
                    }
                }
                futures.forEach { it.get() }
            } finally {
                executor.shutdownNow()
            }

            val out = ByteArrayOutputStream()
            val transferred = source.transferRangeTo(
                position = 10_000L,
                count = 32_768L,
                target = Channels.newChannel(out),
            )
            assertEquals(32_768L, transferred)
            assertArrayEquals(
                content.copyOfRange(10_000, 42_768),
                out.toByteArray(),
            )
        }
    }

    @Test
    fun `closes attached owner handle when source is closed`() {
        val file = tempDir.resolve("owned.bin")
        Files.write(file, byteArrayOf(1, 2, 3, 4))
        val ownerClosed = AtomicBoolean(false)

        val channel = FileChannel.open(file, StandardOpenOption.READ)
        val source = FileChannelByteSource(
            channel = channel,
            owner = Closeable { ownerClosed.set(true) },
        )
        source.close()

        assertTrue(ownerClosed.get())
    }

    @Test
    fun `FileChannelByteSink cleans up via onAbort when commit fails and keeps abort idempotent`() {
        val target = tempDir.resolve("pending-file.bin")
        val abortCount = AtomicInteger(0)
        val sink = FileChannelByteSink.create(
            path = target,
            onCommit = { throw IOException("Simulated MediaStore IS_PENDING update failure") },
            onAbort = {
                abortCount.incrementAndGet()
                Files.deleteIfExists(target)
            },
        )
        sink.writeAt(0L, ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4)))

        assertThrows(IOException::class.java) { sink.commit() }
        assertEquals(1, abortCount.get(), "Failed commit must invoke onAbort immediately")
        assertFalse(Files.exists(target), "Failed commit must delete incomplete file")

        // Subsequent abort() from outer finally must be idempotent.
        sink.abort()
        assertEquals(1, abortCount.get())
        assertThrows(IOException::class.java) { sink.commit() }
    }

    @Test
    fun `SequentialStreamByteSink cleans up via onAbort when flush fails during commit`() {
        val abortCount = AtomicInteger(0)
        val closed = AtomicBoolean(false)
        val failingStream = object : OutputStream() {
            override fun write(b: Int) = Unit
            override fun flush() {
                throw IOException("ENOSPC on flush")
            }

            override fun close() {
                closed.set(true)
            }
        }
        val sink = SequentialStreamByteSink(
            output = failingStream,
            onAbort = { abortCount.incrementAndGet() },
        )
        sink.writeAt(0L, ByteBuffer.wrap(byteArrayOf(9, 8, 7)))

        assertThrows(IOException::class.java) { sink.commit() }
        assertTrue(closed.get())
        assertEquals(1, abortCount.get())

        sink.abort()
        assertEquals(1, abortCount.get())
    }
}
