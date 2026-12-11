package com.doraemon.windsend.protocol

import org.junit.jupiter.api.Assertions.assertEquals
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
}
