package com.doraemon.windsend.transfer

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.doraemon.windsend.MainActivity
import com.doraemon.windsend.R
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import com.doraemon.windsend.runtime.AppCompletion
import com.doraemon.windsend.runtime.ClipboardOutcome
import com.doraemon.windsend.runtime.ClipboardReceipt
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure routing target for background transfer failure notifications so deep-link selection stays
 * unit-testable without Android framework mocks.
 */
internal sealed interface FailureNotificationTarget {
    data class Diagnostics(val opId: String) : FailureNotificationTarget

    data object MainApp : FailureNotificationTarget
}

internal enum class ClipboardDestination { RECEIVED, DIAGNOSTICS, HOME }

internal fun AppCompletion.Clipboard.tapDestination(): ClipboardDestination = when (result) {
    is ClipboardOutcome.Error -> ClipboardDestination.DIAGNOSTICS
    is ClipboardOutcome.Received -> when (result.receipt) {
        is ClipboardReceipt.Delivery -> ClipboardDestination.RECEIVED
        ClipboardReceipt.Empty, is ClipboardReceipt.Echo -> ClipboardDestination.HOME
    }
    ClipboardOutcome.Pushed, ClipboardOutcome.EmptyLocal -> ClipboardDestination.HOME
}

/**
 * Builds ongoing foreground progress notifications and background-only completion/failure alerts.
 *
 * Notification channels are created lazily on first real transfer so cold startup pays zero
 * NotificationManager Binder IPC cost.
 */
object TransferNotificationManager {
    const val CHANNEL_ID: String = "windsend_transfers"
    const val RESULTS_CHANNEL_ID: String = "windsend_transfer_results"
    const val NOTIFICATION_ID: Int = 1001

    private const val RESULT_NOTIFICATION_BASE_ID: Int = 1100
    private const val RESULT_NOTIFICATION_SLOTS: Int = 16
    private const val PROGRESS_MAX: Int = 1000
    private const val REQUEST_OPEN_APP: Int = 2001
    private const val REQUEST_RESULT_BASE: Int = 2100

    private val resultSequence = AtomicInteger(0)

    fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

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

    private fun ensureResultsChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (manager.getNotificationChannel(RESULTS_CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            RESULTS_CHANNEL_ID,
            context.getString(R.string.transfer_result_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.transfer_result_channel_desc)
            setShowBadge(true)
        }
        manager.createNotificationChannel(channel)
    }

    fun buildOngoingNotification(
        context: Context,
        activeTransfers: Collection<ActiveTransferState>,
    ): Notification {
        ensureChannel(context)

        val openAppIntent = createOpenMainAppPendingIntent(context, REQUEST_OPEN_APP)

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

    /**
     * Posts a tap-to-open completion or failure notification for background transfers.
     *
     * Returns `true` when posted so callers (e.g. background share handoff) can suppress redundant
     * fallback Toasts.
     */
    fun postCompletionNotification(
        context: Context,
        outcome: TransferOutcome,
        fileSaveTreeUri: String?,
        imageSaveTreeUri: String?,
        companionTextError: String? = null,
    ): Boolean {
        if (outcome is TransferOutcome.Cancelled) return false
        return postResult(context) { requestCode ->
            when (outcome) {
                is TransferOutcome.Success -> when (val completed = outcome.completed) {
                    is CompletedTransfer.Uploaded -> {
                        if (!companionTextError.isNullOrBlank()) {
                            Triple(
                                context.getString(R.string.share_files_sent_title, outcome.deviceName),
                                context.getString(R.string.share_companion_text_status, companionTextError),
                                createFailureTapPendingIntent(context, requestCode, outcome.diagnosticOpId),
                            )
                        } else {
                            val text = completed.summary(context.resources, outcome.deviceName)
                            Triple(
                                context.getString(R.string.transfer_result_upload_done_title),
                                text,
                                createOpenMainAppPendingIntent(context, requestCode),
                            )
                        }
                    }

                    is CompletedTransfer.Downloaded -> {
                        val res = completed.result
                        val savedItems = res.savedItems
                        val allImages = savedItems.isNotEmpty() &&
                            savedItems.all { it.bucket == DownloadTargetBucket.IMAGES }
                        val text = completed.summary(context.resources, outcome.deviceName)
                        val targetPendingIntent = when {
                            res.onlySkippedEmptyDirs -> createOpenMainAppPendingIntent(context, requestCode)

                            res.fileCount == 1 && savedItems.size == 1 -> {
                                val item = savedItems.first()
                                createOpenFilePendingIntent(
                                    context = context,
                                    requestCode = requestCode,
                                    uriString = item.locationUri,
                                    mimeType = item.mimeType,
                                )
                            }

                            else -> createOpenDirectoryPendingIntent(
                                context = context,
                                requestCode = requestCode,
                                customTreeUri = if (allImages) imageSaveTreeUri else fileSaveTreeUri,
                                isImagesBucket = allImages,
                            )
                        }
                        Triple(
                            context.getString(R.string.transfer_result_download_done_title),
                            text,
                            targetPendingIntent,
                        )
                    }
                }

                is TransferOutcome.Failed -> {
                    val titleRes = if (outcome.direction == TransferDirection.DOWNLOAD) {
                        R.string.transfer_result_download_failed_title
                    } else {
                        R.string.transfer_result_upload_failed_title
                    }
                    Triple(
                        context.getString(titleRes, outcome.deviceName ?: context.getString(R.string.transfer_target_device)),
                        UserErrorMessageMapper.formatTransferFailure(context.resources, outcome),
                        createFailureTapPendingIntent(context, requestCode, outcome.diagnosticOpId),
                    )
                }

                is TransferOutcome.Cancelled -> return false
            }
        }
    }

    internal fun postClipboardNotification(context: Context, clip: AppCompletion.Clipboard): Boolean =
        postResult(context) { code ->
            val target = when (clip.tapDestination()) {
                ClipboardDestination.RECEIVED -> PendingIntent.getActivity(
                    context, code, MainActivity.createHistoryIntent(context, clip.opId),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                ClipboardDestination.DIAGNOSTICS -> createFailureTapPendingIntent(context, code, clip.opId)
                ClipboardDestination.HOME -> createOpenMainAppPendingIntent(context, code)
            }
            Triple(clip.peer, clip.result.message(context.resources), target)
        }

    // hasNotificationPermission checks POST_NOTIFICATIONS for both paths. A revocation
    // between that check and notify() also returns false so the UI can deliver the result.
    @SuppressLint("MissingPermission")
    private inline fun postResult(
        context: Context,
        describe: (Int) -> Triple<String, String, PendingIntent>,
    ): Boolean {
        if (!hasNotificationPermission(context)) return false
        ensureResultsChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (manager.getNotificationChannel(RESULTS_CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) {
            return false
        }
        val slot = (resultSequence.getAndIncrement() and Int.MAX_VALUE) % RESULT_NOTIFICATION_SLOTS
        val notificationId = RESULT_NOTIFICATION_BASE_ID + slot
        val (title, body, tapIntent) = describe(REQUEST_RESULT_BASE + slot)
        val notification = NotificationCompat.Builder(context, RESULTS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_devices)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(tapIntent)
            .build()

        return runCatching {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
            true
        }.getOrDefault(false)
    }

    internal fun resolveFailureNotificationTarget(diagnosticOpId: String?): FailureNotificationTarget {
        val opId = diagnosticOpId?.trim()?.takeIf { it.isNotEmpty() }
        return if (opId != null) {
            FailureNotificationTarget.Diagnostics(opId)
        } else {
            FailureNotificationTarget.MainApp
        }
    }

    private fun createFailureTapPendingIntent(
        context: Context,
        requestCode: Int,
        diagnosticOpId: String?,
    ): PendingIntent {
        val intent = when (val target = resolveFailureNotificationTarget(diagnosticOpId)) {
            is FailureNotificationTarget.Diagnostics -> MainActivity.createDiagnosticsIntent(context, target.opId)
            FailureNotificationTarget.MainApp -> createOpenMainAppIntent(context)
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun createOpenMainAppIntent(context: Context): Intent {
        return Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
    }

    private fun createOpenMainAppPendingIntent(context: Context, requestCode: Int): PendingIntent {
        return PendingIntent.getActivity(
            context,
            requestCode,
            createOpenMainAppIntent(context),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun createOpenFilePendingIntent(
        context: Context,
        requestCode: Int,
        uriString: String,
        mimeType: String,
    ): PendingIntent {
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uriString.toUri(), mimeType.ifBlank { "*/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            viewIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun createOpenDirectoryPendingIntent(
        context: Context,
        requestCode: Int,
        customTreeUri: String?,
        isImagesBucket: Boolean,
    ): PendingIntent {
        val targetIntent = when {
            !customTreeUri.isNullOrBlank() -> {
                val treeUri = customTreeUri.toUri()
                val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
                val dirUri = if (docId != null) {
                    DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                } else {
                    treeUri
                }
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(dirUri, DocumentsContract.Document.MIME_TYPE_DIR)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }

            isImagesBucket -> Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/*")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

            else -> Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            targetIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
