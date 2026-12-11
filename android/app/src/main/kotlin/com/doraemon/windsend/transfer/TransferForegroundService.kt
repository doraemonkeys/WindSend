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
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.doraemon.windsend.WindSendApplication
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticStage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * On-demand `dataSync` foreground service keeping active uploads and downloads alive across app
 * switches and screen lock without adding any cold-start or idle memory cost.
 *
 * Lifecycle:
 * - Started only when [TransferCoordinator.activeTransfers] becomes non-empty.
 * - Immediately calls `stopSelf()` as soon as all active transfers finish or cancel.
 * - Handles Android 15+ `onTimeout()` cleanly so long sessions never crash with `RemoteServiceException`.
 */
class TransferForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observerJob: Job? = null
    private var lastNotificationUpdateMs: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val graph = (application as WindSendApplication).appGraph
        if (intent?.action == ACTION_CANCEL_ALL) {
            graph.diagnostics.record(
                level = DiagnosticLevel.INFO,
                stage = DiagnosticStage.TRANSFER,
                event = "transfer_service.cancel_all_requested",
            )
            graph.cancelAllTransfers()
            stopSelfSafely()
            return START_NOT_STICKY
        }

        val activeNow = graph.activeTransfers.value.values
        val initialNotification = TransferNotificationManager.buildOngoingNotification(this, activeNow)
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        val startedForeground = runCatching {
            ServiceCompat.startForeground(
                this,
                TransferNotificationManager.NOTIFICATION_ID,
                initialNotification,
                serviceType,
            )
            true
        }.getOrElse { err ->
            graph.diagnostics.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.TRANSFER,
                event = "transfer_service.start_foreground_failed",
                fields = mapOf("error" to (err.message ?: err::class.java.simpleName)),
            )
            false
        }

        if (!startedForeground || activeNow.isEmpty()) {
            stopSelfSafely()
            return START_NOT_STICKY
        }

        ensureObservingTransfers()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        val graph = (application as WindSendApplication).appGraph
        graph.diagnostics.record(
            level = DiagnosticLevel.WARN,
            stage = DiagnosticStage.TRANSFER,
            event = "transfer_service.fgs_timeout",
            fields = mapOf("fgsType" to fgsType.toString()),
        )
        graph.cancelAllTransfers()
        stopSelfSafely()
    }

    override fun onDestroy() {
        observerJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun ensureObservingTransfers() {
        if (observerJob?.isActive == true) return
        val graph = (application as WindSendApplication).appGraph
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        observerJob = serviceScope.launch {
            graph.activeTransfers.collect { activeMap ->
                if (activeMap.isEmpty()) {
                    stopSelfSafely()
                    return@collect
                }
                val now = System.currentTimeMillis()
                if (now - lastNotificationUpdateMs >= MIN_NOTIFICATION_UPDATE_INTERVAL_MS) {
                    lastNotificationUpdateMs = now
                    val notification = TransferNotificationManager.buildOngoingNotification(
                        context = this@TransferForegroundService,
                        activeTransfers = activeMap.values,
                    )
                    runCatching {
                        notificationManager?.notify(TransferNotificationManager.NOTIFICATION_ID, notification)
                    }
                }
            }
        }
    }

    private fun stopSelfSafely() {
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    companion object {
        const val ACTION_CANCEL_ALL: String = "com.doraemon.windsend.action.CANCEL_ALL_TRANSFERS"
        private const val MIN_NOTIFICATION_UPDATE_INTERVAL_MS: Long = 350L

        fun syncRunningState(
            context: Context,
            hasActiveTransfers: Boolean,
            contentUris: List<Uri> = emptyList(),
        ): Boolean {
            if (!hasActiveTransfers) {
                runCatching { context.stopService(Intent(context, TransferForegroundService::class.java)) }
                return false
            }
            val grantable = filterGrantableContentUris(contentUris)
            if (grantable.isNotEmpty()) {
                val grantedStart = runCatching {
                    ContextCompat.startForegroundService(context, buildGrantIntent(context, grantable))
                    true
                }.getOrDefault(false)
                if (grantedStart) return true
            }
            return runCatching {
                ContextCompat.startForegroundService(context, Intent(context, TransferForegroundService::class.java))
                true
            }.getOrDefault(false)
        }

        /**
         * Transfers temporary `content://` read grants from a finishing `ShareReceiverActivity` to
         * this foreground service so lazy multi-file uploads never hit `SecurityException` after
         * the share sheet closes. Non-`content://` URIs (e.g. `file://`) are excluded from
         * `ClipData` so Android's `FileUriExposedException` check never blocks background handoff.
         */
        fun retainSharedUriPermissions(context: Context, uris: List<Uri>): Boolean {
            if (uris.isEmpty()) return false
            val grantable = filterGrantableContentUris(uris)
            val intent = if (grantable.isNotEmpty()) {
                buildGrantIntent(context, grantable)
            } else {
                Intent(context, TransferForegroundService::class.java)
            }
            return runCatching {
                ContextCompat.startForegroundService(context, intent)
                true
            }.getOrDefault(false)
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
