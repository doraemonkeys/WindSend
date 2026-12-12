package com.doraemon.windsend.protocol.io

import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.RouteAction
import com.doraemon.windsend.protocol.RouteRequestHead
import com.doraemon.windsend.protocol.WireFrameCodec
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels

class SequentialStreamByteSourceTest {
    private val output = ByteArrayOutputStream()
    private val progress = mutableListOf<Int>()

    @Test
    fun `extra data withholds the final buffer and its progress`() {
        assertThrows(ProtocolException.IoSource::class.java) {
            send("ABCDEF".byteInputStream(), declared = 4)
        }
        assertArrayEquals("AB".toByteArray(), sentBody())
        assertEquals(listOf(2), progress)
    }

    @Test
    fun `an empty file header must not commit a nonempty stream`() {
        assertThrows(ProtocolException.IoSource::class.java) {
            send("X".byteInputStream(), declared = 0)
        }
        assertEquals(0, output.size())
        assertEquals(emptyList<Int>(), progress)
    }

    @Test
    fun `accurate length streams all bytes in a single pass`() {
        send("ABCD".byteInputStream(), declared = 4)
        assertArrayEquals("ABCD".toByteArray(), sentBody())
        assertEquals(listOf(2, 2), progress)
    }

    @Test
    fun `early EOF fails without reporting completion`() {
        assertThrows(ProtocolException.IoSource::class.java) {
            send("ABC".byteInputStream(), declared = 4)
        }
        assertArrayEquals("ABC".toByteArray(), sentBody())
        assertEquals(listOf(2, 1), progress)
    }

    @Test
    fun `verified empty stream writes only its header`() {
        send("".byteInputStream(), declared = 0)
        assertEquals(0, sentBody().size)
        assertEquals(emptyList<Int>(), progress)
    }

    @Test
    fun `a provider error at EOF cannot turn into a completed file`() {
        val input = object : ByteArrayInputStream("AB".toByteArray()) {
            override fun read(): Int = throw IOException("provider failed")
        }
        val failure = assertThrows(ProtocolException.IoSource::class.java) { send(input, declared = 2) }
        assertEquals("provider failed", failure.cause?.message)
        assertEquals(0, sentBody().size)
        assertEquals(emptyList<Int>(), progress)
    }

    @Test
    fun `direct buffers respect the declared boundary and EOF is checked only once`() {
        var probes = 0
        val input = object : ByteArrayInputStream("ABC".toByteArray()) {
            override fun read(): Int {
                probes++
                return super.read()
            }
        }
        SequentialStreamByteSource(input, 3).use { source ->
            val buffer = ByteBuffer.allocateDirect(8)
            buffer.position(1)
            assertEquals(3, source.readAt(0, buffer))
            assertEquals(4, buffer.position())
            assertEquals(-1, source.readAt(3, buffer))
            assertEquals(1, probes)
            buffer.flip()
            buffer.position(1)
            assertArrayEquals("ABC".toByteArray(), ByteArray(3).also { buffer.get(it) })
        }
    }

    @Test
    fun `channel transfers also reject a trailing zero byte even when available is zero`() {
        val input = object : ByteArrayInputStream(byteArrayOf(1, 2, 3, 0)) {
            override fun available() = 0
        }
        SequentialStreamByteSource(input, 3).use { source ->
            val failure = assertThrows(StreamLengthException::class.java) {
                source.transferRangeTo(0, 3, Channels.newChannel(output), scratchBufferSize = 2)
            }
            assertEquals(StreamLengthException.Reason.EXTRA_DATA, failure.reason)
            assertArrayEquals(byteArrayOf(1, 2), output.toByteArray())
        }
    }

    private fun send(input: InputStream, declared: Long) {
        val head = RouteRequestHead(
            action = RouteAction.PASTE_FILE,
            deviceName = "test",
            timeIp = "",
            aad = "",
            fileSize = declared,
            end = declared,
            dataLen = declared,
        )
        SequentialStreamByteSource(input, declared).use { source ->
            WireFrameCodec.writeRequestHeadAndStreamRange(
                output, head, source, start = 0, end = declared, buffer = ByteArray(2),
                onBytesWritten = { progress.add(it) },
            )
        }
    }

    private fun sentBody(): ByteArray {
        val wire = output.toByteArray().inputStream()
        WireFrameCodec.readRequestHead(wire)
        return wire.readBytes()
    }
}
