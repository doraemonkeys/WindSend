package com.doraemon.windsend

import android.Manifest
import android.content.Context
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.diagnostics.DiagnosticEvent
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.feedback.hasNotificationPermission
import com.doraemon.windsend.platform.FilePickerLaunchCoordinator
import com.doraemon.windsend.platform.GuardedPickerAttemptOutcome
import com.doraemon.windsend.platform.ProvideAppLocale
import com.doraemon.windsend.runtime.AppGraph
import com.doraemon.windsend.runtime.EntryPoint
import com.doraemon.windsend.runtime.HomeCards
import com.doraemon.windsend.runtime.StartupSplashGate
import com.doraemon.windsend.ui.theme.ThemePreference
import com.doraemon.windsend.ui.theme.WindSendTheme
import java.io.File
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class MainActivity : ComponentActivity() {
    private lateinit var appGraph: AppGraph
    private val currentRoute = mutableStateOf<AppRoute>(AppRoute.Home)
    private var route by currentRoute

    override fun onCreate(savedInstanceState: Bundle?) {
        val startedMs = SystemClock.elapsedRealtime()
        val splashScreen = installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val graph = (application as WindSendApplication).appGraph
        appGraph = graph
        val savedRoute = savedInstanceState?.getStringArrayList(SAVED_ROUTE)
        if (savedRoute != null) {
            route = AppRoute.restore(savedRoute)
            graph.clipboardSyncStore.present(route.syncDestination, savedInstanceState.getString(SAVED_PAUSED_DEVICE))
        } else {
            consumeNotificationIntent(intent)
        }
        val launch = graph.launches.begin(
            entry = when (route) {
                is AppRoute.Diagnostics -> EntryPoint.DIAGNOSTICS
                is AppRoute.TransferHistory -> EntryPoint.HISTORY
                else -> EntryPoint.HOME
            },
            startedMs = startedMs,
            recreated = savedInstanceState != null,
        )
        val settingsStore = graph.settingsStore

        // Hold splash strictly for local UI hydration (settings + devices.json, never network IPC)
        // with a 50ms hard cap + explicit redraw wakeup so cold start renders the true user theme
        // and cards on frame 1 without ever stalling launch.
        val splashGate = StartupSplashGate(
            isUiHydrated = { graph.isUiHydrated },
            nowNanos = SystemClock::elapsedRealtimeNanos,
        )
        splashScreen.setKeepOnScreenCondition { splashGate.shouldKeepOnScreen() }
        if (!splashGate.initialWasHydrated) {
            lifecycleScope.launch {
                val hydratedInTime = withTimeoutOrNull(StartupSplashGate.DEFAULT_MAX_HOLD_MS) {
                    graph.awaitUiHydrated()
                } != null
                if (!hydratedInTime) {
                    splashGate.forceTimeoutRelease()
                } else {
                    splashGate.shouldKeepOnScreen()
                }
                // Force a redraw traversal so SplashScreen's OnPreDrawListener wakes immediately
                // on hydration or timeout even when Compose has no pending invalidation.
                window.decorView.postInvalidate()
            }
        }

        graph.diagnostics.record(
            level = DiagnosticLevel.DEBUG,
            stage = DiagnosticStage.STARTUP,
            event = "main_activity.created",
            fields = mapOf(
                "recreated" to (savedInstanceState != null).toString(),
                "uiHydrated" to splashGate.initialWasHydrated.toString(),
                "syncPaused" to (graph.clipboardSyncStore.pausedDeviceId != null).toString(),
            ),
        )

        var homeCards = HomeCards.LOADING
        val contentView = findViewById<View>(android.R.id.content)
        contentView.viewTreeObserver.addOnPreDrawListener(
            object : ViewTreeObserver.OnPreDrawListener {
                private var reported = false

                override fun onPreDraw(): Boolean {
                    if (splashGate.shouldKeepOnScreen()) {
                        return true
                    }
                    if (launch.onPreDraw(homeCards) && contentView.viewTreeObserver.isAlive) {
                        contentView.viewTreeObserver.removeOnPreDrawListener(this)
                    }
                    if (homeCards == HomeCards.AVAILABLE) graph.prepareHomeActions()
                    if (reported) return true
                    reported = true
                    if (!splashGate.initialWasHydrated) {
                        graph.diagnostics.record(
                            level = DiagnosticLevel.DEBUG,
                            stage = DiagnosticStage.STARTUP,
                            event = "splash_gate.released",
                            fields = mapOf(
                                "reason" to (splashGate.releaseReason?.wireName ?: "unknown"),
                                // A busy first composition can outlast the gate before any draw is attempted.
                                "gateToPreDrawMs" to splashGate.elapsedWaitMillis().toString(),
                                "maxHoldMs" to StartupSplashGate.DEFAULT_MAX_HOLD_MS.toString(),
                            ),
                        )
                    }
                    graph.onFirstMainFrame()
                    reportFullyDrawn()
                    return true
                }
            },
        )

        setContent {
            val settings by graph.settings.collectAsState()
            val startupMetrics by graph.startupMetrics.collectAsState()
            val deviceStoreState by graph.deviceStoreState.collectAsState()
            val activeTransfers by graph.activeTransfers.collectAsState()
            val pendingCrashNotice by graph.pendingCrashNotice.collectAsState()
            val current = route

            val notificationPermissionLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestPermission(),
            ) { granted ->
                graph.diagnostics.record(
                    level = DiagnosticLevel.INFO,
                    stage = DiagnosticStage.UI,
                    event = "notifications.permission.result",
                    fields = mapOf("granted" to granted.toString()),
                )
            }

            fun requestNotificationPermissionSafely() {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
                val outcome = FilePickerLaunchCoordinator.launchGuarded(
                    primary = { notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                )
                if (outcome is GuardedPickerAttemptOutcome.Failed) {
                    graph.diagnostics.record(
                        level = DiagnosticLevel.WARN,
                        stage = DiagnosticStage.UI,
                        event = "notifications.permission.launch_failed",
                        fields = mapOf(
                            "errorType" to outcome.error::class.java.simpleName,
                            "errorMessage" to (outcome.error.message ?: "no message"),
                        ),
                    )
                }
            }

            // Prompt POST_NOTIFICATIONS at most once, non-blockingly, only when an active transfer
            // promotes to Foreground Service in MainActivity (never on cold start or quick clips).
            LaunchedEffect(graph.transferForegroundController) {
                graph.transferForegroundController.notificationPromptEvents.collect {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        !hasNotificationPermission(this@MainActivity) &&
                        !settingsStore.settings.value.notificationPermissionPrompted
                    ) {
                        settingsStore.markNotificationPermissionPrompted()
                        requestNotificationPermissionSafely()
                    }
                }
            }

            val devices = (deviceStoreState as? DeviceStoreState.Ready)?.devices.orEmpty()
            // Only committed content can be tapped. A repository update alone can lead Compose by a frame.
            SideEffect {
                homeCards = when {
                    current != AppRoute.Home -> HomeCards.NOT_APPLICABLE
                    deviceStoreState == DeviceStoreState.Loading -> HomeCards.LOADING
                    devices.isEmpty() -> HomeCards.NOT_APPLICABLE
                    else -> HomeCards.AVAILABLE
                }
            }
            val systemDark = isSystemInDarkTheme()
            val effectiveDark = when (settings.themePreference) {
                ThemePreference.FOLLOW_SYSTEM -> systemDark
                ThemePreference.LIGHT -> false
                ThemePreference.DARK -> true
            }

            // Re-sync system bar icon contrast whenever the in-app theme flips between light and dark.
            DisposableEffect(effectiveDark) {
                val barStyle = if (effectiveDark) {
                    SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                } else {
                    SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                }
                enableEdgeToEdge(
                    statusBarStyle = barStyle,
                    navigationBarStyle = barStyle,
                )
                onDispose {}
            }

            ProvideAppLocale(language = settings.appLanguage) {
                WindSendTheme(
                    themePreference = settings.themePreference,
                    colorSeed = settings.colorSeed,
                    useDynamicColor = settings.useDynamicColor,
                ) {
                    MainAppContent(
                        activityContext = this@MainActivity,
                        graph = graph,
                        currentRoute = currentRoute,
                        onRouteChange = { next ->
                            // A newer intent can arrive before the outgoing screen's effects run.
                            if (route === current) navigate(next)
                        },
                        effectiveDark = effectiveDark,
                        settings = settings,
                        startupMetrics = startupMetrics,
                        deviceStoreState = deviceStoreState,
                        devices = devices,
                        activeTransfers = activeTransfers,
                        pendingCrashNotice = pendingCrashNotice,
                        onAcknowledgeCrashNotice = graph::acknowledgeCrashNotice,
                        onRequestNotificationPermission = ::requestNotificationPermissionSafely,
                        onOpenNotificationSettings = ::openNotificationSettings,
                        onExportDiagnostics = { shareDiagnosticBundle(graph) },
                        onExportFilteredDiagnostics = { events, filterSummary, deviceNamesById ->
                            shareFilteredDiagnosticBundle(graph, events, filterSummary, deviceNamesById)
                        },
                    )
                }
            }
        }
    }

    private suspend fun shareDiagnosticBundle(graph: AppGraph): Result<Unit> = runCatching {
        shareExportedDiagnosticFile(graph.exportDiagnosticBundle())
    }

    private suspend fun shareFilteredDiagnosticBundle(
        graph: AppGraph,
        events: List<DiagnosticEvent>,
        filterSummary: String,
        deviceNamesById: Map<String, String>,
    ): Result<Unit> = runCatching {
        val file = graph.exportFilteredDiagnosticBundle(
            events = events,
            filterSummary = filterSummary,
            deviceNamesById = deviceNamesById,
        )
        shareExportedDiagnosticFile(file)
    }

    private fun shareExportedDiagnosticFile(file: File) {
        val uri = FileProvider.getUriForFile(
            this,
            "${BuildConfig.APPLICATION_ID}.fileprovider",
            file,
        )
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, getString(R.string.diagnostics_export_subject))
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(shareIntent, getString(R.string.diagnostics_export_chooser)))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putStringArrayList(SAVED_ROUTE, ArrayList(route.save()))
        outState.putString(SAVED_PAUSED_DEVICE, appGraph.clipboardSyncStore.pausedDeviceId)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeNotificationIntent(intent)
    }

    private fun consumeNotificationIntent(source: Intent?) {
        if (source == null) return
        val received = source.getStringExtra(EXTRA_INCOMING_OPERATION)?.takeIf(String::isNotBlank)
        val query = source.getStringExtra(EXTRA_DIAGNOSTICS_QUERY)?.trim()?.takeIf(String::isNotBlank)
        source.removeExtra(EXTRA_INCOMING_OPERATION)
        source.removeExtra(EXTRA_DIAGNOSTICS_QUERY)
        when {
            received != null -> navigate(route.openHistory(received))
            query != null -> navigate(route.openDiagnostics(query))
        }
    }

    private fun navigate(next: AppRoute) {
        val previous = route
        if (previous == next) return
        // Change clipboard access in the same main-thread turn as navigation. Composition
        // and its disposal callbacks may lag behind notification delivery by a frame.
        val owner = previous.syncDestination?.deviceId
        val destination = next.syncDestination
        appGraph.clipboardSyncStore.present(destination)
        route = next
        appGraph.diagnostics.record(
            level = DiagnosticLevel.DEBUG,
            stage = DiagnosticStage.UI,
            event = "ui.route.changed",
            opId = (next as? AppRoute.TransferHistory)?.incomingOpId,
            deviceId = owner ?: destination?.deviceId,
            fields = mapOf(
                "from" to previous.stateKey().substringBefore(':'),
                "to" to next.stateKey().substringBefore(':'),
                "parent" to next.parent().stateKey().substringBefore(':'),
                "releasedSync" to (owner != null && owner != destination?.deviceId).toString(),
                "syncPlacement" to (destination?.placement?.name ?: "none"),
            ),
        )
    }

    override fun onResume() {
        super.onResume()
        if (::appGraph.isInitialized) {
            appGraph.settingsStore.syncPlatformLanguage()
            appGraph.onMainForegroundResumed()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (::appGraph.isInitialized) {
            appGraph.transferForegroundController.onUserLeavingForeground()
        }
    }

    override fun onDestroy() {
        // Release active live clipboard sync connections when MainActivity genuinely finishes,
        // while preserving them across rotation/resize configuration changes.
        if (isFinishing && !isChangingConfigurations && ::appGraph.isInitialized) {
            appGraph.clipboardSyncStore.present(null)
        }
        super.onDestroy()
    }

    private fun openNotificationSettings() {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        }
        runCatching { startActivity(intent) }
    }

    companion object {
        private const val SAVED_ROUTE = "main.route"
        private const val SAVED_PAUSED_DEVICE = "main.pausedSyncDevice"
        private const val EXTRA_DIAGNOSTICS_QUERY: String = "com.doraemon.windsend.extra.DIAGNOSTICS_QUERY"

        private const val EXTRA_INCOMING_OPERATION = "com.doraemon.windsend.extra.INCOMING_OPERATION"

        internal fun createOpenIntent(context: Context) =
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)

        internal fun createHistoryIntent(context: Context, opId: String) =
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(EXTRA_INCOMING_OPERATION, opId)

        fun createDiagnosticsIntent(context: Context, opId: String): Intent {
            return Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(EXTRA_DIAGNOSTICS_QUERY, opId)
            }
        }
    }
}
