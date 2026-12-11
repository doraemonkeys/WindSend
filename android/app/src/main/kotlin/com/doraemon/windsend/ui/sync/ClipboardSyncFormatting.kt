package com.doraemon.windsend.ui.sync

import android.content.res.Resources
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.doraemon.windsend.R
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.sync.ClipboardObservationSource
import com.doraemon.windsend.protocol.sync.SyncCloseCode
import com.doraemon.windsend.protocol.sync.SyncQueueRejectionKind
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.sync.ClipboardSyncTimelineItem
import com.doraemon.windsend.sync.ClipboardSyncUiPhase
import com.doraemon.windsend.sync.ManualClipboardPushOutcome
import com.doraemon.windsend.sync.SyncStatusNoticeKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object ClipboardSyncFormatting {
    private const val BYTES_PER_KIB = 1024.0
    private const val BYTES_PER_MIB = 1024 * 1024

    fun formatPhaseLabel(
        resources: Resources,
        phase: ClipboardSyncUiPhase,
        transportMode: ConnectionMode?,
    ): String {
        return when (phase) {
            ClipboardSyncUiPhase.CONNECTING -> resources.getString(R.string.sync_phase_connecting)
            ClipboardSyncUiPhase.SUBSCRIBING -> resources.getString(R.string.sync_phase_subscribing)
            ClipboardSyncUiPhase.ACTIVE -> if (transportMode == ConnectionMode.RELAY) {
                resources.getString(R.string.sync_phase_active_relay)
            } else {
                resources.getString(R.string.sync_phase_active_direct)
            }

            ClipboardSyncUiPhase.RECONNECTING -> resources.getString(R.string.sync_phase_reconnecting)
            ClipboardSyncUiPhase.PAUSED -> resources.getString(R.string.sync_phase_paused)
            ClipboardSyncUiPhase.CLOSING -> resources.getString(R.string.sync_phase_closing)
            ClipboardSyncUiPhase.CLOSED -> resources.getString(R.string.sync_phase_closed)
        }
    }

    fun formatSourceLabel(
        resources: Resources,
        source: ClipboardObservationSource?,
        isOutgoing: Boolean,
    ): String {
        if (!isOutgoing) {
            return resources.getString(R.string.sync_source_remote)
        }
        return when (source) {
            ClipboardObservationSource.FOREGROUND_WATCHER -> resources.getString(R.string.sync_source_watcher)
            ClipboardObservationSource.MANUAL_INPUT -> resources.getString(R.string.sync_source_manual_input)
            ClipboardObservationSource.MANUAL_CLIPBOARD_PUSH -> resources.getString(R.string.sync_source_current_clipboard)
            ClipboardObservationSource.FOREGROUND_CATCH_UP -> resources.getString(R.string.sync_source_catch_up)
            null -> resources.getString(R.string.sync_source_watcher)
        }
    }

    fun formatStatusNotice(
        resources: Resources,
        item: ClipboardSyncTimelineItem.StatusItem,
        deviceName: String,
    ): String {
        return when (item.kind) {
            SyncStatusNoticeKind.SESSION_OPENED -> resources.getString(R.string.sync_notice_opened, deviceName)
            SyncStatusNoticeKind.SESSION_RESUMED -> resources.getString(R.string.sync_notice_resumed)
            SyncStatusNoticeKind.SESSION_ACTIVE_DIRECT -> resources.getString(R.string.sync_notice_active_direct)
            SyncStatusNoticeKind.SESSION_ACTIVE_RELAY -> resources.getString(R.string.sync_notice_active_relay)
            SyncStatusNoticeKind.SESSION_PAUSED -> resources.getString(R.string.sync_notice_paused)
            SyncStatusNoticeKind.SESSION_EXPIRED_RECOVERING -> resources.getString(R.string.sync_notice_expired_recovering)
            SyncStatusNoticeKind.FOREGROUND_CATCH_UP_CAPTURED -> resources.getString(R.string.sync_notice_catch_up_captured)
            SyncStatusNoticeKind.OUTBOUND_REJECTED -> formatRejection(resources, item.rejectionKind)

            SyncStatusNoticeKind.SESSION_RECONNECTING -> {
                val reason = resolveReason(resources, item.closeCode, item.errorKind, item.detail)
                if (reason != null) {
                    resources.getString(R.string.sync_notice_reconnecting_detail, reason)
                } else {
                    resources.getString(R.string.sync_notice_reconnecting)
                }
            }

            SyncStatusNoticeKind.SESSION_CLOSED -> {
                val reason = resolveReason(resources, item.closeCode, item.errorKind, item.detail)
                if (reason != null) {
                    resources.getString(R.string.sync_notice_closed_detail, reason)
                } else {
                    resources.getString(R.string.sync_notice_closed)
                }
            }
        }
    }

    fun formatManualPushFeedback(
        resources: Resources,
        outcome: ManualClipboardPushOutcome,
    ): Pair<String, Boolean> {
        return when (outcome) {
            ManualClipboardPushOutcome.SentText -> resources.getString(R.string.sync_push_clipboard_sent_text) to false
            ManualClipboardPushOutcome.SentImage -> resources.getString(R.string.sync_push_clipboard_sent_image) to false
            ManualClipboardPushOutcome.Empty -> resources.getString(R.string.device_push_empty_clipboard) to false
            ManualClipboardPushOutcome.UnsupportedContent -> resources.getString(R.string.sync_push_clipboard_unsupported) to true
            ManualClipboardPushOutcome.SessionNotRunning -> resources.getString(R.string.sync_session_not_running) to true
            is ManualClipboardPushOutcome.ImageTooLarge -> {
                val maxMiB = (outcome.maxBytes / BYTES_PER_MIB).coerceAtLeast(1)
                resources.getString(R.string.err_clipboard_image_too_large, maxMiB) to true
            }

            is ManualClipboardPushOutcome.Rejected -> formatRejection(resources, outcome.kind) to true
            is ManualClipboardPushOutcome.Failed -> resources.getString(R.string.sync_push_clipboard_failed) to true
        }
    }

    fun formatCloseCode(resources: Resources, code: SyncCloseCode): String {
        val resId = when (code) {
            SyncCloseCode.NORMAL -> R.string.sync_close_normal
            SyncCloseCode.USER_STOPPED -> R.string.sync_close_user_stopped
            SyncCloseCode.SESSION_REPLACED -> R.string.sync_close_session_replaced
            SyncCloseCode.SESSION_EXPIRED -> R.string.sync_close_session_expired
            SyncCloseCode.RESUME_REJECTED -> R.string.sync_close_resume_rejected
            SyncCloseCode.SERVER_SHUTDOWN -> R.string.sync_close_server_shutdown
            SyncCloseCode.PROTOCOL_ERROR -> R.string.sync_close_protocol_error
            SyncCloseCode.UNSUPPORTED_VERSION -> R.string.sync_close_unsupported_version
            SyncCloseCode.UNSUPPORTED_CAPABILITIES -> R.string.sync_close_unsupported_capabilities
        }
        return resources.getString(resId)
    }

    fun formatRejection(resources: Resources, kind: SyncQueueRejectionKind?): String {
        val resId = when (kind) {
            SyncQueueRejectionKind.UNSUPPORTED_PAYLOAD_KIND -> R.string.sync_reject_unsupported_kind
            SyncQueueRejectionKind.PAYLOAD_TOO_LARGE -> R.string.sync_reject_too_large
            SyncQueueRejectionKind.PENDING_EVENT_LIMIT_EXCEEDED,
            SyncQueueRejectionKind.PENDING_BYTES_LIMIT_EXCEEDED,
            SyncQueueRejectionKind.PENDING_IMAGE_BYTES_LIMIT_EXCEEDED,
            -> R.string.sync_reject_queue_full

            null -> R.string.sync_reject_generic
        }
        return resources.getString(resId)
    }

    fun formatImageSizeKb(resources: Resources, byteSize: Int): String {
        val locale = resources.configuration.locales[0] ?: Locale.getDefault()
        val kb = byteSize.toDouble() / BYTES_PER_KIB
        return resources.getString(R.string.sync_png_size_kb, String.format(locale, "%.1f", kb))
    }

    fun formatClockTime(resources: Resources, epochMs: Long): String {
        val locale = resources.configuration.locales[0] ?: Locale.getDefault()
        val formatter = DateTimeFormatter.ofPattern("HH:mm", locale)
            .withZone(ZoneId.systemDefault())
        return formatter.format(Instant.ofEpochMilli(epochMs))
    }

    private fun resolveReason(
        resources: Resources,
        closeCode: SyncCloseCode?,
        errorKind: com.doraemon.windsend.diagnostics.DiagnosticErrorKind?,
        detail: String?,
    ): String? {
        if (closeCode != null) {
            return formatCloseCode(resources, closeCode)
        }
        if (detail != null && detail.contains("unknown action", ignoreCase = true)) {
            return resources.getString(R.string.sync_err_desktop_upgrade_required)
        }
        if (errorKind != null) {
            return UserErrorMessageMapper.formatErrorKind(resources, errorKind)
        }
        return detail?.takeIf { it.isNotBlank() }
    }
}

/**
 * Decodes PNG bytes off the main thread with bounded pixel dimensions so chat timeline scrolling
 * stays 60–120fps even with multi-megabyte desktop screenshots.
 */
internal suspend fun decodeSyncImageBitmap(
    pngBytes: ByteArray,
    maxDimensionPx: Int,
): ImageBitmap? = withContext(Dispatchers.Default) {
    if (pngBytes.isEmpty()) return@withContext null
    runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        var sample = 1
        while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > maxDimensionPx) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, opts)?.asImageBitmap()
    }.getOrNull()
}
