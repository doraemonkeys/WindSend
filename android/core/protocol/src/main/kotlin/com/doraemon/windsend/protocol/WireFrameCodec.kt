package com.doraemon.windsend.protocol

import com.doraemon.windsend.protocol.io.PositionedByteSink
import com.doraemon.windsend.protocol.io.PositionedByteSource
import com.doraemon.windsend.protocol.io.StreamLengthException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

data class WireResponseFrame(
    val head: RouteResponseHead,
    val body: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WireResponseFrame) return false
        return head == other.head && body.contentEquals(other.body)
    }

    override fun hashCode(): Int = 31 * head.hashCode() + body.contentHashCode()
}

/**
 * Encodes and decodes WindSend's 4-byte little-endian length-prefixed JSON headers and bounded
 * message bodies. Enforces the server's 10 KiB header cap (`MAX_HEAD_LEN` in
 * `windSend-rs/src/route/router.rs`).
 */
object WireFrameCodec {
    const val LENGTH_PREFIX_BYTES: Int = 4
    const val MAX_HEADER_BYTES: Int = 10 * 1024
    const val DEFAULT_MAX_BODY_BYTES: Int = 64 * 1024 * 1024
    const val MAX_CONTROL_BODY_BYTES: Int = 64 * 1024

    private val EMPTY_BYTES = ByteArray(0)

    val wireJson: Json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        explicitNulls = false
        coerceInputValues = true
    }

    fun encodeRequestHead(head: RouteRequestHead): ByteArray {
        return encodeJsonHeader(wireJson.encodeToString(head))
    }

    fun encodeResponseHead(head: RouteResponseHead): ByteArray {
        return encodeJsonHeader(wireJson.encodeToString(head))
    }

    fun writeRequestHead(output: OutputStream, head: RouteRequestHead) {
        output.write(encodeRequestHead(head))
    }

    fun writeRequestFrame(
        output: OutputStream,
        head: RouteRequestHead,
        body: ByteArray = EMPTY_BYTES,
    ) {
        RequestFrame(head, body).writeTo(output)
    }

    // Finish local validation and encoding before the first potentially irreversible write.
    // Keep the caller's payload separate so a large clipboard image needs no extra copy.
    internal class RequestFrame(head: RouteRequestHead, private val body: ByteArray) {
        init {
            if (head.dataLen != body.size.toLong()) {
                throw ProtocolException.Framing(
                    "Request head dataLen (${head.dataLen}) does not match body size (${body.size})",
                )
            }
        }

        private val header = encodeRequestHead(head)

        fun writeTo(output: OutputStream) {
            output.write(header)
            if (body.isNotEmpty()) output.write(body)
            output.flush()
        }
    }

    /**
     * Streams `[start, end)` directly from [source] into [output] using a caller-owned reusable
     * [buffer], avoiding full-chunk heap copies and keeping cancellation/progress responsive over
     * TLS streams where kernel `sendfile` is unavailable.
     */
    fun writeRequestHeadAndStreamRange(
        output: OutputStream,
        head: RouteRequestHead,
        source: PositionedByteSource,
        start: Long,
        end: Long,
        buffer: ByteArray,
        onBytesWritten: (Int) -> Unit = {},
        checkActive: () -> Unit = {},
    ) {
        require(start >= 0L) { "Range start must be non-negative, got $start" }
        require(end >= start) { "Range end ($end) must be >= start ($start)" }
        require(buffer.isNotEmpty()) { "Streaming scratch buffer must not be empty" }
        val expectedBytes = end - start
        if (head.dataLen != expectedBytes) {
            throw ProtocolException.Framing(
                "Request head dataLen (${head.dataLen}) does not match range length ($expectedBytes)",
            )
        }

        fun readSource(position: Long, count: Int): Int {
            return try {
                source.readAt(position, ByteBuffer.wrap(buffer, 0, count))
            } catch (err: StreamLengthException) {
                throw ProtocolException.UploadLength(head.fileID, err)
            } catch (err: IOException) {
                throw ProtocolException.IoSource(
                    "Failed reading source at offset $position/$end: ${err.message ?: err::class.java.simpleName}",
                    err,
                )
            }
        }

        checkActive()
        if (!source.supportsRandomAccess) {
            require(start == 0L && end == source.sizeBytes) { "Sequential uploads require the entire stream" }
            // For an empty file the header alone commits the upload, with no body read to verify EOF.
            if (end == 0L) {
                if (readSource(0L, 1) != -1) {
                    throw ProtocolException.IoSource("Expected an empty upload stream")
                }
                checkActive()
            }
        }
        output.write(encodeRequestHead(head))

        var cursor = start
        while (cursor < end) {
            checkActive()
            val toRead = minOf(buffer.size.toLong(), end - cursor).toInt()
            val bytesRead = readSource(cursor, toRead)
            if (bytesRead <= 0) {
                throw ProtocolException.IoSource(
                    "Unexpected EOF reading source at offset $cursor (expected $end bytes)",
                )
            }
            checkActive()
            output.write(buffer, 0, bytesRead)
            cursor += bytesRead
            onBytesWritten(bytesRead)
        }
        output.flush()
    }

    fun writeResponseFrame(
        output: OutputStream,
        head: RouteResponseHead,
        body: ByteArray = EMPTY_BYTES,
    ) {
        if (head.dataLen != body.size.toLong()) {
            throw ProtocolException.Framing(
                "Response head dataLen (${head.dataLen}) does not match body size (${body.size})",
            )
        }
        output.write(encodeResponseHead(head))
        if (body.isNotEmpty()) {
            output.write(body)
        }
        output.flush()
    }

    fun readRequestHead(input: InputStream): RouteRequestHead {
        val payload = readHeaderPayload(input)
        return runCatching {
            wireJson.decodeFromString<RouteRequestHead>(payload)
        }.getOrElse { err ->
            throw ProtocolException.Framing("Malformed request header JSON", err)
        }
    }

    fun readResponseHead(input: InputStream): RouteResponseHead {
        val payload = readHeaderPayload(input)
        return runCatching {
            wireJson.decodeFromString<RouteResponseHead>(payload)
        }.getOrElse { err ->
            throw ProtocolException.Framing("Malformed response header JSON", err)
        }
    }

    fun readResponseFrame(
        input: InputStream,
        maxBodyBytes: Int = DEFAULT_MAX_BODY_BYTES,
    ): WireResponseFrame {
        require(maxBodyBytes >= 0) { "maxBodyBytes must be non-negative, got $maxBodyBytes" }
        val head = readResponseHead(input)
        if (head.dataLen < 0L || head.dataLen > maxBodyBytes.toLong()) {
            throw ProtocolException.Framing(
                "Invalid response body length: ${head.dataLen} (max $maxBodyBytes)",
            )
        }
        val body = if (head.dataLen == 0L) {
            EMPTY_BYTES
        } else {
            readExactBytes(input, head.dataLen.toInt())
        }
        return WireResponseFrame(head = head, body = body)
    }

    /**
     * Reads a response header and streams exactly [expectedBytes] directly into [sink] starting at
     * [startPosition] using a caller-owned reusable [buffer].
     *
     * Avoids allocating a full-chunk `ByteArray` (removing the 64 MiB frame cap for downloads),
     * keeps memory bounded to [buffer], and checks [checkActive] before each read/write so user
     * cancellation terminates promptly without waiting for a full chunk.
     *
     * Non-200 response headers are returned immediately without writing to [sink] so the caller can
     * raise typed protocol errors (`Unauthorized` / `RequestRejected`) and discard the session.
     */
    fun readResponseHeadAndStreamBody(
        input: InputStream,
        expectedBytes: Long,
        sink: PositionedByteSink,
        startPosition: Long,
        buffer: ByteArray,
        onBytesWritten: (Int) -> Unit = {},
        checkActive: () -> Unit = {},
    ): RouteResponseHead {
        require(expectedBytes >= 0L) { "expectedBytes must be non-negative, got $expectedBytes" }
        require(startPosition >= 0L) { "startPosition must be non-negative, got $startPosition" }
        require(buffer.isNotEmpty()) { "Streaming scratch buffer must not be empty" }

        checkActive()
        val head = readResponseHead(input)
        if (!head.isSuccess) {
            return head
        }
        if (head.dataLen != expectedBytes) {
            throw ProtocolException.Framing(
                "Download response dataLen (${head.dataLen}) does not match expected range ($expectedBytes)",
            )
        }

        var cursor = startPosition
        var remaining = expectedBytes
        while (remaining > 0L) {
            checkActive()
            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
            val bytesRead = input.read(buffer, 0, toRead)
            if (bytesRead < 0) {
                throw ProtocolException.Framing(
                    "Unexpected EOF while streaming download (${expectedBytes - remaining}/$expectedBytes bytes)",
                    EOFException(),
                )
            }
            if (bytesRead == 0) continue

            val slice = ByteBuffer.wrap(buffer, 0, bytesRead)
            var writtenTotal = 0
            while (slice.hasRemaining()) {
                checkActive()
                val written = try {
                    sink.writeAt(cursor + writtenTotal, slice)
                } catch (err: IOException) {
                    throw ProtocolException.IoSource(
                        "Failed writing download at offset ${cursor + writtenTotal}: ${err.message ?: err::class.java.simpleName}",
                        err,
                    )
                }
                if (written <= 0) {
                    throw ProtocolException.IoSource(
                        "Destination sink accepted 0 bytes at offset ${cursor + writtenTotal}",
                    )
                }
                writtenTotal += written
            }
            cursor += writtenTotal
            remaining -= writtenTotal
            onBytesWritten(writtenTotal)
        }
        return head
    }

    fun readExactBytes(input: InputStream, count: Int): ByteArray {
        require(count >= 0) { "count must be non-negative, got $count" }
        if (count == 0) return EMPTY_BYTES
        val buffer = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(buffer, offset, count - offset)
            if (read < 0) {
                throw ProtocolException.Framing(
                    "Unexpected EOF while reading frame ($offset/$count bytes)",
                    EOFException(),
                )
            }
            offset += read
        }
        return buffer
    }

    private fun encodeJsonHeader(jsonText: String): ByteArray {
        val body = jsonText.toByteArray(StandardCharsets.UTF_8)
        if (body.isEmpty() || body.size > MAX_HEADER_BYTES) {
            throw ProtocolException.Framing(
                "Header length ${body.size} outside valid range 1..$MAX_HEADER_BYTES",
            )
        }
        val frame = ByteArray(LENGTH_PREFIX_BYTES + body.size)
        ByteBuffer.wrap(frame, 0, LENGTH_PREFIX_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(body.size)
        System.arraycopy(body, 0, frame, LENGTH_PREFIX_BYTES, body.size)
        return frame
    }

    private fun readHeaderPayload(input: InputStream): String {
        val lenBytes = readExactBytes(input, LENGTH_PREFIX_BYTES)
        val headerLength = ByteBuffer.wrap(lenBytes).order(ByteOrder.LITTLE_ENDIAN).int
        if (headerLength <= 0 || headerLength > MAX_HEADER_BYTES) {
            throw ProtocolException.Framing(
                "Invalid incoming header length: $headerLength (max $MAX_HEADER_BYTES)",
            )
        }
        val bodyBytes = readExactBytes(input, headerLength)
        return String(bodyBytes, StandardCharsets.UTF_8)
    }
}
