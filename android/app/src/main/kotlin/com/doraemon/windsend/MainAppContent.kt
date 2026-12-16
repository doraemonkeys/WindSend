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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.RetainedEffect
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.diagnostics.CrashDiagnosticHandler
import com.doraemon.windsend.diagnostics.CrashMarker
import com.doraemon.windsend.diagnostics.DiagnosticEvent
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.platform.FileActionLauncher
import com.doraemon.windsend.platform.FilePickerLaunchCoordinator
import com.doraemon.windsend.platform.PickerDiagnosticEvent
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.runtime.AppGraph
import com.doraemon.windsend.runtime.AppUiSettings
import com.doraemon.windsend.runtime.StartupMetrics
import com.doraemon.windsend.shortcut.PinShortcutDialog
import com.doraemon.windsend.shortcut.ShortcutTarget
import com.doraemon.windsend.shortcut.refreshShortcutLabels
import com.doraemon.windsend.transfer.ActiveTransferState
import com.doraemon.windsend.transfer.TransferCompletionEvent
import com.doraemon.windsend.ui.device.CertificateDetailScreen
import com.doraemon.windsend.ui.device.DeviceSettingsScreen
import com.doraemon.windsend.ui.device.DeviceSortScreen
import com.doraemon.windsend.ui.device.TextComposerScreen
import com.doraemon.windsend.ui.device.rememberComposerDrafts
import com.doraemon.windsend.ui.diagnostics.DiagnosticsScreen
import com.doraemon.windsend.ui.history.HistoryScreen
import com.doraemon.windsend.ui.home.ActionFeedback
import com.doraemon.windsend.ui.home.ActionFeedbackBar
import com.doraemon.windsend.ui.home.FeedbackActions
import com.doraemon.windsend.ui.home.FeedbackOpenTarget
import com.doraemon.windsend.ui.home.FeedbackShareTarget
import com.doraemon.windsend.ui.home.FeedbackTimeout
import com.doraemon.windsend.ui.home.HomeFeedbackMapper
import com.doraemon.windsend.ui.home.HomeScreen
import com.doraemon.windsend.ui.home.MainActionSession
import com.doraemon.windsend.ui.settings.SettingsScreen
import com.doraemon.windsend.ui.sync.ClipboardSyncScreen
import com.doraemon.windsend.ui.theme.ThemePreference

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
    val localizedContext = LocalContext.current
    val shortcutNames = remember(devices) { devices.associate { it.id to it.name } }
    LaunchedEffect(shortcutNames, localizedContext) {
        refreshShortcutLabels(localizedContext, shortcutNames, graph.diagnostics)
    }
    var pinTarget by remember { mutableStateOf<ShortcutTarget?>(null) }
    pinTarget?.let { target ->
        PinShortcutDialog(target, devices, graph.diagnostics, onDismiss = { pinTarget = null })
    }
    // Keep only app-scoped dependencies across windows. Device and clipboard services stay
    // lazy so taking ownership of actions doesn't move initialization onto the first frame.
    val actions = retain {
        MainActionSession(
            diagnostics = graph.diagnostics,
            clipboardAction = { direction, request -> graph.deviceOperations.runClipboardAction(direction, request) },
            routeCompletion = { graph.transferCoordinator.routeCompletion(it) },
            swap = { graph.deviceOperations.syncClipboardWithDevice(it) },
            ping = { graph.deviceOperations.pingDevice(it) },
            clipboard = { clip, started -> graph.clipboardBridge.publish(clip, started) },
        )
    }
    RetainedEffect(actions) { onRetire { actions.close() } }
    val entry = actions.feedback
    val activeFeedback = remember(entry, localizedResources) {
        entry?.let { HomeFeedbackMapper.resolve(localizedResources, it) }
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
        actions.postFeedback(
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
            actions.postFeedback(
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

    val feedbackActions = FeedbackActions(
        onCopy = actions::copyReceived,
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
                actions.postFeedback(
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
                actions.postFeedback(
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
        onDismiss = { actions.dismiss(entry) },
    )
    FeedbackTimeout(activeFeedback, feedbackActions)

    val saveableStateHolder = rememberSaveableStateHolder()
    val composerDrafts = rememberComposerDrafts { deviceId, characterCount ->
        graph.diagnostics.record(
            level = DiagnosticLevel.DEBUG,
            stage = DiagnosticStage.UI,
            event = "ui.text_composer.draft_memory_only",
            deviceId = deviceId,
            fields = mapOf("characterCount" to characterCount.toString()),
        )
    }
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
                        actions = actions,
                        nextDiagnosticOpId = graph.diagnostics::nextOperationId,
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
                        onOpenShortcuts = { pinTarget = it },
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
                        onVpnRoutingChanged = settingsStore::updateVpnRouting,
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
                        onPostFeedback = actions::postFeedback,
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
                        pullSyncTarget = settings.pullSyncTarget,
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
                        onPostFeedback = actions::postFeedback,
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
                        drafts = composerDrafts,
                        feedback = activeFeedback.takeIf { route == current },
                        feedbackActions = feedbackActions,
                        onNoClipboardText = {
                            actions.postFeedback(
                                ActionFeedback(
                                    id = 0L,
                                    message = localizedResources.getString(R.string.text_composer_no_clipboard_text),
                                    isError = true,
                                ),
                            )
                        },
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
                            onPostFeedback = actions::postFeedback,
                        )
                    }
                }
            }
        }

        if (route != AppRoute.Home && route !is AppRoute.TextComposer) {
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
private val SYNC_COMPOSER_FEEDBACK_CLEARANCE_DP = 76.dp
