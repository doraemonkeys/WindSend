package com.doraemon.windsend.transfer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.doraemon.windsend.R

internal object TransferProgressNotification {
    const val NOTIFICATION_ID = 1001
    private const val CHANNEL_ID = "windsend_transfers"
    private const val PROGRESS_MAX = 1000
    private const val REQUEST_OPEN_APP = 2001

    // Only promoted transfers need the channel. Avoid NotificationManager IPC on cold start.
    private fun ensureChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.transfer_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.transfer_notification_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    fun build(
        context: Context,
        activeTransfers: Collection<ActiveTransferState>,
        openApp: Intent,
    ): Notification {
        ensureChannel(context)
        val openAppIntent = PendingIntent.getActivity(
            context,
            REQUEST_OPEN_APP,
            openApp,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val primary = activeTransfers.firstOrNull()
        val multipleTransfers = activeTransfers.size > 1
        val title = when {
            multipleTransfers -> context.resources.getQuantityString(
                R.plurals.transfer_notification_title_multi,
                activeTransfers.size,
                activeTransfers.size,
            )

            primary?.startKind == TransferStartKind.CLIPBOARD_REQUEST && primary.deviceName != null -> primary.deviceName
            primary?.deviceName == null -> context.getString(R.string.transfer_notification_title_generic)
            primary.direction == TransferDirection.DOWNLOAD -> context.getString(
                R.string.transfer_notification_downloading_from,
                primary.deviceName,
            )

            else -> context.getString(
                R.string.transfer_notification_uploading_to,
                primary.deviceName,
            )
        }

        val totalBytes = activeTransfers.sumOf { it.totalBytes }
        val transferredBytes = activeTransfers.sumOf { it.transferredBytes }
        val totalSpeed = activeTransfers.sumOf { it.bytesPerSecond }
        val allPreparing = activeTransfers.isEmpty() || activeTransfers.all { it.phase == TransferPhase.PREPARING }
        val fraction = when {
            allPreparing -> null
            totalBytes > 0L -> (transferredBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
            else -> primary?.progressFraction
        }

        val contentText = when {
            primary == null || allPreparing && multipleTransfers -> context.getString(R.string.transfer_preparing_generic)
            allPreparing -> context.getString(primary.preparationLabel)
            else -> buildString {
                if (primary.currentFileName.isNotBlank()) {
                    append(primary.currentFileName)
                }
                if (fraction != null) {
                    if (isNotEmpty()) append(" · ")
                    append("${TransferFormatting.formatPercent(fraction)}%")
                }
                if (totalSpeed > 0L) {
                    if (isNotEmpty()) append(" · ")
                    append(TransferFormatting.formatSpeed(totalSpeed))
                }
            }
        }

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_devices)
            .setContentTitle(title)
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            // Short transfers never start FGS at all; once promoted, show live progress immediately.
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openAppIntent)

        NotificationCancelTarget.snapshot(activeTransfers)?.let { target ->
            val count = target.transferIds.size
            val label = if (count == 1) {
                context.getString(R.string.common_cancel)
            } else {
                context.resources.getQuantityString(R.plurals.transfer_notification_cancel_count, count, count)
            }
            builder.addAction(0, label, TransferCancelReceiver.pendingIntent(context, target))
        }

        if (fraction != null) {
            builder.setProgress(PROGRESS_MAX, (fraction * PROGRESS_MAX).toInt().coerceIn(0, PROGRESS_MAX), false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }
}
