package com.doraemon.windsend.protocol.sync

import com.doraemon.windsend.protocol.ProtocolException

enum class SyncQueueRejectionKind {
    UNSUPPORTED_PAYLOAD_KIND,
    PAYLOAD_TOO_LARGE,
    PENDING_EVENT_LIMIT_EXCEEDED,
    PENDING_BYTES_LIMIT_EXCEEDED,
    PENDING_IMAGE_BYTES_LIMIT_EXCEEDED,
}

data class SyncQueueLimits(
    val maxPendingEvents: Int = DEFAULT_MAX_PENDING_EVENTS,
    val maxPendingBytes: Int = DEFAULT_MAX_PENDING_BYTES,
    val maxPendingImageBytes: Int = DEFAULT_MAX_PENDING_IMAGE_BYTES,
) {
    init {
        require(maxPendingEvents > 0) { "maxPendingEvents must be > 0" }
        require(maxPendingBytes > 0) { "maxPendingBytes must be > 0" }
        require(maxPendingImageBytes > 0) { "maxPendingImageBytes must be > 0" }
    }

    companion object {
        const val DEFAULT_MAX_PENDING_EVENTS: Int = 100
        const val DEFAULT_MAX_PENDING_BYTES: Int = 32 * 1024 * 1024
        const val DEFAULT_MAX_PENDING_IMAGE_BYTES: Int = 20 * 1024 * 1024
    }
}

class SyncOutboundEntry(
    val sessionId: String,
    val eventId: Long,
    val payload: ClipboardPayload,
    val fingerprint: ClipboardFingerprint,
    val source: ClipboardObservationSource,
    val createdAtEpochMs: Long,
    bodyBytes: ByteArray,
) {
    val bodyBytes: ByteArray = bodyBytes.copyOf()
    val payloadKind: ClipboardPayloadKind get() = payload.kind
    val bodyLength: Int get() = bodyBytes.size
    val isImage: Boolean get() = payloadKind == ClipboardPayloadKind.IMAGE_PNG

    fun toEventFrame(): SyncFrame {
        return SyncFrame(
            head = SyncFrameHead.Event(
                eventId = eventId,
                payloadKind = payloadKind,
                bodyLen = bodyLength,
            ),
            body = bodyBytes,
        )
    }
}

sealed interface SyncQueueEnqueueResult {
    data class Accepted(val entry: SyncOutboundEntry) : SyncQueueEnqueueResult
    data class Rejected(val kind: SyncQueueRejectionKind, val message: String) : SyncQueueEnqueueResult
}

/**
 * Bounded per-session unacknowledged outbound replay queue matching `windSend-rs/src/sync/session_state.rs`.
 */
class SyncOutboundQueue(
    val sessionId: String,
    private val limits: SyncQueueLimits = SyncQueueLimits(),
) {
    private val pending = ArrayDeque<SyncOutboundEntry>()
    private var nextEventId: Long = 1L
    private var ackedUpTo: Long = 0L
    private var totalBytes: Int = 0
    private var imageBytes: Int = 0

    @Synchronized
    fun ackUpTo(): Long = ackedUpTo

    @Synchronized
    fun lastAssignedEventId(): Long = (nextEventId - 1L).coerceAtLeast(0L)

    @Synchronized
    fun pendingCount(): Int = pending.size

    @Synchronized
    fun pendingBytes(): Int = totalBytes

    @Synchronized
    fun pendingImageBytes(): Int = imageBytes

    @Synchronized
    fun replayRequirements(): ReplayRequirements {
        if (pending.isEmpty()) return ReplayRequirements.Empty
        val kinds = LinkedHashSet<ClipboardPayloadKind>(2)
        var maxBytes = 0
        for (entry in pending) {
            kinds.add(entry.payloadKind)
            if (entry.bodyLength > maxBytes) {
                maxBytes = entry.bodyLength
            }
        }
        return ReplayRequirements(payloadKinds = kinds, maxBodyBytes = maxBytes)
    }

    @Synchronized
    fun enqueue(
        snapshot: ClipboardSnapshot,
        capabilities: SyncCapabilities,
    ): SyncQueueEnqueueResult {
        val kind = snapshot.payload.kind
        if (!capabilities.supportsPayloadKind(kind)) {
            return SyncQueueEnqueueResult.Rejected(
                kind = SyncQueueRejectionKind.UNSUPPORTED_PAYLOAD_KIND,
                message = "Negotiated capabilities do not support ${kind.wireName}",
            )
        }

        val encoded = ClipboardPayloadCodec.encodeBody(snapshot.payload)
        if (encoded.size > capabilities.maxBodyBytes) {
            return SyncQueueEnqueueResult.Rejected(
                kind = SyncQueueRejectionKind.PAYLOAD_TOO_LARGE,
                message = "Payload size ${encoded.size} exceeds negotiated maxBodyBytes ${capabilities.maxBodyBytes}",
            )
        }

        if (pending.size >= limits.maxPendingEvents) {
            return SyncQueueEnqueueResult.Rejected(
                kind = SyncQueueRejectionKind.PENDING_EVENT_LIMIT_EXCEEDED,
                message = "Unacknowledged outbound queue reached limit (${limits.maxPendingEvents})",
            )
        }

        val projectedTotal = totalBytes + encoded.size
        if (projectedTotal > limits.maxPendingBytes) {
            return SyncQueueEnqueueResult.Rejected(
                kind = SyncQueueRejectionKind.PENDING_BYTES_LIMIT_EXCEEDED,
                message = "Unacknowledged outbound bytes would exceed ${limits.maxPendingBytes}",
            )
        }

        val projectedImages = if (kind == ClipboardPayloadKind.IMAGE_PNG) {
            imageBytes + encoded.size
        } else {
            imageBytes
        }
        if (projectedImages > limits.maxPendingImageBytes) {
            return SyncQueueEnqueueResult.Rejected(
                kind = SyncQueueRejectionKind.PENDING_IMAGE_BYTES_LIMIT_EXCEEDED,
                message = "Unacknowledged outbound image bytes would exceed ${limits.maxPendingImageBytes}",
            )
        }

        val entry = SyncOutboundEntry(
            sessionId = sessionId,
            eventId = nextEventId,
            payload = snapshot.payload,
            fingerprint = snapshot.fingerprint,
            source = snapshot.source,
            createdAtEpochMs = snapshot.observedAtEpochMs,
            bodyBytes = encoded,
        )
        nextEventId += 1L
        pending.addLast(entry)
        totalBytes = projectedTotal
        imageBytes = projectedImages
        return SyncQueueEnqueueResult.Accepted(entry)
    }

    @Synchronized
    fun pruneAckedUpTo(ackUpTo: Long): Boolean {
        val lastAssigned = lastAssignedEventId()
        if (ackUpTo > lastAssigned) {
            throw ProtocolException.Framing(
                "Peer ackUpTo ($ackUpTo) exceeds largest assigned outbound event ($lastAssigned)",
            )
        }
        if (ackUpTo <= ackedUpTo) return false
        ackedUpTo = ackUpTo
        var removedAny = false
        while (pending.isNotEmpty() && pending.first().eventId <= ackUpTo) {
            val removed = pending.removeFirst()
            totalBytes = (totalBytes - removed.bodyLength).coerceAtLeast(0)
            if (removed.isImage) {
                imageBytes = (imageBytes - removed.bodyLength).coerceAtLeast(0)
            }
            removedAny = true
        }
        return removedAny
    }

    @Synchronized
    fun pendingEntriesAfter(lastSentEventId: Long): List<SyncOutboundEntry> {
        if (pending.isEmpty()) return emptyList()
        return pending.filter { it.eventId > lastSentEventId }
    }
}
