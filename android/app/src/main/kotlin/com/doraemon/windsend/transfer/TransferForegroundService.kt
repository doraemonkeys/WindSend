package com.doraemon.windsend.transfer

import android.app.NotificationManager
import android.app.Service
import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import com.doraemon.windsend.WindSendApplication
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticStage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** Service callbacks and progress publication share the main queue, including teardown. */
class TransferForegroundService : Service() {
    // Dispatch even on main so a registry write cannot reenter Android while holding its lock.
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val graph get() = (application as WindSendApplication).appGraph
    private val lifecycle by lazy {
        TransferServiceLifecycle(
            scope = serviceScope,
            registry = graph.transferRegistry,
            elapsedMs = SystemClock::elapsedRealtime,
            promote = ::promote,
            publish = ::publish,
            stop = ::stop,
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val sessionId = intent?.getStringExtra(EXTRA_SESSION_ID)
        if (sessionId == null || flags and START_FLAG_REDELIVERY != 0) {
            // Transfer jobs are process-local. A redelivery can only retire its own start,
            // even if the user already began another upload in the new process.
            val stopped = stopSelfResult(startId)
            graph.diagnostics.record(
                level = DiagnosticLevel.DEBUG,
                stage = DiagnosticStage.TRANSFER,
                event = "transfer_service.orphaned_start",
                sessionId = sessionId,
                fields = mapOf("startId" to startId.toString(), "stopped" to stopped.toString()),
            )
            return START_NOT_STICKY
        }
        lifecycle.start(sessionId, startId)
        // On Android 17 a non-sticky start can lose its StartItem before teardown, leaving
        // its URI grants behind. Keep only grant-bearing starts until stopSelfResult releases
        // their owners. Revoking by URI would also affect unrelated readers of the same file.
        return if (intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0) {
            START_REDELIVER_INTENT
        } else {
            START_NOT_STICKY
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        val sessionId = lifecycle.timeout(startId) ?: return
        graph.diagnostics.record(
            level = DiagnosticLevel.WARN,
            stage = DiagnosticStage.TRANSFER,
            event = "transfer_service.fgs_timeout",
            sessionId = sessionId,
            fields = mapOf("fgsType" to fgsType.toString(), "startId" to startId.toString()),
        )
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun promote(sessionId: String, active: Collection<ActiveTransferState>): Boolean = runCatching {
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            TransferNotificationManager.NOTIFICATION_ID,
            TransferNotificationManager.buildOngoingNotification(this, sessionId, active),
            serviceType,
        )
        true
    }.getOrElse { error ->
        recordFailure("transfer_service.start_foreground_failed", sessionId, error)
        false
    }

    private fun publish(sessionId: String, active: Collection<ActiveTransferState>) {
        runCatching {
            val notification = TransferNotificationManager.buildOngoingNotification(this, sessionId, active)
            getSystemService(NotificationManager::class.java)
                .notify(TransferNotificationManager.NOTIFICATION_ID, notification)
        }.onFailure { recordFailure("transfer_service.progress_failed", sessionId, it) }
    }

    private fun recordFailure(event: String, sessionId: String, error: Throwable) {
        graph.diagnostics.record(
            level = DiagnosticLevel.WARN,
            stage = DiagnosticStage.TRANSFER,
            event = event,
            sessionId = sessionId,
            fields = mapOf("error" to error.javaClass.simpleName),
        )
    }

    private fun stop(sessionId: String, startId: Int) {
        // Android removes the foreground notification on stop. Detaching it first would
        // remove a successor's notification even when a newer start is already in flight.
        val stopped = stopSelfResult(startId)
        graph.diagnostics.record(
            level = DiagnosticLevel.DEBUG,
            stage = DiagnosticStage.TRANSFER,
            event = if (stopped) "transfer_fgs.stop_requested" else "transfer_fgs.stop_superseded",
            sessionId = sessionId,
            fields = mapOf("startId" to startId.toString()),
        )
    }

    companion object {
        private const val EXTRA_SESSION_ID = "com.doraemon.windsend.extra.TRANSFER_SESSION_ID"

        fun requestStart(context: Context, sessionId: String, contentUris: List<Uri>): Boolean {
            val intent = if (contentUris.isEmpty()) {
                Intent(context, TransferForegroundService::class.java)
            } else {
                buildGrantIntent(context, contentUris)
            }
            intent.putExtra(EXTRA_SESSION_ID, sessionId)
            return context.startForegroundService(intent) != null
        }

        internal fun filterGrantableContentUris(uris: List<Uri>): List<Uri> {
            return uris.asSequence()
                .filter { isGrantableContentScheme(it.scheme) }
                .distinct()
                .toList()
        }

        internal fun filterGrantableContentUriStrings(uriStrings: List<String>): List<String> {
            return uriStrings.asSequence()
                .filter { isGrantableContentScheme(it.substringBefore(':', missingDelimiterValue = "")) }
                .distinct()
                .toList()
        }

        internal fun isGrantableContentScheme(scheme: String?): Boolean {
            return scheme.equals(ContentResolver.SCHEME_CONTENT, ignoreCase = true)
        }

        private fun buildGrantIntent(context: Context, contentUris: List<Uri>): Intent {
            val clip = ClipData.newRawUri("windsend-share", contentUris.first()).apply {
                for (index in 1 until contentUris.size) {
                    addItem(ClipData.Item(contentUris[index]))
                }
            }
            return Intent(context, TransferForegroundService::class.java).apply {
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }
}
