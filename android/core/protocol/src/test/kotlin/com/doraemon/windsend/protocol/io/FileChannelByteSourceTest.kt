package com.doraemon.windsend.protocol.io

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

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
}
