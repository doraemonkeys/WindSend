package com.doraemon.windsend.protocol

import com.doraemon.windsend.protocol.io.ByteArrayByteSink
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

class WireFrameCodecTest {
    @Test
    fun `encodes 4-byte little-endian request frame with exact windSend-rs field names`() {
        val request = RouteRequestHead(
            action = RouteAction.PASTE_FILE,
            deviceName = "Pixel-Native",
            timeIp = "deadbeef",
            aad = "2026-12-11 06:30:45 192.168.1.42",
            fileID = 7L,
            fileSize = 4096L,
            path = "docs/report.pdf",
            uploadType = UploadType.FILE,
            start = 0L,
            end = 4096L,
            dataLen = 4096L,
            opID = 99L,
            syncDataType = RouteDataType.BINARY,
        )

        val frame = WireFrameCodec.encodeRequestHead(request)
        val declaredLen = ByteBuffer.wrap(frame, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertEquals(frame.size - 4, declaredLen)

        val jsonText = String(frame, 4, declaredLen, StandardCharsets.UTF_8)
        assertTrue(jsonText.contains("\"action\":\"pasteFile\""))
        assertTrue(jsonText.contains("\"deviceName\":\"Pixel-Native\""))
        assertTrue(jsonText.contains("\"fileID\":7"))
        assertTrue(jsonText.contains("\"uploadType\":\"file\""))
        assertTrue(jsonText.contains("\"opID\":99"))
        assertTrue(jsonText.contains("\"syncDataType\":\"binary\""))

        val decoded = WireFrameCodec.readRequestHead(ByteArrayInputStream(frame))
        assertEquals(request, decoded)
    }

    @Test
    fun `decodes response head tolerating forward-compatible extra keys`() {
        val rawJson = """{"code":200,"msg":"ok","totalFileSize":12345,"dataType":"clip-image","dataLen":64,"futureField":true}"""
        val jsonBytes = rawJson.toByteArray(StandardCharsets.UTF_8)
        val packet = ByteBuffer.allocate(4 + jsonBytes.size)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(jsonBytes.size)
            .put(jsonBytes)
            .array()

        val resp = WireFrameCodec.readResponseHead(ByteArrayInputStream(packet))
        assertTrue(resp.isSuccess)
        assertEquals(12345L, resp.totalFileSize)
        assertEquals(RouteDataType.CLIP_IMAGE, resp.dataType)
        assertEquals(64L, resp.dataLen)
    }

    @Test
    fun `rejects invalid or oversized incoming header lengths`() {
        val oversize = ByteBuffer.allocate(4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(WireFrameCodec.MAX_HEADER_BYTES + 1)
            .array()

        assertThrows(ProtocolException.Framing::class.java) {
            WireFrameCodec.readResponseHead(ByteArrayInputStream(oversize))
        }

        val zeroLen = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(0).array()
        assertThrows(ProtocolException.Framing::class.java) {
            WireFrameCodec.readResponseHead(ByteArrayInputStream(zeroLen))
        }
    }

    @Test
    fun `decodes unknown enum wire values safely instead of failing framing`() {
        val rawJson = """{"code":200,"msg":null,"dataType":"future-media","dataLen":0}"""
        val jsonBytes = rawJson.toByteArray(StandardCharsets.UTF_8)
        val packet = ByteBuffer.allocate(4 + jsonBytes.size)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(jsonBytes.size)
            .put(jsonBytes)
            .array()

        val resp = WireFrameCodec.readResponseHead(ByteArrayInputStream(packet))
        assertEquals(RouteDataType.UNKNOWN, resp.dataType)
        assertEquals("", resp.msg)

        val transferJson = """[{"path":"/tmp/x","size":10,"type":"symlink","savePath":""}]"""
        val items = WireFrameCodec.wireJson.decodeFromString<List<RouteTransferInfo>>(transferJson)
        assertEquals(PathType.UNKNOWN, items.single().type)
    }

    @Test
    fun `writes and reads bounded response frames and rejects oversized bodies`() {
        val payload = "hello windsend".toByteArray(StandardCharsets.UTF_8)
        val out = java.io.ByteArrayOutputStream()
        WireFrameCodec.writeResponseFrame(
            output = out,
            head = RouteResponseHead(
                code = RouteResponseHead.HTTP_OK,
                msg = "ok",
                dataType = RouteDataType.TEXT,
                dataLen = payload.size.toLong(),
            ),
            body = payload,
        )

        val frame = WireFrameCodec.readResponseFrame(ByteArrayInputStream(out.toByteArray()), maxBodyBytes = 1024)
        assertEquals("hello windsend", String(frame.body, StandardCharsets.UTF_8))

        assertThrows(ProtocolException.Framing::class.java) {
            WireFrameCodec.readResponseFrame(ByteArrayInputStream(out.toByteArray()), maxBodyBytes = 4)
        }
    }

    @Test
    fun `streams response body into PositionedByteSink with tiny reusable buffer and handles errors`() {
        val payload = ByteArray(4096) { ((it * 19 + 5) and 0xFF).toByte() }
        val out = java.io.ByteArrayOutputStream()
        WireFrameCodec.writeResponseFrame(
            output = out,
            head = RouteResponseHead(
                code = RouteResponseHead.HTTP_OK,
                msg = "start download",
                dataType = RouteDataType.BINARY,
                dataLen = payload.size.toLong(),
            ),
            body = payload,
        )

        val sink = ByteArrayByteSink(sizeBytes = 6000)
        var reportedBytes = 0
        val head = WireFrameCodec.readResponseHeadAndStreamBody(
            input = ByteArrayInputStream(out.toByteArray()),
            expectedBytes = payload.size.toLong(),
            sink = sink,
            startPosition = 1000L,
            buffer = ByteArray(137),
            onBytesWritten = { reportedBytes += it },
        )
        assertTrue(head.isSuccess)
        assertEquals(payload.size, reportedBytes)
        assertArrayEquals(payload, sink.toByteArray().copyOfRange(1000, 1000 + payload.size))

        // Non-200 error header returns without writing to sink.
        val errOut = java.io.ByteArrayOutputStream()
        WireFrameCodec.writeResponseFrame(
            output = errOut,
            head = RouteResponseHead(code = RouteResponseHead.HTTP_BAD_REQUEST, msg = "file not exists"),
        )
        val errSink = ByteArrayByteSink(sizeBytes = 16)
        val errHead = WireFrameCodec.readResponseHeadAndStreamBody(
            input = ByteArrayInputStream(errOut.toByteArray()),
            expectedBytes = 16L,
            sink = errSink,
            startPosition = 0L,
            buffer = ByteArray(16),
        )
        assertFalse(errHead.isSuccess)
        assertEquals(RouteResponseHead.HTTP_BAD_REQUEST, errHead.code)

        // Mismatched declared dataLen throws Framing.
        assertThrows(ProtocolException.Framing::class.java) {
            WireFrameCodec.readResponseHeadAndStreamBody(
                input = ByteArrayInputStream(out.toByteArray()),
                expectedBytes = 100L,
                sink = ByteArrayByteSink(sizeBytes = 100),
                startPosition = 0L,
                buffer = ByteArray(64),
            )
        }
    }
}
