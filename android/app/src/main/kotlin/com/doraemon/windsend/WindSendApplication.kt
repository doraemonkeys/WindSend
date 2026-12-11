package com.doraemon.windsend

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import com.doraemon.windsend.diagnostics.CrashDiagnosticHandler
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.platform.ProcessForegroundTracker
import com.doraemon.windsend.runtime.AppGraph

class WindSendApplication : Application() {
    lateinit var appGraph: AppGraph
        private set

    override fun onCreate() {
        val processAnchorNanos = SystemClock.elapsedRealtimeNanos()
        super.onCreate()
        val foregroundTracker = ProcessForegroundTracker()
        registerActivityLifecycleCallbacks(foregroundTracker)

        // Keep Application.onCreate strictly non-blocking: zero synchronous disk reads,
        // no database opens, and lazy background initialization for rolling log files.
        appGraph = AppGraph(
            applicationContext = applicationContext,
            appCreateMonotonicNanos = processAnchorNanos,
            foregroundTracker = foregroundTracker,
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
