package com.doraemon.windsend

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.core.content.FileProvider
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.doOnPreDraw
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.platform.FileActionLauncher
import com.doraemon.windsend.platform.ProvideAppLocale
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.runtime.AppGraph
import com.doraemon.windsend.transfer.TransferNotificationManager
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
import kotlinx.coroutines.launch

private sealed interface AppRoute {
    data object Home : AppRoute
    data object Settings : AppRoute
    data class Diagnostics(
        val initialQuery: String = "",
        val returnRoute: AppRoute = Settings,
    ) : AppRoute

    data object DeviceSort : AppRoute
    data class DeviceSettings(val deviceId: String) : AppRoute
    data class CertificateDetail(val deviceId: String) : AppRoute
    data class TextComposer(val deviceId: String) : AppRoute

    fun parent(): AppRoute = when (this) {
        Home -> Home
        Settings, DeviceSort, is DeviceSettings, is TextComposer -> Home
        is Diagnostics -> returnRoute
        is CertificateDetail -> DeviceSettings(deviceId)
    }

    companion object {
        private fun encodeSimpleRoute(route: AppRoute): List<String> = when (route) {
            Home -> listOf("home")
            Settings -> listOf("settings")
            DeviceSort -> listOf("device_sort")
            is DeviceSettings -> listOf("device_settings", route.deviceId)
            is CertificateDetail -> listOf("cert_detail", route.deviceId)
            is TextComposer -> listOf("text_composer", route.deviceId)
            is Diagnostics -> listOf("settings")
        }

        private fun decodeSimpleRoute(tokens: List<String>): AppRoute = when (tokens.firstOrNull()) {
            "settings" -> Settings
            "device_sort" -> DeviceSort
            "device_settings" -> tokens.getOrNull(1)?.let(::DeviceSettings) ?: Home
            "cert_detail" -> tokens.getOrNull(1)?.let(::CertificateDetail) ?: Home
            "text_composer" -> tokens.getOrNull(1)?.let(::TextComposer) ?: Home
            else -> Home
        }

        val Saver: Saver<AppRoute, List<String>> = Saver(
            save = { route ->
                when (route) {
                    is Diagnostics -> listOf("diagnostics", route.initialQuery) + encodeSimpleRoute(route.returnRoute)
                    else -> encodeSimpleRoute(route)
                }
            },
            restore = { saved ->
                if (saved.firstOrNull() == "diagnostics") {
                    val query = saved.getOrNull(1).orEmpty()
                    val returnTokens = if (saved.size > 2) saved.drop(2) else listOf("settings")
                    Diagnostics(initialQuery = query, returnRoute = decodeSimpleRoute(returnTokens))
                } else {
                    decodeSimpleRoute(saved)
                }
            },
        )
    }
}

class MainActivity : ComponentActivity() {
    private lateinit var appGraph: AppGraph

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val graph = (application as WindSendApplication).appGraph
        appGraph = graph
        val settingsStore = graph.settingsStore
        val ops = graph.deviceOperations
        graph.diagnostics.record(
            level = DiagnosticLevel.DEBUG,
            stage = DiagnosticStage.STARTUP,
            event = "main_activity.created",
            fields = mapOf("recreated" to (savedInstanceState != null).toString()),
        )

        window.decorView.doOnPreDraw {
            graph.recordFirstFrameDrawn()
            reportFullyDrawn()
        }

        setContent {
            val settings by graph.settings.collectAsState()
            val startupMetrics by graph.startupMetrics.collectAsState()
            val deviceStoreState by graph.deviceStoreState.collectAsState()
            val activeTransfers by graph.activeTransfers.collectAsState()
            val pendingTransferCompletions by graph.pendingForegroundTransferCompletions.collectAsState()
            val scope = rememberCoroutineScope()
            var route by rememberSaveable(stateSaver = AppRoute.Saver) { mutableStateOf<AppRoute>(AppRoute.Home) }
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

                    val feedbackBar: @Composable () -> Unit = {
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
                            },
                            onShare = { target ->
                                val chooserTitle = localizedResources.getString(R.string.feedback_share_chooser)
                                when (target) {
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

                    Box(modifier = Modifier.fillMaxSize()) {
                        when (val current = route) {
                            AppRoute.Home -> HomeScreen(
                                isDarkTheme = effectiveDark,
                                settings = settings,
                                deviceStoreState = deviceStoreState,
                                activeTransfers = activeTransfers,
                                feedbackHost = feedbackBar,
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
                                onOpenSettings = { route = AppRoute.Settings },
                                onOpenDeviceSort = { route = AppRoute.DeviceSort },
                                onOpenDeviceSettings = { deviceId -> route = AppRoute.DeviceSettings(deviceId) },
                                onOpenTextComposer = { deviceId -> route = AppRoute.TextComposer(deviceId) },
                                onDiscoverDevice = ops::discoverDevice,
                                onPairDeviceAt = ops::pairDeviceAt,
                                onCreateFromMatch = ops::createProfileFromMatch,
                                onSaveDevice = { profile -> ops.saveDevice(profile) },
                                onDeleteDevice = ops::deleteDevice,
                                onToggleDeviceExpanded = ops::toggleDeviceExpanded,
                                onPingDevice = ops::pingDevice,
                                onCopyFromDevice = ops::copyFromDevice,
                                onPushClipboardToDevice = ops::pushClipboardToDevice,
                                onSyncClipboardWithDevice = ops::syncClipboardWithDevice,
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
                                    scope.launch { ops.reorderDevices(orderedIds) }
                                },
                            )

                            is AppRoute.DeviceSettings -> DeviceSettingsScreen(
                                device = devices.firstOrNull { it.id == current.deviceId },
                                existingDevices = devices,
                                onBack = { route = AppRoute.Home },
                                onSaveDevice = { updated -> ops.saveDevice(updated) },
                                onOpenCertificateDetail = { deviceId -> route = AppRoute.CertificateDetail(deviceId) },
                                onTestRelay = ops::testRelayConnection,
                                onPushRelayConfig = ops::pushRelayConfigToDevice,
                            )

                            is AppRoute.CertificateDetail -> CertificateDetailScreen(
                                device = devices.firstOrNull { it.id == current.deviceId },
                                onBack = { route = AppRoute.DeviceSettings(current.deviceId) },
                                onSaveCertificate = { device, pem ->
                                    scope.launch { ops.saveDevice(device.copy(trustedCertificatePem = pem)) }
                                },
                            )

                            is AppRoute.TextComposer -> TextComposerScreen(
                                device = devices.firstOrNull { it.id == current.deviceId },
                                onBack = { route = AppRoute.Home },
                                onSendText = ops::sendTextToDevice,
                            )
                        }

                        // HomeScreen positions the feedback bar inside its Scaffold above the FAB;
                        // secondary screens render the same host as a non-blocking bottom overlay.
                        if (route != AppRoute.Home) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .navigationBarsPadding()
                                    .imePadding(),
                            ) {
                                feedbackBar()
                            }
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
}
