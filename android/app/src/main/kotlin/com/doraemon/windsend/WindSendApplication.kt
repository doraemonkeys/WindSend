package com.doraemon.windsend

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import androidx.core.net.toUri
import com.doraemon.windsend.diagnostics.CrashDiagnosticHandler
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.feedback.FileOpenTarget
import com.doraemon.windsend.feedback.NotificationTarget
import com.doraemon.windsend.platform.FileActionLauncher
import com.doraemon.windsend.platform.ProcessForegroundTracker
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import com.doraemon.windsend.runtime.AppGraph
import com.doraemon.windsend.transfer.TransferServiceHost

class WindSendApplication : Application(), TransferServiceHost {
    lateinit var appGraph: AppGraph
        private set

    override val transferRegistry get() = appGraph.transferRegistry
    override val diagnostics get() = appGraph.diagnostics
    override fun openAppIntent() = MainActivity.createOpenIntent(this)

    private fun notificationIntent(target: NotificationTarget): Intent = when (target) {
        NotificationTarget.MainApp -> openAppIntent()
        is NotificationTarget.Diagnostics -> MainActivity.createDiagnosticsIntent(this, target.opId)
        is NotificationTarget.History -> MainActivity.createHistoryIntent(this, target.opId)
        is NotificationTarget.Open -> when (val file = target.file) {
            is FileOpenTarget.SingleFile -> FileActionLauncher.fileIntent(file.uri.toUri(), file.mimeType)
            is FileOpenTarget.SavedDirectory -> FileActionLauncher.directoryIntents(
                file.treeUri, file.bucket == DownloadTargetBucket.IMAGES,
            ).first()
        }
    }

    override fun onCreate() {
        val processAnchorMs = SystemClock.elapsedRealtime()
        super.onCreate()
        val foregroundTracker = ProcessForegroundTracker()
        registerActivityLifecycleCallbacks(foregroundTracker)

        // Keep Application.onCreate strictly non-blocking: zero synchronous disk reads,
        // no database opens, and lazy background initialization for rolling log files.
        appGraph = AppGraph(
            applicationContext = applicationContext,
            appCreateMonotonicMs = processAnchorMs,
            foregroundTracker = foregroundTracker,
            notificationIntent = ::notificationIntent,
        )
        CrashDiagnosticHandler.installDefault(
            recorder = appGraph.diagnostics,
            isMainThreadProvider = { thread -> Looper.getMainLooper().thread === thread },
            crashMarkerStore = appGraph.crashMarkerStore,
        )
        appGraph.diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.STARTUP,
            event = "app.created",
            fields = mapOf(
                "versionName" to BuildConfig.VERSION_NAME,
                "debug" to BuildConfig.DEBUG.toString(),
            ),
        )
    }
}
