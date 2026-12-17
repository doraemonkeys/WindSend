package com.doraemon.windsend.feedback

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.doraemon.windsend.R
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.putFailureDetails
import com.doraemon.windsend.io.SaveDirectoryConfig
import com.doraemon.windsend.platform.AppLanguage
import com.doraemon.windsend.platform.AppLocaleManager
import com.doraemon.windsend.platform.UserErrorMessage
import com.doraemon.windsend.transfer.TransferCompletionEvent
import com.doraemon.windsend.transfer.TransferOutcome
import java.util.concurrent.atomic.AtomicInteger

internal enum class NotificationPostResult {
    // Android accepting a notification doesn't establish that the user saw it.
    POSTED,
    NOTIFICATIONS_DISABLED,
    CHANNEL_UNAVAILABLE,
    NO_CONTENT,
    FAILED,
}

internal class CompletionNotificationPublisher(
    private val applicationContext: Context,
    private val diagnostics: DiagnosticRecorder,
    private val intentFor: (NotificationTarget) -> Intent,
) {
    // Notification and PendingIntent slots must advance together across all sources.
    // Otherwise a new clipboard result could redirect an earlier file notification.
    private val sequence = AtomicInteger()

    fun post(completion: AppCompletion, directories: SaveDirectoryConfig, language: AppLanguage): NotificationPostResult =
        when (completion) {
            is AppCompletion.Files -> postTransfer(completion.event, directories, language)
            is AppCompletion.Clipboard -> publish(language, completion.opId, null, completion::notification)
        }

    fun postTransfer(
        event: TransferCompletionEvent,
        directories: SaveDirectoryConfig,
        language: AppLanguage,
        companionFailure: UserErrorMessage? = null,
    ): NotificationPostResult {
        val outcome = event.outcome
        if (outcome is TransferOutcome.Cancelled) return NotificationPostResult.NO_CONTENT
        return publish(language, event.opId, event.transferId.value) { resources ->
            outcome.notification(resources, directories, companionFailure)
        }
    }

    // A permission revocation or channel failure must leave delivery with the caller.
    @SuppressLint("MissingPermission")
    private inline fun publish(
        language: AppLanguage,
        opId: String,
        transferId: String?,
        describe: (Resources) -> CompletionNotification?,
    ): NotificationPostResult {
        try {
            if (!hasNotificationPermission(applicationContext)) return NotificationPostResult.NOTIFICATIONS_DISABLED
            val context = if (language == AppLanguage.FOLLOW_SYSTEM) applicationContext else {
                applicationContext.createConfigurationContext(
                    AppLocaleManager.localizedConfiguration(applicationContext.resources.configuration, language),
                )
            }
            if (!ensureChannel(context)) return NotificationPostResult.CHANNEL_UNAVAILABLE
            val content = describe(context.resources) ?: return NotificationPostResult.NO_CONTENT
            val slot = (sequence.getAndIncrement() and Int.MAX_VALUE) % NOTIFICATION_SLOTS
            val tap = PendingIntent.getActivity(
                context, REQUEST_BASE + slot, intentFor(content.target),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_devices)
                .setContentTitle(content.title)
                .setContentText(content.body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(content.body))
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setContentIntent(tap)
            content.publicBody?.let { redacted ->
                val publicVersion = NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_devices)
                    .setContentTitle(content.title)
                    .setContentText(redacted)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(redacted))
                    .setAutoCancel(true)
                    .setCategory(NotificationCompat.CATEGORY_STATUS)
                    .build()
                builder.setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    .setPublicVersion(publicVersion)
            }
            val notification = builder.build()
            NotificationManagerCompat.from(context).notify(NOTIFICATION_BASE + slot, notification)
            return NotificationPostResult.POSTED
        } catch (error: RuntimeException) {
            diagnostics.record(
                level = DiagnosticLevel.WARN, stage = DiagnosticStage.UI,
                event = "completion.notification.failed", opId = opId,
                fields = buildMap {
                    putFailureDetails(error)
                    transferId?.let { put("transferId", it) }
                },
            )
            return NotificationPostResult.FAILED
        }
    }

    private fun ensureChannel(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return existing.importance != NotificationManager.IMPORTANCE_NONE
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.transfer_result_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.transfer_result_channel_desc)
            setShowBadge(true)
        }
        manager.createNotificationChannel(channel)
        // Recreating a deleted channel can restore the user's previous settings.
        val created = manager.getNotificationChannel(CHANNEL_ID) ?: return false
        return created.importance != NotificationManager.IMPORTANCE_NONE
    }

    private companion object {
        const val CHANNEL_ID = "windsend_transfer_results"
        const val NOTIFICATION_BASE = 1100
        const val NOTIFICATION_SLOTS = 16
        const val REQUEST_BASE = 2100
    }
}
