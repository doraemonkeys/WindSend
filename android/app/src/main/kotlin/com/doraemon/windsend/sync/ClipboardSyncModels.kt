package com.doraemon.windsend.sync

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.protocol.sync.ClipboardObservationSource
import com.doraemon.windsend.protocol.sync.ClipboardPayload
import com.doraemon.windsend.protocol.sync.SyncCloseCode
import com.doraemon.windsend.protocol.sync.SyncQueueRejectionKind
import com.doraemon.windsend.protocol.transfer.ConnectionMode

enum class ClipboardSyncUiPhase {
    CONNECTING,
    SUBSCRIBING,
    ACTIVE,
    RECONNECTING,
    PAUSED,
    CLOSING,
    CLOSED,
}

sealed interface SyncEventOrigin {
    data class Local(val sessionId: String, val source: ClipboardObservationSource) : SyncEventOrigin
    data class Remote(val outcome: RemoteClipboardApplyOutcome) : SyncEventOrigin
}

enum class CatchUpReceipt { PENDING, CONFIRMED, UNCONFIRMED }

enum class SyncStatusNoticeKind {
    SESSION_OPENED,
    SESSION_RESUMED,
    SESSION_ACTIVE_DIRECT,
    SESSION_ACTIVE_RELAY,
    SESSION_RECONNECTING,
    SESSION_PAUSED,
    SESSION_EXPIRED_RECOVERING,
    SESSION_CLOSED,
    OUTBOUND_REJECTED,
}

sealed interface ClipboardSyncTimelineItem {
    val id: String
    val createdAtEpochMs: Long

    data class EventItem(
        override val id: String,
        override val createdAtEpochMs: Long,
        val eventId: Long,
        val origin: SyncEventOrigin,
        val payload: ClipboardPayload?,
        val previewPlainText: String? = null,
        val hasHtml: Boolean = false,
        val isImage: Boolean = false,
        val byteSize: Int = 0,
        val imageEvictedFromMemory: Boolean = false,
    ) : ClipboardSyncTimelineItem {
        val isOutgoing: Boolean get() = origin is SyncEventOrigin.Local

        companion object {
            fun fromPayload(
                id: String,
                createdAtEpochMs: Long,
                eventId: Long,
                origin: SyncEventOrigin,
                payload: ClipboardPayload,
                byteSize: Int? = null,
            ): EventItem = when (payload) {
                is ClipboardPayload.Text -> EventItem(
                    id = id,
                    createdAtEpochMs = createdAtEpochMs,
                    eventId = eventId,
                    origin = origin,
                    payload = payload,
                    previewPlainText = payload.bundle.plainText,
                    hasHtml = !payload.bundle.html.isNullOrBlank(),
                    isImage = false,
                    byteSize = byteSize ?: payload.bundle.plainText.toByteArray().size,
                )

                is ClipboardPayload.ImagePng -> EventItem(
                    id = id,
                    createdAtEpochMs = createdAtEpochMs,
                    eventId = eventId,
                    origin = origin,
                    payload = payload,
                    isImage = true,
                    byteSize = byteSize ?: payload.byteSize,
                )
            }
        }
    }

    data class StatusItem(
        override val id: String,
        override val createdAtEpochMs: Long,
        val kind: SyncStatusNoticeKind,
        val closeCode: SyncCloseCode? = null,
        val errorKind: DiagnosticErrorKind? = null,
        val rejectionKind: SyncQueueRejectionKind? = null,
        val detail: String? = null,
        val diagnosticOpId: String? = null,
    ) : ClipboardSyncTimelineItem
}

data class ClipboardSyncUiState(
    val deviceId: String,
    val deviceName: String,
    val deviceAuthority: String,
    val sessionId: String = "",
    val phase: ClipboardSyncUiPhase = ClipboardSyncUiPhase.CONNECTING,
    val transportMode: ConnectionMode? = null,
    val outboundAckUpTo: Long = 0L,
    val inboundAckUpTo: Long = 0L,
    val pendingOutboundCount: Int = 0,
    val reconnectAttempt: Int = 0,
    val closeCode: SyncCloseCode? = null,
    val lastErrorKind: DiagnosticErrorKind? = null,
    val lastErrorMessage: String? = null,
    val lastDiagnosticOpId: String? = null,
    val timeline: List<ClipboardSyncTimelineItem> = emptyList(),
) {
    val isPausedByUser: Boolean get() = phase == ClipboardSyncUiPhase.PAUSED
    val isRunning: Boolean get() = !isPausedByUser && phase != ClipboardSyncUiPhase.CLOSED

    val canReconnectNow: Boolean
        get() = phase == ClipboardSyncUiPhase.RECONNECTING || phase == ClipboardSyncUiPhase.CLOSED

    fun catchUpReceipt(item: ClipboardSyncTimelineItem.EventItem): CatchUpReceipt? {
        val local = item.origin as? SyncEventOrigin.Local ?: return null
        // A fresh session restarts event IDs at one. Its ACK cannot describe an earlier session.
        if (local.source != ClipboardObservationSource.FOREGROUND_CATCH_UP || local.sessionId != sessionId) return null
        return when {
            item.eventId <= outboundAckUpTo -> CatchUpReceipt.CONFIRMED
            !isRunning -> CatchUpReceipt.UNCONFIRMED
            else -> CatchUpReceipt.PENDING
        }
    }
}

sealed interface ManualTextSendOutcome {
    data class Sent(val mirroredToLocalClipboard: Boolean = true) : ManualTextSendOutcome
    data object Empty : ManualTextSendOutcome
    data object SessionNotRunning : ManualTextSendOutcome
    data class Rejected(val kind: SyncQueueRejectionKind) : ManualTextSendOutcome
}

sealed interface ManualClipboardPushOutcome {
    data object SentText : ManualClipboardPushOutcome
    data object SentImage : ManualClipboardPushOutcome
    data object Empty : ManualClipboardPushOutcome
    data object UnsupportedContent : ManualClipboardPushOutcome
    data object SessionNotRunning : ManualClipboardPushOutcome
    data class ImageTooLarge(val maxBytes: Int) : ManualClipboardPushOutcome
    data class Rejected(val kind: SyncQueueRejectionKind) : ManualClipboardPushOutcome
    data class Failed(val message: String?) : ManualClipboardPushOutcome
}

internal object ClipboardSyncTimelinePolicy {
    const val MAX_TIMELINE_ITEMS: Int = 200
    const val MAX_RETAINED_IMAGE_BYTES: Int = 24 * 1024 * 1024

    /**
     * Appends [item] while enforcing both item-count and in-memory PNG byte budgets so marathon
     * screenshot sync sessions never trigger OutOfMemoryError.
     */
    fun appendBounded(
        current: List<ClipboardSyncTimelineItem>,
        item: ClipboardSyncTimelineItem,
        maxItems: Int = MAX_TIMELINE_ITEMS,
        maxImageBytes: Int = MAX_RETAINED_IMAGE_BYTES,
    ): List<ClipboardSyncTimelineItem> {
        val next = ArrayList<ClipboardSyncTimelineItem>(minOf(current.size + 1, maxItems))
        val dropCount = (current.size + 1 - maxItems).coerceAtLeast(0)
        for (i in dropCount until current.size) {
            next.add(current[i])
        }
        next.add(item)

        var retainedImageBytes = 0
        for (entry in next) {
            if (entry is ClipboardSyncTimelineItem.EventItem &&
                entry.payload is ClipboardPayload.ImagePng
            ) {
                retainedImageBytes += entry.payload.byteSize
            }
        }
        if (retainedImageBytes <= maxImageBytes) {
            return next
        }

        // Evict raw PNG bytes from oldest image items while keeping their timeline card & metadata.
        for (idx in next.indices) {
            if (retainedImageBytes <= maxImageBytes) break
            val entry = next[idx]
            if (entry is ClipboardSyncTimelineItem.EventItem &&
                entry.payload is ClipboardPayload.ImagePng &&
                idx != next.lastIndex
            ) {
                retainedImageBytes -= entry.payload.byteSize
                next[idx] = entry.copy(
                    payload = null,
                    imageEvictedFromMemory = true,
                )
            }
        }
        return next
    }
}
