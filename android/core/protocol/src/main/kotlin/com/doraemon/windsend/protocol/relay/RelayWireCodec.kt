package com.doraemon.windsend.protocol.relay

import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.WireFrameCodec
import com.doraemon.windsend.protocol.crypto.AesGcmCipher
import kotlinx.serialization.encodeToString
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Length-prefixed JSON wire codec for relay control messages matching
 * `windSend-rs/src/relay/transfer.rs` and `flutter/wind_send/lib/protocol/protocol.dart`.
 *
 * Handshake frames travel in plaintext (`cipher = null`); post-handshake control frames encrypt
 * both header and body JSON independently with AES-192-GCM and empty AAD.
 */
object RelayWireCodec {
    const val MAX_RELAY_HEAD_BYTES: Int = 64 * 1024
    private const val LENGTH_PREFIX_BYTES: Int = 4
    private val EMPTY_AAD = ByteArray(0)

    internal inline fun <reified T> writeHead(
        output: OutputStream,
        head: T,
        cipher: AesGcmCipher? = null,
    ) {
        val rawJson = WireFrameCodec.wireJson.encodeToString(head).toByteArray(StandardCharsets.UTF_8)
        val wireBytes = cipher?.encrypt(rawJson, EMPTY_AAD) ?: rawJson
        writeLengthPrefixed(output, wireBytes)
        output.flush()
    }

    internal inline fun <reified B> writeActionWithBody(
        output: OutputStream,
        action: RelayAction,
        body: B,
        cipher: AesGcmCipher? = null,
    ) {
        val rawBody = WireFrameCodec.wireJson.encodeToString(body).toByteArray(StandardCharsets.UTF_8)
        val wireBody = cipher?.encrypt(rawBody, EMPTY_AAD) ?: rawBody
        val reqHead = RelayReqHead(action = action, dataLen = wireBody.size)
        val rawHead = WireFrameCodec.wireJson.encodeToString(reqHead).toByteArray(StandardCharsets.UTF_8)
        val wireHead = cipher?.encrypt(rawHead, EMPTY_AAD) ?: rawHead
        writeLengthPrefixed(output, wireHead)
        output.write(wireBody)
        output.flush()
    }

    internal inline fun <reified T> readHead(
        input: InputStream,
        cipher: AesGcmCipher? = null,
    ): T {
        val lenBytes = readExact(input, LENGTH_PREFIX_BYTES)
        val length = ByteBuffer.wrap(lenBytes).order(ByteOrder.LITTLE_ENDIAN).int
        if (length <= 0 || length > MAX_RELAY_HEAD_BYTES) {
            throw ProtocolException.Framing("Invalid relay header length: $length")
        }
        val wireBytes = readExact(input, length)
        val plainBytes = cipher?.decrypt(wireBytes, EMPTY_AAD) ?: wireBytes
        val jsonText = String(plainBytes, StandardCharsets.UTF_8)
        return runCatching {
            WireFrameCodec.wireJson.decodeFromString<T>(jsonText)
        }.getOrElse { err ->
            throw ProtocolException.Framing("Malformed relay header JSON", err)
        }
    }

    internal fun readExact(input: InputStream, length: Int): ByteArray {
        val out = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(out, offset, length - offset)
            if (read < 0) {
                throw EOFException("Relay stream closed after $offset of $length bytes")
            }
            offset += read
        }
        return out
    }

    internal fun writeLengthPrefixed(output: OutputStream, payload: ByteArray) {
        val prefix = ByteBuffer.allocate(LENGTH_PREFIX_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(payload.size)
            .array()
        output.write(prefix)
        output.write(payload)
    }
}
