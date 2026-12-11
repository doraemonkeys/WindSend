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
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.platform.FileActionLauncher
import com.doraemon.windsend.platform.ProvideAppLocale
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.runtime.AppGraph
import com.doraemon.windsend.runtime.StartupSplashGate
import com.doraemon.windsend.transfer.TransferNotificationManager
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import com.doraemon.windsend.ui.device.CertificateDetailScreen
import com.doraemon.windsend.ui.device.DeviceSettingsScreen
import com.doraemon.windsend.ui.device.DeviceSortScreen
import com.doraemon.windsend.ui.device.TextComposerScreen
import com.doraemon.windsend.ui.diagnostics.DiagnosticsScreen
import com.doraemon.windsend.ui.home.ActionFeedback
import com.doraemon.windsend.ui.home.ActionFeedbackBar
import com.doraemon.windsend.ui.home.FeedbackOpenTarget
import com.doraemon.windsend.ui.home.FeedbackShareTarget
import com.doraemon.windsend.ui.home.HomeFeedbackMapper
import com.doraemon.windsend.ui.home.HomeScreen
import com.doraemon.windsend.ui.settings.SettingsScreen
import com.doraemon.windsend.ui.theme.ThemePreference
import com.doraemon.windsend.ui.theme.WindSendTheme

internal fun extractDiagnosticsQuery(intent: Intent?): String? {
    return intent?.getStringExtra(MainActivity.EXTRA_DIAGNOSTICS_QUERY)?.trim()?.takeIf { it.isNotEmpty() }
}

private data class PendingDiagnosticsDeepLink(
    val query: String,
    val token: Long,
)

class MainActivity : ComponentActivity() {
    private lateinit var appGraph: AppGraph
    private var diagnosticsDeepLinkSeq: Long = 0L
    private val pendingDiagnosticsDeepLink = mutableStateOf<PendingDiagnosticsDeepLink?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val graph = (application as WindSendApplication).appGraph
        appGraph = graph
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

        if (savedInstanceState == null) {
            consumeDiagnosticsIntent(intent)
        }

        graph.diagnostics.record(
            level = DiagnosticLevel.DEBUG,
            stage = DiagnosticStage.STARTUP,
            event = "main_activity.created",
            fields = mapOf(
                "recreated" to (savedInstanceState != null).toString(),
                "uiHydrated" to splashGate.initialWasHydrated.toString(),
            ),
        )

        val contentView = findViewById<View>(android.R.id.content)
        contentView.viewTreeObserver.addOnPreDrawListener(
            object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    if (splashGate.shouldKeepOnScreen()) {
                        return true
                    }
                    if (contentView.viewTreeObserver.isAlive) {
                        contentView.viewTreeObserver.removeOnPreDrawListener(this)
                    }
                    if (!splashGate.initialWasHydrated) {
                        graph.diagnostics.record(
                            level = DiagnosticLevel.DEBUG,
                            stage = DiagnosticStage.STARTUP,
                            event = "splash_gate.released",
                            durationMs = splashGate.elapsedWaitMillis(),
                            fields = mapOf(
                                "reason" to (splashGate.releaseReason?.wireName ?: "unknown"),
                            ),
                        )
                    }
                    graph.recordFirstFrameDrawn()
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
            val pendingTransferCompletions by graph.pendingForegroundTransferCompletions.collectAsState()
            var route by rememberSaveable(stateSaver = AppRoute.Saver) { mutableStateOf<AppRoute>(AppRoute.Home) }
            val deepLink = pendingDiagnosticsDeepLink.value
            LaunchedEffect(deepLink) {
                val target = deepLink ?: return@LaunchedEffect
                route = AppRoute.Diagnostics(
                    initialQuery = target.query,
                    returnRoute = AppRoute.Home,
                    deepLinkToken = target.token,
                )
                pendingDiagnosticsDeepLink.value = null
            }
            var feedbackSeq by remember { mutableLongStateOf(0L) }
            var activeFeedback by remember { mutableStateOf<ActionFeedback?>(null) }

            fun postFeedback(feedback: ActionFeedback) {
                feedbackSeq += 1L
                activeFeedback = feedback.copy(id = feedbackSeq)
            }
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

            // Prompt POST_NOTIFICATIONS at most once, non-blockingly, only when an active transfer
            // promotes to Foreground Service in MainActivity (never on cold start or quick clips).
            LaunchedEffect(graph.transferForegroundController) {
                graph.transferForegroundController.notificationPromptEvents.collect {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        !TransferNotificationManager.hasNotificationPermission(this@MainActivity) &&
                        !settingsStore.settings.value.notificationPermissionPrompted
                    ) {
                        settingsStore.markNotificationPermissionPrompted()
                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
            }

            val devices = (deviceStoreState as? DeviceStoreState.Ready)?.devices.orEmpty()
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
                val localizedResources = LocalResources.current

                // Consume foreground transfer completion events at the Activity root so results
                // are surfaced immediately even while viewing Settings, Device Settings, or Composer.
                LaunchedEffect(
                    pendingTransferCompletions,
                    settings.fileSaveTreeUri,
                    settings.imageSaveTreeUri,
                    localizedResources,
                ) {
                    val nextEvent = pendingTransferCompletions.firstOrNull() ?: return@LaunchedEffect
                    postFeedback(
                        HomeFeedbackMapper.fromTransferOutcome(
                            resources = localizedResources,
                            outcome = nextEvent.outcome,
                            fileSaveTreeUri = settings.fileSaveTreeUri,
                            imageSaveTreeUri = settings.imageSaveTreeUri,
                        ),
                    )
                    graph.acknowledgeForegroundTransferCompletion(nextEvent.transferId)
                }

                WindSendTheme(
                    themePreference = settings.themePreference,
                    colorSeed = settings.colorSeed,
                    useDynamicColor = settings.useDynamicColor,
                ) {
                    BackHandler(enabled = route != AppRoute.Home) {
                        route = route.parent()
                    }

                    val saveableStateHolder = rememberSaveableStateHolder()
                    val feedbackBottomClearance by animateDpAsState(
                        targetValue = if (route == AppRoute.Home) HOME_FAB_FEEDBACK_CLEARANCE_DP else 0.dp,
                        animationSpec = tween(durationMillis = ROUTE_TRANSITION_MS),
                        label = "feedbackBottomClearance",
                    )

                    Box(modifier = Modifier.fillMaxSize()) {
                        AnimatedContent(
                            targetState = route,
                            transitionSpec = {
                                val movingForward = targetState.depth() >= initialState.depth()
                                val enterSpec = tween<androidx.compose.ui.unit.IntOffset>(
                                    durationMillis = ROUTE_TRANSITION_MS,
                                    easing = FastOutSlowInEasing,
                                )
                                val fadeSpec = tween<Float>(durationMillis = ROUTE_FADE_MS)
                                if (movingForward) {
                                    (slideInHorizontally(enterSpec) { it / 5 } + fadeIn(fadeSpec))
                                        .togetherWith(slideOutHorizontally(enterSpec) { -it / 10 } + fadeOut(fadeSpec))
                                } else {
                                    (slideInHorizontally(enterSpec) { -it / 10 } + fadeIn(fadeSpec))
                                        .togetherWith(slideOutHorizontally(enterSpec) { it / 5 } + fadeOut(fadeSpec))
                                }
                            },
                            label = "mainRouteTransition",
                        ) { current ->
                            saveableStateHolder.SaveableStateProvider(key = current.stateKey()) {
                                when (current) {
                                    AppRoute.Home -> HomeScreen(
                                        isDarkTheme = effectiveDark,
                                        settings = settings,
                                        deviceStoreState = deviceStoreState,
                                        activeTransfers = activeTransfers,
                                        onPostFeedback = ::postFeedback,
                                        nextDiagnosticOpId = graph.diagnostics::nextOperationId,
                                        onRecordActionFailure = { deviceId, opId, err ->
                                            graph.diagnostics.record(
                                                level = DiagnosticLevel.ERROR,
                                                stage = DiagnosticStage.UI,
                                                event = "ui.device_action.failed",
                                                opId = opId,
                                                deviceId = deviceId,
                                                errorKind = UserErrorMessageMapper.classifyErrorKind(err),
                                                fields = mapOf(
                                                    "errorType" to err::class.java.simpleName,
                                                    "errorMessage" to (err.message ?: "no message"),
                                                ),
                                            )
                                        },
                                        onToggleBrightness = {
                                            val next = if (effectiveDark) ThemePreference.LIGHT else ThemePreference.DARK
                                            settingsStore.updateThemePreference(next)
                                        },
                                        onSelectColorSeed = settingsStore::updateColorSeed,
                                        onEnableDynamicColor = { settingsStore.updateUseDynamicColor(true) },
                                        onOpenSettings = { route = AppRoute.Settings },
                                        onOpenDiagnostics = { opId ->
                                            route = AppRoute.Diagnostics(
                                                initialQuery = opId,
                                                returnRoute = AppRoute.Home,
                                            )
                                        },
                                        onOpenDeviceSort = { route = AppRoute.DeviceSort },
                                        onOpenDeviceSettings = { deviceId -> route = AppRoute.DeviceSettings(deviceId) },
                                        onOpenTextComposer = { deviceId -> route = AppRoute.TextComposer(deviceId) },
                                        onDiscoverDevice = { graph.deviceOperations.discoverDevice() },
                                        onPairDeviceAt = { endpoint -> graph.deviceOperations.pairDeviceAt(endpoint) },
                                        onCreateFromMatch = { outcome, autoSelect, customName, existing ->
                                            graph.deviceOperations.createProfileFromMatch(
                                                outcome = outcome,
                                                autoSelect = autoSelect,
                                                customName = customName,
                                                updateExistingDevice = existing,
                                            )
                                        },
                                        onSaveDevice = { profile -> graph.deviceOperations.saveDeviceAsync(profile) },
                                        onDeleteDevice = { deviceId -> graph.deviceOperations.deleteDeviceAsync(deviceId) },
                                        onToggleDeviceExpanded = { deviceId, expanded ->
                                            graph.deviceOperations.toggleDeviceExpanded(deviceId, expanded)
                                        },
                                        onPingDevice = { deviceId -> graph.deviceOperations.pingDevice(deviceId) },
                                        onCopyFromDevice = { deviceId -> graph.deviceOperations.copyFromDevice(deviceId) },
                                        onPushClipboardToDevice = { deviceId ->
                                            graph.deviceOperations.pushClipboardToDevice(deviceId)
                                        },
                                        onSyncClipboardWithDevice = { deviceId ->
                                            graph.deviceOperations.syncClipboardWithDevice(deviceId)
                                        },
                                        onUploadFilesToDevice = { deviceId, uris ->
                                            graph.startFileUpload(deviceId = deviceId, uris = uris)
                                        },
                                        onUploadFolderToDevice = { deviceId, treeUri ->
                                            graph.startFolderUpload(deviceId = deviceId, treeUri = treeUri)
                                        },
                                        onCancelDeviceTransfer = graph::cancelDeviceTransfer,
                                    )

                                    AppRoute.Settings -> SettingsScreen(
                                        settings = settings,
                                        devices = devices,
                                        startupMetrics = startupMetrics,
                                        recordedEventCount = graph.diagnostics.recordedCount(),
                                        onBack = { route = AppRoute.Home },
                                        onLocalDeviceNameChanged = settingsStore::updateLocalDeviceName,
                                        onFileSaveTreeChanged = settingsStore::updateFileSaveTreeUri,
                                        onImageSaveTreeChanged = settingsStore::updateImageSaveTreeUri,
                                        onPullSyncTargetChanged = settingsStore::updatePullSyncTarget,
                                        onEnableTransferNotifications = {
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                                !settingsStore.settings.value.notificationPermissionPrompted
                                            ) {
                                                settingsStore.markNotificationPermissionPrompted()
                                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                            } else {
                                                openNotificationSettings()
                                            }
                                        },
                                        onLanguageChanged = settingsStore::updateAppLanguage,
                                        onFollowSystemThemeChanged = { followSystem ->
                                            val next = when {
                                                followSystem -> ThemePreference.FOLLOW_SYSTEM
                                                effectiveDark -> ThemePreference.DARK
                                                else -> ThemePreference.LIGHT
                                            }
                                            settingsStore.updateThemePreference(next)
                                        },
                                        onDynamicColorChanged = settingsStore::updateUseDynamicColor,
                                        onDiagnosticLevelChanged = settingsStore::updateDiagnosticMinLevel,
                                        onOpenDiagnostics = {
                                            route = AppRoute.Diagnostics(
                                                initialQuery = "",
                                                returnRoute = AppRoute.Settings,
                                            )
                                        },
                                    )

                                    is AppRoute.Diagnostics -> DiagnosticsScreen(
                                        recorder = graph.diagnostics,
                                        startupMetrics = startupMetrics,
                                        initialQuery = current.initialQuery,
                                        deepLinkToken = current.deepLinkToken,
                                        onBack = { route = current.parent() },
                                        onCopyEvent = { text ->
                                            graph.clipboardBridge.writeText("WindSend Diagnostics", text)
                                        },
                                        onExportBundle = { shareDiagnosticBundle(graph) },
                                    )

                                    AppRoute.DeviceSort -> DeviceSortScreen(
                                        devices = devices,
                                        onBack = { route = AppRoute.Home },
                                        onConfirmOrder = { orderedIds ->
                                            graph.deviceOperations.reorderDevicesAsync(orderedIds)
                                        },
                                    )

                                    is AppRoute.DeviceSettings -> DeviceSettingsScreen(
                                        device = devices.firstOrNull { it.id == current.deviceId },
                                        existingDevices = devices,
                                        nextDiagnosticOpId = graph.diagnostics::nextOperationId,
                                        onRecordActionFailure = { deviceId, opId, err ->
                                            graph.diagnostics.record(
                                                level = DiagnosticLevel.ERROR,
                                                stage = DiagnosticStage.UI,
                                                event = "ui.relay_push.failed",
                                                opId = opId,
                                                deviceId = deviceId,
                                                errorKind = UserErrorMessageMapper.classifyErrorKind(err),
                                                fields = mapOf(
                                                    "errorType" to err::class.java.simpleName,
                                                    "errorMessage" to (err.message ?: "no message"),
                                                ),
                                            )
                                        },
                                        onOpenDiagnostics = { opId ->
                                            route = AppRoute.Diagnostics(
                                                initialQuery = opId,
                                                returnRoute = AppRoute.DeviceSettings(current.deviceId),
                                            )
                                        },
                                        onBack = { route = AppRoute.Home },
                                        onUpdateDevice = { deviceId, transform ->
                                            graph.deviceOperations.updateDeviceAsync(deviceId, transform)
                                        },
                                        onOpenCertificateDetail = { deviceId -> route = AppRoute.CertificateDetail(deviceId) },
                                        onTestRelay = { host, port, secret, cached ->
                                            graph.deviceOperations.testRelayConnection(host, port, secret, cached)
                                        },
                                        onPushRelayConfig = { draft ->
                                            graph.deviceOperations.pushRelayConfigToDevice(draft)
                                        },
                                    )

                                    is AppRoute.CertificateDetail -> CertificateDetailScreen(
                                        device = devices.firstOrNull { it.id == current.deviceId },
                                        onBack = { route = AppRoute.DeviceSettings(current.deviceId) },
                                        onSaveCertificate = { device, pem ->
                                            graph.deviceOperations.updateDeviceAsync(device.id) {
                                                it.copy(trustedCertificatePem = pem)
                                            }
                                        },
                                    )

                                    is AppRoute.TextComposer -> TextComposerScreen(
                                        device = devices.firstOrNull { it.id == current.deviceId },
                                        nextDiagnosticOpId = graph.diagnostics::nextOperationId,
                                        onRecordSendFailure = { deviceId, opId, err ->
                                            graph.diagnostics.record(
                                                level = DiagnosticLevel.ERROR,
                                                stage = DiagnosticStage.UI,
                                                event = "ui.text_composer.failed",
                                                opId = opId,
                                                deviceId = deviceId,
                                                errorKind = UserErrorMessageMapper.classifyErrorKind(err),
                                                fields = mapOf(
                                                    "errorType" to err::class.java.simpleName,
                                                    "errorMessage" to (err.message ?: "no message"),
                                                ),
                                            )
                                        },
                                        onOpenDiagnostics = { opId ->
                                            route = AppRoute.Diagnostics(
                                                initialQuery = opId,
                                                returnRoute = AppRoute.TextComposer(current.deviceId),
                                            )
                                        },
                                        onBack = { route = AppRoute.Home },
                                        onSendText = { deviceId, text ->
                                            graph.deviceOperations.sendTextToDevice(deviceId, text)
                                        },
                                    )
                                }
                            }
                        }

                        // Single root feedback host avoids duplicate bars and timer resets across route transitions.
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .navigationBarsPadding()
                                .imePadding()
                                .padding(bottom = feedbackBottomClearance),
                        ) {
                            ActionFeedbackBar(
                                feedback = activeFeedback,
                                onOpen = { target ->
                                    val opened = when (target) {
                                        is FeedbackOpenTarget.SingleFile -> {
                                            FileActionLauncher.openFile(this@MainActivity, target.uri, target.mimeType)
                                        }

                                        is FeedbackOpenTarget.SavedDirectory -> {
                                            FileActionLauncher.openSavedDirectory(
                                                context = this@MainActivity,
                                                customTreeUriString = target.customTreeUri,
                                                isImagesBucket = target.isImagesBucket,
                                            )
                                        }
                                    }
                                    if (!opened) {
                                        postFeedback(
                                            ActionFeedback(
                                                id = 0L,
                                                message = localizedResources.getString(R.string.feedback_open_failed),
                                                isError = true,
                                            ),
                                        )
                                    }
                                    opened
                                },
                                onShare = { target ->
                                    val chooserTitle = localizedResources.getString(R.string.feedback_share_chooser)
                                    val shared = when (target) {
                                        is FeedbackShareTarget.Text -> {
                                            FileActionLauncher.shareText(this@MainActivity, target.text, chooserTitle)
                                        }

                                        is FeedbackShareTarget.Files -> {
                                            FileActionLauncher.shareFiles(
                                                this@MainActivity,
                                                target.uris,
                                                target.mimeType,
                                                chooserTitle,
                                            )
                                        }
                                    }
                                    if (!shared) {
                                        postFeedback(
                                            ActionFeedback(
                                                id = 0L,
                                                message = localizedResources.getString(R.string.feedback_share_failed),
                                                isError = true,
                                            ),
                                        )
                                    }
                                    shared
                                },
                                onOpenDiagnostics = if (route !is AppRoute.Diagnostics) {
                                    { opId ->
                                        route = AppRoute.Diagnostics(
                                            initialQuery = opId,
                                            returnRoute = route,
                                        )
                                    }
                                } else {
                                    null
                                },
                                onDismiss = { activeFeedback = null },
                            )
                        }
                    }
                }
            }
        }
    }

    private suspend fun shareDiagnosticBundle(graph: AppGraph): Result<Unit> = runCatching {
        val file = graph.exportDiagnosticBundle()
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeDiagnosticsIntent(intent)
    }

    private fun consumeDiagnosticsIntent(sourceIntent: Intent?) {
        val query = extractDiagnosticsQuery(sourceIntent) ?: return
        diagnosticsDeepLinkSeq += 1L
        pendingDiagnosticsDeepLink.value = PendingDiagnosticsDeepLink(
            query = query,
            token = diagnosticsDeepLinkSeq,
        )
        sourceIntent?.removeExtra(EXTRA_DIAGNOSTICS_QUERY)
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

    private fun openNotificationSettings() {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        }
        runCatching { startActivity(intent) }
    }

    companion object {
        internal const val EXTRA_DIAGNOSTICS_QUERY: String = "com.doraemon.windsend.extra.DIAGNOSTICS_QUERY"
        private const val ROUTE_TRANSITION_MS: Int = 200
        private const val ROUTE_FADE_MS: Int = 160
        private val HOME_FAB_FEEDBACK_CLEARANCE_DP = 76.dp

        fun createDiagnosticsIntent(context: Context, opId: String): Intent {
            return Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(EXTRA_DIAGNOSTICS_QUERY, opId)
            }
        }
    }
}
