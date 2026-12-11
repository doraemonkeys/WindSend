package com.doraemon.windsend.transfer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.doraemon.windsend.MainActivity
import com.doraemon.windsend.R

/**
 * Builds low-noise ongoing progress notifications for [TransferForegroundService].
 *
 * Notification channel creation stays lazy (only when an actual file transfer starts) so cold
 * startup pays zero NotificationManager IPC cost.
 */
object TransferNotificationManager {
    const val CHANNEL_ID: String = "windsend_transfers"
    const val NOTIFICATION_ID: Int = 1001

    private const val PROGRESS_MAX: Int = 1000
    private const val REQUEST_OPEN_APP: Int = 2001
    private const val REQUEST_CANCEL_ALL: Int = 2002

    fun ensureChannel(context: Context) {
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

    fun buildOngoingNotification(
        context: Context,
        activeTransfers: Collection<ActiveTransferState>,
    ): Notification {
        ensureChannel(context)

        val openAppIntent = PendingIntent.getActivity(
            context,
            REQUEST_OPEN_APP,
            Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val cancelIntent = PendingIntent.getService(
            context,
            REQUEST_CANCEL_ALL,
            Intent(context, TransferForegroundService::class.java).apply {
                action = TransferForegroundService.ACTION_CANCEL_ALL
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val primary = activeTransfers.firstOrNull()
        val title = when {
            primary == null -> context.getString(R.string.transfer_notification_title_generic)
            activeTransfers.size > 1 -> context.resources.getQuantityString(
                R.plurals.transfer_notification_title_multi,
                activeTransfers.size,
                activeTransfers.size,
            )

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
            primary == null || allPreparing -> context.getString(R.string.transfer_preparing)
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
            .setContentIntent(openAppIntent)
            .addAction(0, context.getString(R.string.common_cancel), cancelIntent)

        if (fraction != null) {
            builder.setProgress(PROGRESS_MAX, (fraction * PROGRESS_MAX).toInt().coerceIn(0, PROGRESS_MAX), false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }
}
