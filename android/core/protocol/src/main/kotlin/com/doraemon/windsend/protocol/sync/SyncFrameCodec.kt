package com.doraemon.windsend.protocol.sync

import com.doraemon.windsend.protocol.ProtocolException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Explicit, reflection-free length-prefixed JSON codec for `subscribeClipboard` frames.
 *
 * Uses strict key allow-lists matching `windSend-rs`'s `#[serde(deny_unknown_fields)]` contracts
 * and avoids polymorphic serializer reflection so Release R8 builds stay 100% deterministic.
 */
object SyncFrameCodec {
    private const val LENGTH_PREFIX_BYTES: Int = 4
    private const val PROGRESS_CHUNK_BYTES: Int = 16 * 1024
    private val EMPTY_BYTES = ByteArray(0)
    private val json = Json

    fun encodeHeadJson(head: SyncFrameHead): String = encodeHeadObject(head).toString()

    fun encodeHeadBytes(head: SyncFrameHead): ByteArray {
        val headJsonBytes = encodeHeadJson(head).toByteArray(StandardCharsets.UTF_8)
        if (headJsonBytes.isEmpty() || headJsonBytes.size > SyncProtocolConstants.MAX_FRAME_HEAD_BYTES) {
            throw ProtocolException.Framing(
                "Sync frame head length ${headJsonBytes.size} outside 1..${SyncProtocolConstants.MAX_FRAME_HEAD_BYTES}",
            )
        }
        val prefixed = ByteArray(LENGTH_PREFIX_BYTES + headJsonBytes.size)
        ByteBuffer.wrap(prefixed, 0, LENGTH_PREFIX_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(headJsonBytes.size)
        System.arraycopy(headJsonBytes, 0, prefixed, LENGTH_PREFIX_BYTES, headJsonBytes.size)
        return prefixed
    }

    fun writeFrame(output: OutputStream, frame: SyncFrame) {
        output.write(encodeHeadBytes(frame.head))
        if (frame.body.isNotEmpty()) {
            output.write(frame.body)
        }
        output.flush()
    }

    /**
     * Reads one [SyncFrame], returning `null` on a clean EOF at frame boundary and invoking
     * [onProgress] on each chunk received so large image frames never trigger peer-silence timeouts.
     */
    fun readFrameOrNull(
        input: InputStream,
        maxBodyBytes: Int = SyncProtocolConstants.DEFAULT_MAX_BODY_BYTES,
        onProgress: () -> Unit = {},
    ): SyncFrame? {
        require(maxBodyBytes >= 0) { "maxBodyBytes must be non-negative, got $maxBodyBytes" }
        val headLenBytes = readExactOrCleanEofAtBoundary(input, LENGTH_PREFIX_BYTES, onProgress)
            ?: return null
        val headLen = ByteBuffer.wrap(headLenBytes).order(ByteOrder.LITTLE_ENDIAN).int
        if (headLen <= 0 || headLen > SyncProtocolConstants.MAX_FRAME_HEAD_BYTES) {
            throw ProtocolException.Framing(
                "Invalid sync frame head length: $headLen (max ${SyncProtocolConstants.MAX_FRAME_HEAD_BYTES})",
            )
        }
        val headBytes = readExactWithProgress(input, headLen, onProgress)
        val head = decodeHeadBytes(headBytes)
        if (head.bodyLen > maxBodyBytes) {
            throw ProtocolException.Framing(
                "Sync frame body length ${head.bodyLen} exceeds maxBodyBytes $maxBodyBytes",
            )
        }
        val body = if (head.bodyLen == 0) {
            EMPTY_BYTES
        } else {
            readExactWithProgress(input, head.bodyLen, onProgress)
        }
        return SyncFrame(head = head, body = body)
    }

    fun decodeHeadBytes(headBytes: ByteArray): SyncFrameHead {
        val text = String(headBytes, StandardCharsets.UTF_8)
        return decodeHeadJson(text)
    }

    fun decodeHeadJson(rawJson: String): SyncFrameHead {
        val obj = runCatching {
            json.parseToJsonElement(rawJson).jsonObject
        }.getOrElse { err ->
            throw ProtocolException.Framing("Malformed sync frame head JSON", err)
        }
        return when (val kind = requireString(obj, "kind", "SyncFrameHead")) {
            SyncFrameHead.KIND_SUBSCRIBE -> decodeSubscribe(obj)
            SyncFrameHead.KIND_SUBSCRIBE_ACK -> decodeSubscribeAck(obj)
            SyncFrameHead.KIND_EVENT -> decodeEvent(obj)
            SyncFrameHead.KIND_ACK -> decodeAck(obj)
            SyncFrameHead.KIND_HEARTBEAT -> {
                expectExactKeys(obj, setOf("kind"), context = "HeartbeatFrame")
                SyncFrameHead.Heartbeat
            }

            SyncFrameHead.KIND_HEARTBEAT_ACK -> {
                expectExactKeys(obj, setOf("kind"), context = "HeartbeatAckFrame")
                SyncFrameHead.HeartbeatAck
            }

            SyncFrameHead.KIND_CLOSE -> decodeClose(obj)
            else -> throw ProtocolException.Framing("Unknown SyncFrameHead.kind: '$kind'")
        }
    }

    private fun encodeHeadObject(head: SyncFrameHead): JsonObject {
        return when (head) {
            is SyncFrameHead.Subscribe -> buildJsonObject {
                put("kind", JsonPrimitive(SyncFrameHead.KIND_SUBSCRIBE))
                put("version", JsonPrimitive(head.version))
                put("request", encodeSubscribeRequest(head.request))
                put("capabilities", encodeCapabilities(head.capabilities))
            }

            is SyncFrameHead.SubscribeAck -> buildJsonObject {
                put("kind", JsonPrimitive(SyncFrameHead.KIND_SUBSCRIBE_ACK))
                put("version", JsonPrimitive(head.version))
                put("sessionId", JsonPrimitive(head.sessionId))
                put("accepted", encodeSubscribeAccepted(head.accepted))
                put("capabilities", encodeCapabilities(head.capabilities))
            }

            is SyncFrameHead.Event -> buildJsonObject {
                put("kind", JsonPrimitive(SyncFrameHead.KIND_EVENT))
                put("eventId", JsonPrimitive(head.eventId))
                put("payloadKind", JsonPrimitive(head.payloadKind.wireName))
                put("bodyLen", JsonPrimitive(head.bodyLen))
            }

            is SyncFrameHead.Ack -> buildJsonObject {
                put("kind", JsonPrimitive(SyncFrameHead.KIND_ACK))
                put("ackUpTo", JsonPrimitive(head.ackUpTo))
            }

            SyncFrameHead.Heartbeat -> buildJsonObject {
                put("kind", JsonPrimitive(SyncFrameHead.KIND_HEARTBEAT))
            }

            SyncFrameHead.HeartbeatAck -> buildJsonObject {
                put("kind", JsonPrimitive(SyncFrameHead.KIND_HEARTBEAT_ACK))
            }

            is SyncFrameHead.Close -> buildJsonObject {
                put("kind", JsonPrimitive(SyncFrameHead.KIND_CLOSE))
                put("closeCode", JsonPrimitive(head.closeCode.wireName))
                if (head.closeReason != null) {
                    put("closeReason", JsonPrimitive(head.closeReason))
                }
            }
        }
    }

    private fun encodeSubscribeRequest(request: SubscribeRequest): JsonObject {
        return when (request) {
            is SubscribeRequest.Start -> buildJsonObject {
                put("kind", JsonPrimitive("start"))
                put("sessionId", JsonPrimitive(request.sessionId))
            }

            is SubscribeRequest.Resume -> buildJsonObject {
                put("kind", JsonPrimitive("resume"))
                put("sessionId", JsonPrimitive(request.sessionId))
                put("resumeToken", JsonPrimitive(request.resumeToken))
                put("resumeAckUpTo", JsonPrimitive(request.resumeAckUpTo))
                put("replayRequirements", encodeReplayRequirements(request.replayRequirements))
            }
        }
    }

    private fun encodeSubscribeAccepted(accepted: SubscribeAccepted): JsonObject {
        return when (accepted) {
            is SubscribeAccepted.Start -> buildJsonObject {
                put("kind", JsonPrimitive("start"))
                put("resumeToken", JsonPrimitive(accepted.resumeToken))
            }

            is SubscribeAccepted.Resume -> buildJsonObject {
                put("kind", JsonPrimitive("resume"))
                put("resumeToken", JsonPrimitive(accepted.resumeToken))
                put("resumeAckUpTo", JsonPrimitive(accepted.resumeAckUpTo))
            }
        }
    }

    private fun encodeCapabilities(capabilities: SyncCapabilities): JsonObject {
        return buildJsonObject {
            put("payloadKinds", encodePayloadKinds(capabilities.payloadKinds))
            put("htmlMode", JsonPrimitive(capabilities.htmlMode.wireName))
            put("maxBodyBytes", JsonPrimitive(capabilities.maxBodyBytes))
        }
    }

    private fun encodeReplayRequirements(requirements: ReplayRequirements): JsonObject {
        return buildJsonObject {
            put("payloadKinds", encodePayloadKinds(requirements.payloadKinds))
            put("maxBodyBytes", JsonPrimitive(requirements.maxBodyBytes))
        }
    }

    private fun encodePayloadKinds(kinds: Set<ClipboardPayloadKind>): JsonArray {
        val sorted = kinds.map(ClipboardPayloadKind::wireName).sorted()
        return buildJsonArray {
            for (name in sorted) {
                add(JsonPrimitive(name))
            }
        }
    }

    private fun decodeSubscribe(obj: JsonObject): SyncFrameHead.Subscribe {
        expectExactKeys(obj, setOf("kind", "version", "request", "capabilities"), "SubscribeFrame")
        val version = requireInt(obj, "version", "SubscribeFrame", allowZero = false)
        val request = decodeSubscribeRequest(requireObject(obj, "request", "SubscribeFrame"))
        val capabilities = decodeCapabilities(requireObject(obj, "capabilities", "SubscribeFrame"))
        return SyncFrameHead.Subscribe(version = version, request = request, capabilities = capabilities)
    }

    private fun decodeSubscribeAck(obj: JsonObject): SyncFrameHead.SubscribeAck {
        expectExactKeys(obj, setOf("kind", "version", "sessionId", "accepted", "capabilities"), "SubscribeAckFrame")
        val version = requireInt(obj, "version", "SubscribeAckFrame", allowZero = false)
        val sessionId = requireString(obj, "sessionId", "SubscribeAckFrame")
        val accepted = decodeSubscribeAccepted(requireObject(obj, "accepted", "SubscribeAckFrame"))
        val capabilities = decodeCapabilities(requireObject(obj, "capabilities", "SubscribeAckFrame"))
        return SyncFrameHead.SubscribeAck(
            version = version,
            sessionId = sessionId,
            accepted = accepted,
            capabilities = capabilities,
        )
    }

    private fun decodeEvent(obj: JsonObject): SyncFrameHead.Event {
        expectExactKeys(obj, setOf("kind", "eventId", "payloadKind", "bodyLen"), "EventFrame")
        val eventId = requireLong(obj, "eventId", "EventFrame", min = 1L)
        val payloadKind = ClipboardPayloadKind.fromWire(requireString(obj, "payloadKind", "EventFrame"))
        val bodyLen = requireInt(obj, "bodyLen", "EventFrame", allowZero = true)
        return SyncFrameHead.Event(eventId = eventId, payloadKind = payloadKind, bodyLen = bodyLen)
    }

    private fun decodeAck(obj: JsonObject): SyncFrameHead.Ack {
        expectExactKeys(obj, setOf("kind", "ackUpTo"), "AckFrame")
        return SyncFrameHead.Ack(ackUpTo = requireLong(obj, "ackUpTo", "AckFrame", min = 0L))
    }

    private fun decodeClose(obj: JsonObject): SyncFrameHead.Close {
        expectExactKeys(
            obj = obj,
            required = setOf("kind", "closeCode"),
            optional = setOf("closeReason"),
            context = "CloseFrame",
        )
        val closeCode = SyncCloseCode.fromWire(requireString(obj, "closeCode", "CloseFrame"))
        val closeReason = optionalString(obj, "closeReason", "CloseFrame")
        return SyncFrameHead.Close(closeCode = closeCode, closeReason = closeReason)
    }

    private fun decodeSubscribeRequest(obj: JsonObject): SubscribeRequest {
        return when (val kind = requireString(obj, "kind", "SubscribeRequest")) {
            "start" -> {
                expectExactKeys(obj, setOf("kind", "sessionId"), "SubscribeStart")
                SubscribeRequest.Start(sessionId = requireString(obj, "sessionId", "SubscribeStart"))
            }

            "resume" -> {
                expectExactKeys(
                    obj,
                    setOf("kind", "sessionId", "resumeToken", "resumeAckUpTo", "replayRequirements"),
                    "SubscribeResume",
                )
                SubscribeRequest.Resume(
                    sessionId = requireString(obj, "sessionId", "SubscribeResume"),
                    resumeToken = requireString(obj, "resumeToken", "SubscribeResume"),
                    resumeAckUpTo = requireLong(obj, "resumeAckUpTo", "SubscribeResume", min = 0L),
                    replayRequirements = decodeReplayRequirements(
                        requireObject(obj, "replayRequirements", "SubscribeResume"),
                    ),
                )
            }

            else -> throw ProtocolException.Framing("Unknown SubscribeRequest.kind: '$kind'")
        }
    }

    private fun decodeSubscribeAccepted(obj: JsonObject): SubscribeAccepted {
        return when (val kind = requireString(obj, "kind", "SubscribeAccepted")) {
            "start" -> {
                expectExactKeys(obj, setOf("kind", "resumeToken"), "SubscribeAcceptedStart")
                SubscribeAccepted.Start(resumeToken = requireString(obj, "resumeToken", "SubscribeAcceptedStart"))
            }

            "resume" -> {
                expectExactKeys(obj, setOf("kind", "resumeToken", "resumeAckUpTo"), "SubscribeAcceptedResume")
                SubscribeAccepted.Resume(
                    resumeToken = requireString(obj, "resumeToken", "SubscribeAcceptedResume"),
                    resumeAckUpTo = requireLong(obj, "resumeAckUpTo", "SubscribeAcceptedResume", min = 0L),
                )
            }

            else -> throw ProtocolException.Framing("Unknown SubscribeAccepted.kind: '$kind'")
        }
    }

    private fun decodeCapabilities(obj: JsonObject): SyncCapabilities {
        expectExactKeys(obj, setOf("payloadKinds", "htmlMode", "maxBodyBytes"), "SyncCapabilities")
        return SyncCapabilities(
            payloadKinds = decodePayloadKinds(obj, "payloadKinds", "SyncCapabilities"),
            htmlMode = SyncHtmlMode.fromWire(requireString(obj, "htmlMode", "SyncCapabilities")),
            maxBodyBytes = requireInt(obj, "maxBodyBytes", "SyncCapabilities", allowZero = false),
        )
    }

    private fun decodeReplayRequirements(obj: JsonObject): ReplayRequirements {
        expectExactKeys(obj, setOf("payloadKinds", "maxBodyBytes"), "ReplayRequirements")
        return ReplayRequirements(
            payloadKinds = decodePayloadKinds(obj, "payloadKinds", "ReplayRequirements"),
            maxBodyBytes = requireInt(obj, "maxBodyBytes", "ReplayRequirements", allowZero = true),
        )
    }

    private fun decodePayloadKinds(
        obj: JsonObject,
        field: String,
        context: String,
    ): Set<ClipboardPayloadKind> {
        val array = obj[field] as? JsonArray
            ?: throw ProtocolException.Framing("$context.$field must be a JSON array")
        val result = LinkedHashSet<ClipboardPayloadKind>(array.size)
        for (element in array) {
            val primitive = element as? JsonPrimitive
            if (primitive == null || !primitive.isString) {
                throw ProtocolException.Framing("$context.$field entries must be JSON strings")
            }
            result.add(ClipboardPayloadKind.fromWire(primitive.content))
        }
        return result
    }

    private fun expectExactKeys(
        obj: JsonObject,
        required: Set<String>,
        context: String,
        optional: Set<String> = emptySet(),
    ) {
        for (key in required) {
            if (!obj.containsKey(key)) {
                throw ProtocolException.Framing("$context missing required key '$key'")
            }
        }
        for (key in obj.keys) {
            if (key !in required && key !in optional) {
                throw ProtocolException.Framing("$context contains unexpected key '$key'")
            }
        }
    }

    private fun requireObject(obj: JsonObject, key: String, context: String): JsonObject {
        return obj[key] as? JsonObject
            ?: throw ProtocolException.Framing("$context.$key must be a JSON object")
    }

    private fun requireString(obj: JsonObject, key: String, context: String): String {
        val primitive = obj[key] as? JsonPrimitive
        if (primitive == null || !primitive.isString) {
            throw ProtocolException.Framing("$context.$key must be a JSON string")
        }
        return primitive.content
    }

    private fun optionalString(obj: JsonObject, key: String, context: String): String? {
        val element = obj[key] ?: return null
        val primitive = element as? JsonPrimitive
            ?: throw ProtocolException.Framing("$context.$key must be a JSON string or null")
        if (primitive.contentOrNull == null) return null
        if (!primitive.isString) {
            throw ProtocolException.Framing("$context.$key must be a JSON string")
        }
        return primitive.content
    }

    private fun requireLong(obj: JsonObject, key: String, context: String, min: Long): Long {
        val primitive = obj[key] as? JsonPrimitive
        if (primitive == null || primitive.isString) {
            throw ProtocolException.Framing("$context.$key must be an integer")
        }
        val value = primitive.longOrNull
            ?: throw ProtocolException.Framing("$context.$key must be a valid integer")
        if (value < min) {
            throw ProtocolException.Framing("$context.$key must be >= $min, got $value")
        }
        return value
    }

    private fun requireInt(obj: JsonObject, key: String, context: String, allowZero: Boolean): Int {
        val min = if (allowZero) 0L else 1L
        val value = requireLong(obj, key, context, min)
        if (value > Int.MAX_VALUE.toLong()) {
            throw ProtocolException.Framing("$context.$key exceeds Int.MAX_VALUE: $value")
        }
        return value.toInt()
    }

    private fun readExactOrCleanEofAtBoundary(
        input: InputStream,
        count: Int,
        onProgress: () -> Unit,
    ): ByteArray? {
        val buffer = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(buffer, offset, count - offset)
            if (read < 0) {
                if (offset == 0) return null
                throw ProtocolException.Framing(
                    "Unexpected EOF while reading sync frame header length ($offset/$count bytes)",
                    EOFException(),
                )
            }
            if (read == 0) continue
            onProgress()
            offset += read
        }
        return buffer
    }

    private fun readExactWithProgress(
        input: InputStream,
        count: Int,
        onProgress: () -> Unit,
    ): ByteArray {
        val buffer = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val chunk = minOf(PROGRESS_CHUNK_BYTES, count - offset)
            val read = input.read(buffer, offset, chunk)
            if (read < 0) {
                throw ProtocolException.Framing(
                    "Unexpected EOF while reading sync frame ($offset/$count bytes)",
                    EOFException(),
                )
            }
            if (read == 0) continue
            onProgress()
            offset += read
        }
        return buffer
    }
}
