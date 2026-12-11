package com.doraemon.windsend.protocol.sync

import com.doraemon.windsend.protocol.ProtocolException

/**
 * Wire protocol models for `subscribeClipboard` v1, mirroring `windSend-rs/src/sync/sync_frame.rs`.
 */
object SyncProtocolConstants {
    const val FRAME_VERSION: Int = 1
    const val DEFAULT_MAX_BODY_BYTES: Int = 8 * 1024 * 1024
    const val MAX_FRAME_HEAD_BYTES: Int = 16 * 1024
}

enum class SyncHtmlMode(val wireName: String) {
    FULL("full"),
    PLAIN_TEXT_FALLBACK("plainTextFallback"),
    ;

    fun intersect(other: SyncHtmlMode): SyncHtmlMode {
        return if (this == FULL && other == FULL) FULL else PLAIN_TEXT_FALLBACK
    }

    companion object {
        private val byWireName = entries.associateBy(SyncHtmlMode::wireName)

        fun fromWire(value: String): SyncHtmlMode {
            return byWireName[value]
                ?: throw ProtocolException.Framing("Unknown htmlMode: '$value'")
        }
    }
}

enum class SyncCloseCode(
    val wireName: String,
    /**
     * When true, the existing `sessionId` cannot resume automatically over the same session state.
     */
    val preventsAutomaticResume: Boolean,
    /**
     * When true, a higher-level UI controller may recover by opening a brand-new `sessionId`
     * (for example after the 120s detached TTL expires while the app was backgrounded).
     */
    val allowsFreshSessionRecovery: Boolean,
) {
    NORMAL("normal", preventsAutomaticResume = false, allowsFreshSessionRecovery = false),
    USER_STOPPED("userStopped", preventsAutomaticResume = true, allowsFreshSessionRecovery = false),
    SESSION_REPLACED("sessionReplaced", preventsAutomaticResume = false, allowsFreshSessionRecovery = false),
    SESSION_EXPIRED("sessionExpired", preventsAutomaticResume = true, allowsFreshSessionRecovery = true),
    RESUME_REJECTED("resumeRejected", preventsAutomaticResume = true, allowsFreshSessionRecovery = true),
    SERVER_SHUTDOWN("serverShutdown", preventsAutomaticResume = false, allowsFreshSessionRecovery = false),
    PROTOCOL_ERROR("protocolError", preventsAutomaticResume = true, allowsFreshSessionRecovery = false),
    UNSUPPORTED_VERSION("unsupportedVersion", preventsAutomaticResume = true, allowsFreshSessionRecovery = false),
    UNSUPPORTED_CAPABILITIES("unsupportedCapabilities", preventsAutomaticResume = true, allowsFreshSessionRecovery = false),
    ;

    companion object {
        private val byWireName = entries.associateBy(SyncCloseCode::wireName)

        fun fromWire(value: String): SyncCloseCode {
            return byWireName[value]
                ?: throw ProtocolException.Framing("Unknown closeCode: '$value'")
        }
    }
}

data class SyncCapabilities(
    val payloadKinds: Set<ClipboardPayloadKind>,
    val htmlMode: SyncHtmlMode,
    val maxBodyBytes: Int,
) {
    init {
        require(maxBodyBytes > 0) { "maxBodyBytes must be positive, got $maxBodyBytes" }
    }

    fun intersect(other: SyncCapabilities): SyncCapabilities {
        return SyncCapabilities(
            payloadKinds = payloadKinds.intersect(other.payloadKinds),
            htmlMode = htmlMode.intersect(other.htmlMode),
            maxBodyBytes = minOf(maxBodyBytes, other.maxBodyBytes),
        )
    }

    fun supportsPayloadKind(kind: ClipboardPayloadKind): Boolean = kind in payloadKinds

    fun meetsMinimumRequirements(): Boolean {
        return maxBodyBytes > 0 && supportsPayloadKind(ClipboardPayloadKind.TEXT_BUNDLE)
    }

    fun coversReplayRequirements(requirements: ReplayRequirements): Boolean {
        return requirements.isCoveredBy(this)
    }

    companion object {
        fun defaultV1(
            htmlMode: SyncHtmlMode = SyncHtmlMode.FULL,
            maxBodyBytes: Int = SyncProtocolConstants.DEFAULT_MAX_BODY_BYTES,
        ): SyncCapabilities {
            return SyncCapabilities(
                payloadKinds = setOf(ClipboardPayloadKind.TEXT_BUNDLE, ClipboardPayloadKind.IMAGE_PNG),
                htmlMode = htmlMode,
                maxBodyBytes = maxBodyBytes,
            )
        }
    }
}

data class ReplayRequirements(
    val payloadKinds: Set<ClipboardPayloadKind>,
    val maxBodyBytes: Int,
) {
    init {
        require(maxBodyBytes >= 0) { "maxBodyBytes must be non-negative, got $maxBodyBytes" }
    }

    val isEmpty: Boolean
        get() = payloadKinds.isEmpty() && maxBodyBytes == 0

    fun isCoveredBy(capabilities: SyncCapabilities): Boolean {
        return payloadKinds.all { capabilities.supportsPayloadKind(it) } &&
            maxBodyBytes <= capabilities.maxBodyBytes
    }

    companion object {
        val Empty: ReplayRequirements = ReplayRequirements(
            payloadKinds = emptySet(),
            maxBodyBytes = 0,
        )
    }
}

sealed interface SubscribeRequest {
    val sessionId: String

    data class Start(
        override val sessionId: String,
    ) : SubscribeRequest

    data class Resume(
        override val sessionId: String,
        val resumeToken: String,
        val resumeAckUpTo: Long,
        val replayRequirements: ReplayRequirements,
    ) : SubscribeRequest {
        init {
            require(resumeAckUpTo >= 0L) { "resumeAckUpTo must be non-negative, got $resumeAckUpTo" }
        }
    }
}

sealed interface SubscribeAccepted {
    val resumeToken: String

    data class Start(
        override val resumeToken: String,
    ) : SubscribeAccepted

    data class Resume(
        override val resumeToken: String,
        val resumeAckUpTo: Long,
    ) : SubscribeAccepted {
        init {
            require(resumeAckUpTo >= 0L) { "resumeAckUpTo must be non-negative, got $resumeAckUpTo" }
        }
    }
}

sealed interface SyncFrameHead {
    val wireKind: String
    val bodyLen: Int get() = 0

    data class Subscribe(
        val version: Int = SyncProtocolConstants.FRAME_VERSION,
        val request: SubscribeRequest,
        val capabilities: SyncCapabilities,
    ) : SyncFrameHead {
        override val wireKind: String = KIND_SUBSCRIBE
    }

    data class SubscribeAck(
        val version: Int = SyncProtocolConstants.FRAME_VERSION,
        val sessionId: String,
        val accepted: SubscribeAccepted,
        val capabilities: SyncCapabilities,
    ) : SyncFrameHead {
        override val wireKind: String = KIND_SUBSCRIBE_ACK
    }

    data class Event(
        val eventId: Long,
        val payloadKind: ClipboardPayloadKind,
        override val bodyLen: Int,
    ) : SyncFrameHead {
        init {
            require(eventId >= 1L) { "eventId must be >= 1, got $eventId" }
            require(bodyLen >= 0) { "bodyLen must be non-negative, got $bodyLen" }
        }

        override val wireKind: String = KIND_EVENT
    }

    data class Ack(
        val ackUpTo: Long,
    ) : SyncFrameHead {
        init {
            require(ackUpTo >= 0L) { "ackUpTo must be non-negative, got $ackUpTo" }
        }

        override val wireKind: String = KIND_ACK
    }

    data object Heartbeat : SyncFrameHead {
        override val wireKind: String = KIND_HEARTBEAT
    }

    data object HeartbeatAck : SyncFrameHead {
        override val wireKind: String = KIND_HEARTBEAT_ACK
    }

    data class Close(
        val closeCode: SyncCloseCode,
        val closeReason: String? = null,
    ) : SyncFrameHead {
        override val wireKind: String = KIND_CLOSE
    }

    companion object {
        const val KIND_SUBSCRIBE: String = "subscribe"
        const val KIND_SUBSCRIBE_ACK: String = "subscribeAck"
        const val KIND_EVENT: String = "event"
        const val KIND_ACK: String = "ack"
        const val KIND_HEARTBEAT: String = "heartbeat"
        const val KIND_HEARTBEAT_ACK: String = "heartbeatAck"
        const val KIND_CLOSE: String = "close"
    }
}

class SyncFrame(
    val head: SyncFrameHead,
    body: ByteArray = EMPTY_BYTES,
) {
    val body: ByteArray = if (body.isEmpty()) EMPTY_BYTES else body.copyOf()

    init {
        if (this.body.size != head.bodyLen) {
            throw ProtocolException.Framing(
                "SyncFrame body length mismatch for ${head.wireKind}: " +
                    "declared ${head.bodyLen}, actual ${this.body.size}",
            )
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SyncFrame) return false
        return head == other.head && body.contentEquals(other.body)
    }

    override fun hashCode(): Int = 31 * head.hashCode() + body.contentHashCode()

    override fun toString(): String = "SyncFrame(head=$head, bodySize=${body.size})"

    companion object {
        private val EMPTY_BYTES = ByteArray(0)

        fun headOnly(head: SyncFrameHead): SyncFrame = SyncFrame(head, EMPTY_BYTES)
    }
}
