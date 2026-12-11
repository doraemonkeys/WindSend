package com.doraemon.windsend.protocol

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Encodes and decodes WindSend's 4-byte little-endian length-prefixed JSON headers.
 * Enforces the server's 10 KiB header cap (`MAX_HEAD_LEN` in `windSend-rs/src/route/router.rs`).
 */
object WireFrameCodec {
    const val LENGTH_PREFIX_BYTES: Int = 4
    const val MAX_HEADER_BYTES: Int = 10 * 1024

    val wireJson: Json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        explicitNulls = false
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
        val lenBytes = readExact(input, LENGTH_PREFIX_BYTES)
        val headerLength = ByteBuffer.wrap(lenBytes).order(ByteOrder.LITTLE_ENDIAN).int
        if (headerLength <= 0 || headerLength > MAX_HEADER_BYTES) {
            throw ProtocolException.Framing(
                "Invalid incoming header length: $headerLength (max $MAX_HEADER_BYTES)",
            )
        }
        val bodyBytes = readExact(input, headerLength)
        return String(bodyBytes, StandardCharsets.UTF_8)
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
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
}
