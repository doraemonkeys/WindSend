package com.doraemon.windsend

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.diagnostics.CrashDiagnosticHandler
import com.doraemon.windsend.diagnostics.CrashMarker
import com.doraemon.windsend.diagnostics.DiagnosticEvent
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.platform.FileActionLauncher
import com.doraemon.windsend.platform.FilePickerLaunchCoordinator
import com.doraemon.windsend.platform.PickerDiagnosticEvent
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.runtime.AppGraph
import com.doraemon.windsend.runtime.AppUiSettings
import com.doraemon.windsend.runtime.ClipboardReceipt
import com.doraemon.windsend.runtime.StartupMetrics
import com.doraemon.windsend.transfer.ActiveTransferState
import com.doraemon.windsend.transfer.TransferCompletionEvent
import com.doraemon.windsend.ui.device.CertificateDetailScreen
import com.doraemon.windsend.ui.device.DeviceSettingsScreen
import com.doraemon.windsend.ui.device.DeviceSortScreen
import com.doraemon.windsend.ui.device.TextComposerScreen
import com.doraemon.windsend.ui.diagnostics.DiagnosticsScreen
import com.doraemon.windsend.ui.history.HistoryScreen
import com.doraemon.windsend.ui.home.ActionFeedback
import com.doraemon.windsend.ui.home.ActionFeedbackBar
import com.doraemon.windsend.ui.home.FeedbackActions
import com.doraemon.windsend.ui.home.FeedbackOpenTarget
import com.doraemon.windsend.ui.home.FeedbackShareTarget
import com.doraemon.windsend.ui.home.FeedbackTimeout
import com.doraemon.windsend.ui.home.FeedbackTitle
import com.doraemon.windsend.ui.home.HomeFeedbackMapper
import com.doraemon.windsend.ui.home.HomeScreen
import com.doraemon.windsend.ui.settings.SettingsScreen
import com.doraemon.windsend.ui.sync.ClipboardSyncScreen
import com.doraemon.windsend.ui.theme.ThemePreference
import kotlinx.coroutines.launch

/**
 * Root Compose navigation shell and shared [ActionFeedbackBar] host for [MainActivity], separated
 * from Android Activity lifecycle & splash-gate plumbing so both remain compact and readable.
 */
@Composable
internal fun MainAppContent(
    activityContext: Context,
    graph: AppGraph,
    route: AppRoute,
    onRouteChange: (AppRoute) -> Unit,
    effectiveDark: Boolean,
    settings: AppUiSettings,
    startupMetrics: StartupMetrics,
    deviceStoreState: DeviceStoreState,
    devices: List<DeviceProfile>,
    activeTransfers: Map<String, ActiveTransferState>,
    pendingTransferCompletions: List<TransferCompletionEvent>,
    pendingCrashNotice: CrashMarker?,
    onAcknowledgeCrashNotice: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onOpenNotificationSettings: () -> Unit,
    onExportDiagnostics: suspend () -> Result<Unit>,
    onExportFilteredDiagnostics: suspend (
        events: List<DiagnosticEvent>,
        filterSummary: String,
        deviceNamesById: Map<String, String>,
    ) -> Result<Unit>,
) {
    val localizedResources = LocalResources.current
    val settingsStore = graph.settingsStore
    var feedbackSeq by remember { mutableLongStateOf(0L) }
    var activeFeedback by remember { mutableStateOf<ActionFeedback?>(null) }

    fun postFeedback(feedback: ActionFeedback) {
        feedbackSeq += 1L
        activeFeedback = feedback.copy(id = feedbackSeq)
    }

    // Consume foreground transfer completion events at the Activity root so results
    // are surfaced immediately even while viewing Settings, History, Device Settings, or Composer.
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

    // A crash notice must not shift Home cards or block immediate Copy/Push taps.
    LaunchedEffect(pendingCrashNotice, route, localizedResources) {
        if (pendingCrashNotice == null) return@LaunchedEffect
        if (route !is AppRoute.Diagnostics) {
            postFeedback(
                ActionFeedback(
                    id = 0L,
                    message = localizedResources.getString(R.string.diagnostics_previous_crash_notice),
                    isError = true,
                    diagnosticOpId = CrashDiagnosticHandler.EVENT_UNCAUGHT_EXCEPTION,
                ),
            )
        }
        onAcknowledgeCrashNotice()
    }

    fun navigateBack(fromRoute: AppRoute) {
        if (fromRoute is AppRoute.ClipboardSync) {
            graph.releaseClipboardSync(fromRoute.deviceId)
        }
        onRouteChange(fromRoute.parent())
    }

    var trackedSyncDeviceId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(route) {
        val activeDeviceId = when (route) {
            is AppRoute.ClipboardSync -> route.deviceId
            is AppRoute.Diagnostics -> (route.returnRoute as? AppRoute.ClipboardSync)?.deviceId
            else -> null
        }
        val previous = trackedSyncDeviceId
        if (previous != null && previous != activeDeviceId) {
            graph.releaseClipboardSync(previous)
        }
        trackedSyncDeviceId = activeDeviceId
    }

    BackHandler(enabled = route != AppRoute.Home) {
        navigateBack(route)
    }

    // Keep a single timeout when a result follows the user into another screen.
    val useTitle = route is AppRoute.TextComposer && LocalWindowInfo.current.containerDpSize.let { window ->
        window.height < MIN_OVERLAY_HEIGHT && window.width >= MIN_SPLIT_TITLE_WIDTH
    }
    val feedbackScope = rememberCoroutineScope()
    val feedbackActions = FeedbackActions(
        onCopy = copy@{ target ->
            // The bar can still be animating out after dismissal or replacement.
            if (activeFeedback?.copyTarget !== target) return@copy
            val requestedAt = System.currentTimeMillis()
            feedbackScope.launch(DiagnosticOperationContext(target.opId)) {
                graph.diagnostics.record(
                    level = DiagnosticLevel.INFO,
                    stage = DiagnosticStage.UI,
                    event = "ui.clipboard.copy_received",
                    opId = target.opId,
                )
                val result = graph.clipboardBridge.publish(target.clip, requestedAt)
                if (activeFeedback?.copyTarget === target) {
                    postFeedback(
                        HomeFeedbackMapper.fromReceipt(
                            localizedResources,
                            ClipboardReceipt.Received(target.clip, result),
                            target.opId,
                        ),
                    )
                }
            }
        },
        onOpen = { target ->
            val opened = when (target) {
                is FeedbackOpenTarget.SingleFile -> {
                    FileActionLauncher.openFile(activityContext, target.uri, target.mimeType)
                }

                is FeedbackOpenTarget.SavedDirectory -> {
                    FileActionLauncher.openSavedDirectory(
                        context = activityContext,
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
                    FileActionLauncher.shareText(activityContext, target.text, chooserTitle)
                }

                is FeedbackShareTarget.Files -> {
                    FileActionLauncher.shareFiles(
                        activityContext,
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
                onRouteChange(
                    AppRoute.Diagnostics(initialQuery = opId, returnRoute = route),
                )
            }
        } else {
            null
        },
        onDismiss = { activeFeedback = null },
    )
    FeedbackTimeout(activeFeedback, feedbackActions)
    val feedbackTitle: (@Composable () -> Unit)? = activeFeedback?.takeIf { useTitle }?.let { message ->
        { FeedbackTitle(message, feedbackActions) }
    }

    val saveableStateHolder = rememberSaveableStateHolder()
    val feedbackBottomClearance by animateDpAsState(
        targetValue = when (route) {
            is AppRoute.ClipboardSync -> SYNC_COMPOSER_FEEDBACK_CLEARANCE_DP
            else -> 0.dp
        },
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
                        feedback = activeFeedback.takeIf { route == AppRoute.Home },
                        feedbackActions = feedbackActions,
                        settings = settings,
                        deviceStoreState = deviceStoreState,
                        onRetryDeviceLoad = { graph.retryDeviceLoad() },
                        activeTransfers = activeTransfers,
                        onPostFeedback = ::postFeedback,
                        nextDiagnosticOpId = graph.diagnostics::nextOperationId,
                        onBeginDeviceAction = { deviceId, action ->
                            graph.diagnostics.startOperation(
                                stage = DiagnosticStage.UI,
                                event = "ui.device_action.start",
                                deviceId = deviceId,
                                fields = mapOf("action" to action),
                            )
                        },
                        onRecordPickerDiagnostic = { event -> recordPickerDiagnostic(graph, event) },
                        onToggleBrightness = {
                            val next = if (effectiveDark) ThemePreference.LIGHT else ThemePreference.DARK
                            settingsStore.updateThemePreference(next)
                        },
                        onSelectColorSeed = settingsStore::updateColorSeed,
                        onEnableDynamicColor = { settingsStore.updateUseDynamicColor(true) },
                        onOpenHistory = {
                            onRouteChange(AppRoute.TransferHistory(returnRoute = AppRoute.Home))
                        },
                        onOpenSettings = { onRouteChange(AppRoute.Settings) },
                        onOpenDiagnostics = { opId ->
                            onRouteChange(
                                AppRoute.Diagnostics(initialQuery = opId, returnRoute = AppRoute.Home),
                            )
                        },
                        onOpenDeviceSort = { onRouteChange(AppRoute.DeviceSort) },
                        onOpenDeviceSettings = { deviceId -> onRouteChange(AppRoute.DeviceSettings(deviceId)) },
                        onOpenTextComposer = { deviceId -> onRouteChange(AppRoute.TextComposer(deviceId)) },
                        onOpenClipboardSync = { deviceId -> onRouteChange(AppRoute.ClipboardSync(deviceId)) },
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
                        onCopyFromDevice = { graph.deviceOperations.copyFromDevice(it) },
                        onPushClipboardToDevice = { deviceId ->
                            graph.deviceOperations.pushClipboardToDevice(deviceId)
                        },
                        onSyncClipboardWithDevice = { graph.deviceOperations.syncClipboardWithDevice(it) },
                        onUploadFilesToDevice = { deviceId, uris, operation ->
                            graph.startFileUpload(deviceId = deviceId, uris = uris, operation = operation)
                        },
                        onUploadFolderToDevice = { deviceId, treeUri, operation ->
                            graph.startFolderUpload(deviceId = deviceId, treeUri = treeUri, operation = operation)
                        },
                        onCancelDeviceTransfer = graph::cancelDeviceTransfer,
                    )

                    AppRoute.Settings -> SettingsScreen(
                        settings = settings,
                        devices = devices,
                        startupMetrics = startupMetrics,
                        recordedEventCount = graph.diagnostics.recordedCount(),
                        onBack = { onRouteChange(AppRoute.Home) },
                        onLocalDeviceNameChanged = settingsStore::updateLocalDeviceName,
                        onFileSaveTreeChanged = settingsStore::updateFileSaveTreeUri,
                        onImageSaveTreeChanged = settingsStore::updateImageSaveTreeUri,
                        onFilePickerPreferenceChanged = settingsStore::updateFilePickerPreference,
                        onPullSyncTargetChanged = settingsStore::updatePullSyncTarget,
                        onEnableTransferNotifications = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                !settingsStore.settings.value.notificationPermissionPrompted
                            ) {
                                settingsStore.markNotificationPermissionPrompted()
                                onRequestNotificationPermission()
                            } else {
                                onOpenNotificationSettings()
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
                        onHistoryMaxDaysChanged = settingsStore::updateHistoryMaxDays,
                        onHistoryMaxCountChanged = settingsStore::updateHistoryMaxCount,
                        onOpenHistory = {
                            onRouteChange(AppRoute.TransferHistory(returnRoute = AppRoute.Settings))
                        },
                        onDiagnosticLevelChanged = settingsStore::updateDiagnosticMinLevel,
                        onOpenDiagnostics = {
                            onRouteChange(
                                AppRoute.Diagnostics(initialQuery = "", returnRoute = AppRoute.Settings),
                            )
                        },
                        onPostFeedback = ::postFeedback,
                        nextDiagnosticOpId = graph.diagnostics::nextOperationId,
                        onRecordPickerFailure = { purpose, opId, err ->
                            recordPickerDiagnostic(
                                graph = graph,
                                event = PickerDiagnosticEvent(
                                    level = DiagnosticLevel.ERROR,
                                    event = "ui.folder_picker.launch_failed",
                                    opId = opId,
                                    errorKind = FilePickerLaunchCoordinator.classifyLaunchError(err),
                                    fields = mapOf(
                                        "purpose" to purpose,
                                        "action" to Intent.ACTION_OPEN_DOCUMENT_TREE,
                                        "errorType" to err::class.java.simpleName,
                                        "errorMessage" to (err.message ?: "no message"),
                                    ),
                                ),
                            )
                        },
                    )

                    is AppRoute.Diagnostics -> DiagnosticsScreen(
                        recorder = graph.diagnostics,
                        startupMetrics = startupMetrics,
                        devices = devices,
                        initialQuery = current.initialQuery,
                        deepLinkToken = current.deepLinkToken,
                        onBack = { onRouteChange(current.parent()) },
                        onCopyEvent = { text ->
                            graph.clipboardBridge.writeText("WindSend Diagnostics", text)
                        },
                        onExportBundle = onExportDiagnostics,
                        onExportFilteredBundle = onExportFilteredDiagnostics,
                    )

                    AppRoute.DeviceSort -> DeviceSortScreen(
                        devices = devices,
                        onBack = { onRouteChange(AppRoute.Home) },
                        onConfirmOrder = { orderedIds ->
                            graph.deviceOperations.reorderDevicesAsync(orderedIds)
                        },
                    )

                    is AppRoute.TransferHistory -> HistoryScreen(
                        repository = graph.transferHistory,
                        settings = settings,
                        devices = devices,
                        nextDiagnosticOpId = graph.diagnostics::nextOperationId,
                        onRecordActionFailure = { deviceId, opId, err ->
                            recordUiFailure(graph, "ui.history_resend.failed", deviceId, opId, err)
                        },
                        onRecordLoadFailure = { err ->
                            recordUiFailure(graph, "ui.history_query.failed", deviceId = null, opId = null, err = err)
                        },
                        onCopyText = { text ->
                            graph.clipboardBridge.writeText("WindSend", text)
                        },
                        onCopyImage = { uri, fileName, mimeType ->
                            graph.clipboardBridge.writeImageFromUri(uri, fileName, mimeType) != null
                        },
                        onSendTextToDevice = { deviceId, text ->
                            graph.deviceOperations.sendTextToDevice(deviceId, text)
                        },
                        onUploadFilesToDevice = { deviceId, uris, uriAccess ->
                            graph.startFileUpload(
                                deviceId = deviceId,
                                uris = uris,
                                uriAccess = uriAccess,
                            )
                        },
                        onPostFeedback = ::postFeedback,
                        onOpenDiagnostics = { opId ->
                            onRouteChange(
                                AppRoute.Diagnostics(initialQuery = opId, returnRoute = current),
                            )
                        },
                        onBack = { onRouteChange(current.parent()) },
                    )

                    is AppRoute.DeviceSettings -> DeviceSettingsScreen(
                        device = devices.firstOrNull { it.id == current.deviceId },
                        existingDevices = devices,
                        nextDiagnosticOpId = graph.diagnostics::nextOperationId,
                        onRecordActionFailure = { deviceId, opId, err ->
                            recordUiFailure(graph, "ui.relay_push.failed", deviceId, opId, err)
                        },
                        onOpenDiagnostics = { opId ->
                            onRouteChange(
                                AppRoute.Diagnostics(
                                    initialQuery = opId,
                                    returnRoute = AppRoute.DeviceSettings(current.deviceId),
                                ),
                            )
                        },
                        onBack = { onRouteChange(AppRoute.Home) },
                        onUpdateDevice = { deviceId, transform ->
                            graph.deviceOperations.updateDeviceAsync(deviceId, transform)
                        },
                        onOpenCertificateDetail = { deviceId ->
                            onRouteChange(AppRoute.CertificateDetail(deviceId))
                        },
                        onTestRelay = { host, port, secret, cached ->
                            graph.deviceOperations.testRelayConnection(host, port, secret, cached)
                        },
                        onPushRelayConfig = { draft ->
                            graph.deviceOperations.pushRelayConfigToDevice(draft)
                        },
                    )

                    is AppRoute.CertificateDetail -> CertificateDetailScreen(
                        device = devices.firstOrNull { it.id == current.deviceId },
                        onBack = { onRouteChange(AppRoute.DeviceSettings(current.deviceId)) },
                        onSaveCertificate = { device, pem ->
                            graph.deviceOperations.updateDeviceAsync(device.id) {
                                it.copy(trustedCertificatePem = pem)
                            }
                        },
                    )

                    is AppRoute.TextComposer -> TextComposerScreen(
                        feedbackTitle = feedbackTitle,
                        device = devices.firstOrNull { it.id == current.deviceId },
                        nextDiagnosticOpId = graph.diagnostics::nextOperationId,
                        onRecordSendFailure = { deviceId, opId, err ->
                            recordUiFailure(graph, "ui.text_composer.failed", deviceId, opId, err)
                        },
                        onOpenDiagnostics = { opId ->
                            onRouteChange(
                                AppRoute.Diagnostics(
                                    initialQuery = opId,
                                    returnRoute = AppRoute.TextComposer(current.deviceId),
                                ),
                            )
                        },
                        onBack = { onRouteChange(AppRoute.Home) },
                        onSendText = { deviceId, text ->
                            graph.deviceOperations.sendTextToDevice(deviceId, text)
                        },
                    )

                    is AppRoute.ClipboardSync -> {
                        val hasDevice = devices.any { it.id == current.deviceId }
                        val controller = remember(current.deviceId, hasDevice) {
                            if (hasDevice) graph.acquireClipboardSync(current.deviceId) else null
                        }
                        ClipboardSyncScreen(
                            controller = controller,
                            onBack = { navigateBack(current) },
                            onOpenDiagnostics = { query ->
                                onRouteChange(
                                    AppRoute.Diagnostics(
                                        initialQuery = query,
                                        returnRoute = AppRoute.ClipboardSync(current.deviceId),
                                    ),
                                )
                            },
                            onPostFeedback = ::postFeedback,
                        )
                    }
                }
            }
        }

        if (route != AppRoute.Home && !useTitle) {
            ActionFeedbackBar(
                feedback = activeFeedback,
                actions = feedbackActions,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(bottom = feedbackBottomClearance),
            )
        }
    }
}

private fun recordUiFailure(
    graph: AppGraph,
    event: String,
    deviceId: String?,
    opId: String?,
    err: Throwable,
) {
    graph.diagnostics.record(
        level = DiagnosticLevel.ERROR,
        stage = DiagnosticStage.UI,
        event = event,
        opId = opId?.takeIf { it.isNotBlank() },
        deviceId = deviceId?.takeIf { it.isNotBlank() },
        errorKind = UserErrorMessageMapper.classifyErrorKind(err),
        fields = mapOf(
            "errorType" to err::class.java.simpleName,
            "errorMessage" to (err.message ?: "no message"),
        ),
    )
}

private fun recordPickerDiagnostic(
    graph: AppGraph,
    event: PickerDiagnosticEvent,
) {
    graph.diagnostics.record(
        level = event.level,
        stage = DiagnosticStage.UI,
        event = event.event,
        opId = event.opId?.takeIf { it.isNotBlank() },
        deviceId = event.deviceId?.takeIf { it.isNotBlank() },
        errorKind = event.errorKind,
        fields = event.fields,
    )
}

private const val ROUTE_TRANSITION_MS: Int = 200
private const val ROUTE_FADE_MS: Int = 160
private val MIN_OVERLAY_HEIGHT = 600.dp
private val MIN_SPLIT_TITLE_WIDTH = 600.dp
private val SYNC_COMPOSER_FEEDBACK_CLEARANCE_DP = 76.dp
