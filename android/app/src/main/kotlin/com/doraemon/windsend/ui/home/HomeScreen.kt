package com.doraemon.windsend.ui.home

import android.net.Uri
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.retain.RetainedEffect
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.OperationTrace
import com.doraemon.windsend.diagnostics.RequestTiming
import com.doraemon.windsend.platform.FileActionLauncher
import com.doraemon.windsend.platform.PickerDiagnosticEvent
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.client.MatchOutcome
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.runtime.AppUiSettings
import com.doraemon.windsend.runtime.ClipboardReceipt
import com.doraemon.windsend.runtime.ClipboardRequest
import com.doraemon.windsend.runtime.CopyActionResult
import com.doraemon.windsend.runtime.PushActionResult
import com.doraemon.windsend.transfer.ActiveTransferState
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth
import com.doraemon.windsend.ui.layout.withoutBottom
import com.doraemon.windsend.ui.theme.AppColorSeed
import com.doraemon.windsend.ui.theme.scaffoldTopBarColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * High-frequency primary surface modeled directly after WindSend's existing home shell:
 * TopAppBar + immediate Device List canvas (pull-to-refresh swaps clipboard) + Add Device FAB.
 *
 * Diagnostics, save-directory customization, and device configuration stay tucked behind dedicated
 * screens so low-frequency controls never crowd the primary Copy / Push / Transfer workflow.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HomeScreen(
    isDarkTheme: Boolean,
    feedback: ActionFeedback?,
    feedbackActions: FeedbackActions,
    settings: AppUiSettings,
    deviceStoreState: DeviceStoreState,
    onRetryDeviceLoad: () -> Unit,
    activeTransfers: Map<String, ActiveTransferState>,
    onPostFeedback: (ActionFeedback) -> Unit,
    nextDiagnosticOpId: () -> String,
    onBeginDeviceAction: (deviceId: String, action: String) -> OperationTrace,
    onRecordPickerDiagnostic: (PickerDiagnosticEvent) -> Unit,
    onToggleBrightness: () -> Unit,
    onSelectColorSeed: (AppColorSeed) -> Unit,
    onEnableDynamicColor: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenDiagnostics: (String) -> Unit,
    onOpenDeviceSort: () -> Unit,
    onOpenDeviceSettings: (String) -> Unit,
    onOpenTextComposer: (String) -> Unit,
    onOpenClipboardSync: (String) -> Unit,
    onDiscoverDevice: suspend () -> MatchOutcome,
    onPairDeviceAt: suspend (DeviceEndpoint) -> MatchOutcome,
    onCreateFromMatch: (
        outcome: MatchOutcome,
        autoSelect: Boolean,
        customName: String?,
        updateExistingDevice: DeviceProfile?,
    ) -> DeviceProfile,
    onSaveDevice: (DeviceProfile) -> Unit,
    onDeleteDevice: (String) -> Unit,
    onToggleDeviceExpanded: (String, Boolean) -> Unit,
    onPingDevice: suspend (String) -> Unit,
    onCopyFromDevice: suspend (ClipboardRequest) -> CopyActionResult,
    onPushClipboardToDevice: suspend (String) -> PushActionResult,
    onSyncClipboardWithDevice: suspend (ClipboardRequest) -> ClipboardReceipt,
    onUploadFilesToDevice: (String, List<Uri>, DiagnosticOperationContext) -> Unit,
    onUploadFolderToDevice: (String, Uri, DiagnosticOperationContext) -> Unit,
    onCancelDeviceTransfer: (String) -> Unit,
) {
    val context = LocalContext.current
    val layoutDirection = LocalLayoutDirection.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()

    var showColorMenu by remember { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var showAboutDialog by remember { mutableStateOf(false) }
    var pairing by retain { mutableStateOf<PairingSession?>(null) }
    var deletingDevice by remember { mutableStateOf<DeviceProfile?>(null) }
    var busyDeviceIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var pullRefreshingDeviceId by remember { mutableStateOf<String?>(null) }

    val filePickers = rememberHomeFilePickers(
        onUploadFilesToDevice = onUploadFilesToDevice,
        onUploadFolderToDevice = onUploadFolderToDevice,
        onPostFeedback = onPostFeedback,
        nextDiagnosticOpId = nextDiagnosticOpId,
        onRecordPickerDiagnostic = onRecordPickerDiagnostic,
    )

    val devices = (deviceStoreState as? DeviceStoreState.Ready)?.devices.orEmpty()

    fun runDeviceTask(
        device: DeviceProfile,
        action: String,
        fromPullRefresh: Boolean = false,
        task: suspend (opId: String) -> ActionFeedback?,
    ) {
        if (device.id in busyDeviceIds) return
        val timing = RequestTiming("home_tap")
        val trace = onBeginDeviceAction(device.id, action)
        val opId = trace.opId
        busyDeviceIds = busyDeviceIds + device.id
        if (fromPullRefresh) pullRefreshingDeviceId = device.id
        scope.launch(DiagnosticOperationContext(opId, timing)) {
            try {
                val feedback = task(opId)
                when {
                    feedback == null -> trace.complete("ui.device_action.transfer_submitted")
                    feedback.isError -> trace.milestone("ui.device_action.feedback_error", DiagnosticLevel.WARN)
                    else -> trace.complete("ui.device_action.complete")
                }
                if (feedback != null) onPostFeedback(feedback)
            } catch (err: CancellationException) {
                trace.milestone("ui.device_action.cancelled", DiagnosticLevel.INFO)
                throw err
            } catch (err: Throwable) {
                trace.fail(
                    errorKind = UserErrorMessageMapper.classifyErrorKind(err),
                    event = "ui.device_action.failed",
                    fields = mapOf("errorType" to err::class.java.simpleName),
                )
                onPostFeedback(HomeFeedbackMapper.fromError(resources, err, diagnosticOpId = opId))
            } finally {
                busyDeviceIds = busyDeviceIds - device.id
                if (pullRefreshingDeviceId == device.id) pullRefreshingDeviceId = null
            }
        }
    }

    fun triggerSync(device: DeviceProfile, fromPullRefresh: Boolean) {
        val request = ClipboardRequest(device.id)
        runDeviceTask(device, "syncClipboard", fromPullRefresh) { opId ->
            HomeFeedbackMapper.fromReceipt(
                opId = opId,
                resources = resources,
                swapPeer = device.name,
                result = onSyncClipboardWithDevice(request),
            )
        }
    }

    val listState = rememberLazyListState()
    val inTitle = devices.isNotEmpty() && homeFeedbackNeedsTitle(listState, feedback)
    val titleFeedback = feedback?.takeIf { inTitle }
    // On narrow screens keep More reachable and make room for the file actions. An already
    // open palette stays anchored if a background transfer finishes while choosing a color.
    val showThemeActions = titleFeedback == null || showColorMenu ||
        LocalWindowInfo.current.containerDpSize.width >= WIDTH_WITH_THEME_ACTIONS

    Scaffold(
        snackbarHost = {
            if (!inTitle) ActionFeedbackBar(feedback, feedbackActions)
        },
        topBar = {
            TopAppBar(
                colors = scaffoldTopBarColors(),
                title = {
                    if (titleFeedback == null) Text(stringResource(R.string.home_title))
                    else FeedbackTitle(titleFeedback, feedbackActions)
                },
                actions = {
                    if (showThemeActions) IconButton(onClick = onToggleBrightness) {
                        Icon(
                            painter = painterResource(
                                if (isDarkTheme) R.drawable.ic_light_mode else R.drawable.ic_dark_mode,
                            ),
                            contentDescription = stringResource(R.string.home_toggle_brightness),
                        )
                    }

                    if (showThemeActions) Box {
                        IconButton(onClick = { showColorMenu = true }) {
                            Icon(
                                painter = painterResource(R.drawable.ic_palette),
                                contentDescription = stringResource(R.string.home_select_color),
                            )
                        }
                        DropdownMenu(
                            expanded = showColorMenu,
                            onDismissRequest = { showColorMenu = false },
                        ) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.color_seed_dynamic)) },
                                    leadingIcon = {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_palette),
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                        )
                                    },
                                    trailingIcon = if (settings.useDynamicColor) {
                                        {
                                            Icon(
                                                imageVector = Icons.Outlined.Check,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                    enabled = !settings.useDynamicColor,
                                    onClick = {
                                        showColorMenu = false
                                        onEnableDynamicColor()
                                    },
                                )
                                HorizontalDivider()
                            }
                            AppColorSeed.entries.forEach { seed ->
                                val isActiveSeed = !settings.useDynamicColor && seed == settings.colorSeed
                                DropdownMenuItem(
                                    text = { Text(stringResource(seed.labelRes)) },
                                    leadingIcon = {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_color_lens),
                                            contentDescription = null,
                                            tint = seed.seedColor,
                                        )
                                    },
                                    trailingIcon = if (isActiveSeed) {
                                        {
                                            Icon(
                                                imageVector = Icons.Outlined.Check,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                    enabled = !isActiveSeed,
                                    onClick = {
                                        showColorMenu = false
                                        onSelectColorSeed(seed)
                                    },
                                )
                            }
                        }
                    }

                    Box {
                        IconButton(onClick = { showOverflowMenu = true }) {
                            Icon(
                                imageVector = Icons.Outlined.MoreVert,
                                contentDescription = stringResource(R.string.home_more_options),
                            )
                        }
                        DropdownMenu(
                            expanded = showOverflowMenu,
                            onDismissRequest = { showOverflowMenu = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.home_menu_settings)) },
                                leadingIcon = { Icon(Icons.Outlined.Settings, contentDescription = null) },
                                onClick = {
                                    showOverflowMenu = false
                                    onOpenSettings()
                                },
                            )
                            if (devices.size > 1) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.home_menu_sort)) },
                                    leadingIcon = {
                                        Icon(painterResource(R.drawable.ic_sort), contentDescription = null)
                                    },
                                    onClick = {
                                        showOverflowMenu = false
                                        onOpenDeviceSort()
                                    },
                                )
                            }
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.home_menu_history)) },
                                leadingIcon = {
                                    Icon(painterResource(R.drawable.ic_history), contentDescription = null)
                                },
                                onClick = {
                                    showOverflowMenu = false
                                    onOpenHistory()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.home_menu_about)) },
                                leadingIcon = { Icon(Icons.Outlined.Info, contentDescription = null) },
                                onClick = {
                                    showOverflowMenu = false
                                    showAboutDialog = true
                                },
                            )
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            if (deviceStoreState is DeviceStoreState.Ready) FloatingActionButton(
                onClick = { pairing = PairingSession() },
                shape = RoundedCornerShape(20.dp),
            ) {
                Icon(Icons.Outlined.Add, contentDescription = stringResource(R.string.home_add_device))
            }
        },
    ) { innerPadding ->
        when (deviceStoreState) {
            DeviceStoreState.Failed -> Column(
                modifier = Modifier.fillMaxSize().padding(innerPadding).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(stringResource(R.string.err_device_load_failed), textAlign = TextAlign.Center)
                TextButton(onClick = onRetryDeviceLoad) { Text(stringResource(R.string.common_retry)) }
                TextButton(onClick = { onOpenDiagnostics("devices.load.failed") }) {
                    Text(stringResource(R.string.feedback_action_diagnostics))
                }
            }

            DeviceStoreState.Loading -> {
                // Keep surface quiet during ~2-5ms async JSON hydration so empty state never flashes.
                Box(modifier = Modifier.fillMaxSize().padding(innerPadding))
            }

            is DeviceStoreState.Ready -> if (deviceStoreState.devices.isEmpty()) {
                EmptyDevicesCanvas(modifier = Modifier.fillMaxSize().padding(innerPadding))
            } else {
                val pullSyncTarget = settings.pullSyncTarget.resolve(deviceStoreState.devices)
                val listContentPadding = PaddingValues(
                    start = 12.dp,
                    end = 12.dp,
                    top = 8.dp,
                    bottom = HOME_LIST_BOTTOM_CLEARANCE_DP + innerPadding.calculateBottomPadding(),
                )
                val deviceListContent: @Composable (Modifier) -> Unit = { listModifier ->
                    LazyColumn(
                        state = listState,
                        modifier = listModifier,
                        contentPadding = listContentPadding,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        items(items = deviceStoreState.devices, key = { it.id }) { device ->
                            Box(
                                modifier = Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.TopCenter,
                            ) {
                                Box(modifier = Modifier.centeredMaxContentWidth()) {
                                    DeviceCard(
                                        device = device,
                                        isBusy = device.id in busyDeviceIds,
                                        showBusyIndicator = device.id in busyDeviceIds &&
                                            device.id != pullRefreshingDeviceId,
                                        activeTransfer = activeTransfers[device.id],
                                        onToggleExpanded = { expanded -> onToggleDeviceExpanded(device.id, expanded) },
                                        onCopy = {
                                            val request = ClipboardRequest(device.id)
                                            runDeviceTask(device, "copy") { opId ->
                                                HomeFeedbackMapper.fromCopyResult(
                                                    opId = opId,
                                                    resources = resources,
                                                    result = onCopyFromDevice(request),
                                                )
                                            }
                                        },
                                        onPush = {
                                            runDeviceTask(device, "push") {
                                                HomeFeedbackMapper.fromPushResult(
                                                    resources = resources,
                                                    device = device,
                                                    result = onPushClipboardToDevice(device.id),
                                                )
                                            }
                                        },
                                        onTransferFile = {
                                            filePickers.pickFiles(
                                                deviceId = device.id,
                                                preference = settings.filePickerPreference,
                                            )
                                        },
                                        onTransferMedia = {
                                            filePickers.pickVisualMedia(deviceId = device.id)
                                        },
                                        onTransferFolder = {
                                            filePickers.pickFolder(deviceId = device.id)
                                        },
                                        onCancelTransfer = { onCancelDeviceTransfer(device.id) },
                                        onQuickText = { onOpenTextComposer(device.id) },
                                        onPing = {
                                            runDeviceTask(device, "ping") {
                                                onPingDevice(device.id)
                                                ActionFeedback(
                                                    id = 0L,
                                                    message = resources.getString(R.string.device_ping_success, device.name),
                                                )
                                            }
                                        },
                                        onSyncClipboard = { triggerSync(device, fromPullRefresh = false) },
                                        onOpenClipboardSync = { onOpenClipboardSync(device.id) },
                                        onEdit = { onOpenDeviceSettings(device.id) },
                                        onDelete = { deletingDevice = device },
                                    )
                                }
                            }
                        }
                    }
                }
                val scrollContainerModifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding.withoutBottom(layoutDirection))
                if (pullSyncTarget != null) {
                    PullToRefreshBox(
                        isRefreshing = pullRefreshingDeviceId != null,
                        onRefresh = { triggerSync(pullSyncTarget, fromPullRefresh = true) },
                        modifier = scrollContainerModifier,
                    ) {
                        deviceListContent(Modifier.fillMaxSize())
                    }
                } else {
                    deviceListContent(scrollContainerModifier)
                }
            }
        }
    }

    pairing?.let { session ->
        RetainedEffect(session) { onRetire { session.close() } }
        AddDeviceDialog(
            session = session,
            existingDevices = devices,
            nextDiagnosticOpId = nextDiagnosticOpId,
            onDiscover = onDiscoverDevice,
            onPairAt = onPairDeviceAt,
            onCreateFromMatch = onCreateFromMatch,
            onSaveProfile = { profile ->
                pairing = null
                onSaveDevice(profile)
            },
            onOpenDiagnostics = { opId ->
                pairing = null
                onOpenDiagnostics(opId)
            },
            onDismiss = { pairing = null },
        )
    }

    deletingDevice?.let { target ->
        AlertDialog(
            onDismissRequest = { deletingDevice = null },
            title = { Text(stringResource(R.string.device_delete_title)) },
            text = { Text(stringResource(R.string.device_delete_message, target.name)) },
            dismissButton = {
                TextButton(onClick = { deletingDevice = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        deletingDevice = null
                        onDeleteDevice(target.id)
                    },
                ) {
                    Text(stringResource(R.string.common_delete))
                }
            },
        )
    }

    if (showAboutDialog) {
        AboutDialog(
            onOpenUrl = { url ->
                if (!FileActionLauncher.openUrl(context, url)) {
                    onPostFeedback(
                        ActionFeedback(
                            id = 0L,
                            message = resources.getString(R.string.about_open_url_failed),
                            isError = true,
                        ),
                    )
                }
            },
            onDismiss = { showAboutDialog = false },
        )
    }
}

@Composable
private fun EmptyDevicesCanvas(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_devices),
            contentDescription = null,
            modifier = Modifier.size(56.dp),
            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.78f),
        )
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = stringResource(R.string.home_empty_title),
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.home_empty_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

private val HOME_LIST_BOTTOM_CLEARANCE_DP = 88.dp
private val WIDTH_WITH_THEME_ACTIONS = 500.dp
