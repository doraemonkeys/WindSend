package com.doraemon.windsend.ui.home

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.doraemon.windsend.BuildConfig
import com.doraemon.windsend.R
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.platform.FileActionLauncher
import com.doraemon.windsend.protocol.client.MatchOutcome
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import com.doraemon.windsend.runtime.CopyActionResult
import com.doraemon.windsend.runtime.PushActionResult
import com.doraemon.windsend.runtime.SyncActionResult
import com.doraemon.windsend.transfer.ActiveTransferState
import com.doraemon.windsend.transfer.CompletedTransfer
import com.doraemon.windsend.transfer.TransferCompletionEvent
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.transfer.TransferFormatting
import com.doraemon.windsend.transfer.TransferOutcome
import com.doraemon.windsend.ui.theme.AppColorSeed
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch

/**
 * High-frequency primary surface modeled directly after WindSend's existing home shell:
 * TopAppBar + immediate Device List canvas (pull-to-refresh swaps clipboard) + Add Device FAB.
 *
 * Diagnostics, save-directory customization, and debug tooling stay intentionally tucked inside
 * Settings so low-frequency controls never crowd the primary Copy / Push / Transfer workflow.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    isDarkTheme: Boolean,
    selectedSeed: AppColorSeed,
    fileSaveTreeUri: String?,
    imageSaveTreeUri: String?,
    deviceStoreState: DeviceStoreState,
    activeTransfers: Map<String, ActiveTransferState>,
    transferCompletions: SharedFlow<TransferCompletionEvent>,
    onToggleBrightness: () -> Unit,
    onSelectColorSeed: (AppColorSeed) -> Unit,
    onOpenSettings: () -> Unit,
    onDiscoverDevice: suspend () -> MatchOutcome,
    onPairDeviceAt: suspend (DeviceEndpoint) -> MatchOutcome,
    onCreateFromMatch: (MatchOutcome, Boolean) -> DeviceProfile,
    onSaveDevice: suspend (DeviceProfile) -> Unit,
    onDeleteDevice: suspend (String) -> Unit,
    onToggleDeviceExpanded: (String, Boolean) -> Unit,
    onPingDevice: suspend (String) -> Unit,
    onCopyFromDevice: suspend (String) -> CopyActionResult,
    onPushClipboardToDevice: suspend (String) -> PushActionResult,
    onSendTextToDevice: suspend (String, String) -> Unit,
    onSyncClipboardWithDevice: suspend (String) -> SyncActionResult,
    onUploadFilesToDevice: (String, List<Uri>) -> Unit,
    onUploadFolderToDevice: (String, Uri) -> Unit,
    onCancelDeviceTransfer: (String) -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()

    var feedbackSeq by remember { mutableLongStateOf(0L) }
    var activeFeedback by remember { mutableStateOf<ActionFeedback?>(null) }

    fun postFeedback(
        message: String,
        isError: Boolean = false,
        openTarget: FeedbackOpenTarget? = null,
        shareTarget: FeedbackShareTarget? = null,
    ) {
        feedbackSeq += 1L
        activeFeedback = ActionFeedback(
            id = feedbackSeq,
            message = message,
            isError = isError,
            openTarget = openTarget,
            shareTarget = shareTarget,
        )
    }

    var showColorMenu by remember { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var showAboutDialog by remember { mutableStateOf(false) }
    var showAddDialog by remember { mutableStateOf(false) }
    var quickTextTarget by remember { mutableStateOf<DeviceProfile?>(null) }
    var editingDevice by remember { mutableStateOf<DeviceProfile?>(null) }
    var deletingDevice by remember { mutableStateOf<DeviceProfile?>(null) }
    var busyDeviceIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var isRefreshing by remember { mutableStateOf(false) }
    // Save across Activity state save/restore while the system document picker is in foreground.
    var pendingTransferDeviceId by rememberSaveable { mutableStateOf<String?>(null) }

    val multiFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        val targetDeviceId = pendingTransferDeviceId
        pendingTransferDeviceId = null
        if (targetDeviceId != null && uris.isNotEmpty()) {
            onUploadFilesToDevice(targetDeviceId, uris)
        }
    }

    val folderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        val targetDeviceId = pendingTransferDeviceId
        pendingTransferDeviceId = null
        if (targetDeviceId != null && treeUri != null) {
            onUploadFolderToDevice(targetDeviceId, treeUri)
        }
    }

    LaunchedEffect(transferCompletions, fileSaveTreeUri, imageSaveTreeUri) {
        transferCompletions.collect { event ->
            when (val outcome = event.outcome) {
                is TransferOutcome.Success -> when (val completed = outcome.completed) {
                    is CompletedTransfer.Uploaded -> {
                        val res = completed.result
                        val message = if (res.fileCount == 0 && res.emptyDirCount > 0) {
                            resources.getString(R.string.transfer_sent_dirs, outcome.deviceName)
                        } else {
                            resources.getQuantityString(
                                R.plurals.transfer_sent_files_summary,
                                res.fileCount,
                                res.fileCount,
                                outcome.deviceName,
                                TransferFormatting.formatBytes(res.totalBytes),
                                TransferFormatting.formatSpeed(res.averageBytesPerSecond),
                            )
                        }
                        postFeedback(message)
                    }

                    is CompletedTransfer.Downloaded -> {
                        val res = completed.result
                        val savedItems = res.savedItems
                        val allImages = savedItems.isNotEmpty() &&
                            savedItems.all { it.bucket == DownloadTargetBucket.IMAGES }
                        val openTarget = when {
                            res.fileCount == 1 && savedItems.size == 1 -> {
                                val item = savedItems.first()
                                FeedbackOpenTarget.SingleFile(
                                    uri = item.locationUri.toUri(),
                                    mimeType = item.mimeType,
                                )
                            }

                            else -> FeedbackOpenTarget.SavedDirectory(
                                customTreeUri = if (allImages) imageSaveTreeUri else fileSaveTreeUri,
                                isImagesBucket = allImages,
                            )
                        }
                        val shareTarget = if (savedItems.isNotEmpty()) {
                            val shareMime = if (savedItems.size == 1) {
                                savedItems.first().mimeType
                            } else if (allImages) {
                                "image/*"
                            } else {
                                "*/*"
                            }
                            FeedbackShareTarget.Files(
                                uris = savedItems.map { it.locationUri.toUri() },
                                mimeType = shareMime,
                            )
                        } else {
                            null
                        }
                        val message = when {
                            res.fileCount == 0 && res.directoryCount > 0 -> {
                                resources.getString(R.string.transfer_received_dirs, outcome.deviceName)
                            }

                            completed.copiedSingleImageToClipboard && savedItems.size == 1 -> {
                                resources.getString(
                                    R.string.transfer_received_single_image_copied,
                                    savedItems.first().displayName,
                                    TransferFormatting.formatBytes(res.totalBytes),
                                )
                            }

                            else -> resources.getQuantityString(
                                R.plurals.transfer_received_files_summary,
                                res.fileCount,
                                res.fileCount,
                                outcome.deviceName,
                                TransferFormatting.formatBytes(res.totalBytes),
                                TransferFormatting.formatSpeed(res.averageBytesPerSecond),
                            )
                        }
                        postFeedback(
                            message = message,
                            openTarget = openTarget,
                            shareTarget = shareTarget,
                        )
                    }
                }

                is TransferOutcome.Cancelled -> {
                    val msgRes = if (outcome.direction == TransferDirection.DOWNLOAD) {
                        R.string.transfer_download_cancelled
                    } else {
                        R.string.transfer_cancelled
                    }
                    postFeedback(resources.getString(msgRes, outcome.deviceName))
                }

                is TransferOutcome.Failed -> {
                    postFeedback(
                        message = resources.getString(R.string.device_action_failed, outcome.errorMessage),
                        isError = true,
                    )
                }
            }
        }
    }

    val devices = (deviceStoreState as? DeviceStoreState.Ready)?.devices.orEmpty()

    fun runDeviceTask(device: DeviceProfile, task: suspend () -> ActionFeedback?) {
        if (device.id in busyDeviceIds) return
        busyDeviceIds = busyDeviceIds + device.id
        scope.launch {
            val feedback = runCatching { task() }.getOrElse { err ->
                ActionFeedback(
                    id = 0L,
                    message = resources.getString(
                        R.string.device_action_failed,
                        err.message ?: err::class.java.simpleName,
                    ),
                    isError = true,
                )
            }
            busyDeviceIds = busyDeviceIds - device.id
            if (feedback != null) {
                postFeedback(
                    message = feedback.message,
                    isError = feedback.isError,
                    openTarget = feedback.openTarget,
                    shareTarget = feedback.shareTarget,
                )
            }
        }
    }

    fun triggerSync(device: DeviceProfile, fromPullRefresh: Boolean) {
        if (device.id in busyDeviceIds) return
        busyDeviceIds = busyDeviceIds + device.id
        if (fromPullRefresh) isRefreshing = true
        scope.launch {
            val feedback = runCatching {
                when (val swapped = onSyncClipboardWithDevice(device.id)) {
                    is SyncActionResult.TextReceived -> if (swapped.receivedText.isEmpty()) {
                        ActionFeedback(
                            id = 0L,
                            message = resources.getString(R.string.device_sync_success_empty, device.name),
                        )
                    } else {
                        ActionFeedback(
                            id = 0L,
                            message = resources.getString(
                                R.string.device_sync_success_with_text,
                                device.name,
                                previewText(swapped.receivedText),
                            ),
                            shareTarget = FeedbackShareTarget.Text(swapped.receivedText),
                        )
                    }

                    is SyncActionResult.ImageReceived -> ActionFeedback(
                        id = 0L,
                        message = resources.getString(
                            R.string.device_sync_image_saved,
                            device.name,
                            swapped.saved.displayName,
                        ),
                        openTarget = FeedbackOpenTarget.SingleFile(
                            uri = swapped.saved.uri,
                            mimeType = swapped.saved.mimeType,
                        ),
                        shareTarget = FeedbackShareTarget.Files(
                            uris = listOf(swapped.saved.uri),
                            mimeType = swapped.saved.mimeType,
                        ),
                    )
                }
            }.getOrElse { err ->
                ActionFeedback(
                    id = 0L,
                    message = resources.getString(
                        R.string.device_action_failed,
                        err.message ?: err::class.java.simpleName,
                    ),
                    isError = true,
                )
            }
            busyDeviceIds = busyDeviceIds - device.id
            isRefreshing = false
            postFeedback(
                message = feedback.message,
                isError = feedback.isError,
                openTarget = feedback.openTarget,
                shareTarget = feedback.shareTarget,
            )
        }
    }

    Scaffold(
        snackbarHost = {
            ActionFeedbackBar(
                feedback = activeFeedback,
                onOpen = { target ->
                    val opened = when (target) {
                        is FeedbackOpenTarget.SingleFile -> {
                            FileActionLauncher.openFile(context, target.uri, target.mimeType)
                        }

                        is FeedbackOpenTarget.SavedDirectory -> {
                            FileActionLauncher.openSavedDirectory(
                                context = context,
                                customTreeUriString = target.customTreeUri,
                                isImagesBucket = target.isImagesBucket,
                            )
                        }
                    }
                    if (!opened) {
                        postFeedback(
                            message = resources.getString(R.string.feedback_open_failed),
                            isError = true,
                        )
                    }
                },
                onShare = { target ->
                    val chooserTitle = resources.getString(R.string.feedback_share_chooser)
                    when (target) {
                        is FeedbackShareTarget.Text -> {
                            FileActionLauncher.shareText(context, target.text, chooserTitle)
                        }

                        is FeedbackShareTarget.Files -> {
                            FileActionLauncher.shareFiles(context, target.uris, target.mimeType, chooserTitle)
                        }
                    }
                },
                onDismiss = { activeFeedback = null },
            )
        },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name)) },
                actions = {
                    IconButton(onClick = onToggleBrightness) {
                        Icon(
                            painter = painterResource(
                                if (isDarkTheme) R.drawable.ic_light_mode else R.drawable.ic_dark_mode,
                            ),
                            contentDescription = stringResource(R.string.home_toggle_brightness),
                        )
                    }

                    Box {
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
                            AppColorSeed.entries.forEach { seed ->
                                DropdownMenuItem(
                                    text = { Text(stringResource(seed.labelRes)) },
                                    leadingIcon = {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_color_lens),
                                            contentDescription = null,
                                            tint = seed.seedColor,
                                        )
                                    },
                                    enabled = seed != selectedSeed,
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
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.home_menu_history)) },
                                leadingIcon = {
                                    Icon(painterResource(R.drawable.ic_history), contentDescription = null)
                                },
                                onClick = {
                                    showOverflowMenu = false
                                    postFeedback(resources.getString(R.string.home_history_coming_soon))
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
            FloatingActionButton(
                onClick = { showAddDialog = true },
                shape = RoundedCornerShape(20.dp),
            ) {
                Icon(Icons.Outlined.Add, contentDescription = stringResource(R.string.home_add_device))
            }
        },
    ) { innerPadding ->
        when (deviceStoreState) {
            DeviceStoreState.Loading -> {
                // Keep surface quiet during ~2-5ms async JSON hydration so empty state never flashes.
                Box(modifier = Modifier.fillMaxSize().padding(innerPadding))
            }

            is DeviceStoreState.Ready -> if (deviceStoreState.devices.isEmpty()) {
                EmptyDevicesCanvas(modifier = Modifier.fillMaxSize().padding(innerPadding))
            } else {
                PullToRefreshBox(
                    isRefreshing = isRefreshing,
                    onRefresh = {
                        deviceStoreState.devices.firstOrNull()?.let { primary ->
                            triggerSync(primary, fromPullRefresh = true)
                        }
                    },
                    modifier = Modifier.fillMaxSize().padding(innerPadding),
                ) {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 88.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        items(items = deviceStoreState.devices, key = { it.id }) { device ->
                            DeviceCard(
                                device = device,
                                isBusy = device.id in busyDeviceIds,
                                activeTransfer = activeTransfers[device.id],
                                onToggleExpanded = { expanded -> onToggleDeviceExpanded(device.id, expanded) },
                                onCopy = {
                                    runDeviceTask(device) {
                                        when (val copied = onCopyFromDevice(device.id)) {
                                            is CopyActionResult.TextCopied -> if (copied.text.isEmpty()) {
                                                ActionFeedback(
                                                    id = 0L,
                                                    message = resources.getString(R.string.device_copy_empty_text),
                                                )
                                            } else {
                                                ActionFeedback(
                                                    id = 0L,
                                                    message = resources.getString(
                                                        R.string.device_copy_text_success,
                                                        previewText(copied.text),
                                                    ),
                                                    shareTarget = FeedbackShareTarget.Text(copied.text),
                                                )
                                            }

                                            is CopyActionResult.ImageSaved -> {
                                                val msgRes = if (copied.copiedToClipboard) {
                                                    R.string.device_copy_image_saved
                                                } else {
                                                    R.string.device_copy_image_saved_only
                                                }
                                                ActionFeedback(
                                                    id = 0L,
                                                    message = resources.getString(msgRes, copied.saved.displayName),
                                                    openTarget = FeedbackOpenTarget.SingleFile(
                                                        uri = copied.saved.uri,
                                                        mimeType = copied.saved.mimeType,
                                                    ),
                                                    shareTarget = FeedbackShareTarget.Files(
                                                        uris = listOf(copied.saved.uri),
                                                        mimeType = copied.saved.mimeType,
                                                    ),
                                                )
                                            }

                                            // Inline DeviceCard progress strip immediately surfaces the active download.
                                            is CopyActionResult.DownloadStarted -> null
                                        }
                                    }
                                },
                                onPush = {
                                    runDeviceTask(device) {
                                        when (onPushClipboardToDevice(device.id)) {
                                            PushActionResult.EmptyClipboard -> ActionFeedback(
                                                id = 0L,
                                                message = resources.getString(R.string.device_push_empty_clipboard),
                                                isError = true,
                                            )

                                            is PushActionResult.TextPushed -> ActionFeedback(
                                                id = 0L,
                                                message = resources.getString(R.string.device_push_success, device.name),
                                            )

                                            // Inline DeviceCard progress strip surfaces clipboard image/file upload.
                                            is PushActionResult.TransferStarted -> null
                                        }
                                    }
                                },
                                onTransferFile = {
                                    pendingTransferDeviceId = device.id
                                    multiFilePicker.launch(arrayOf("*/*"))
                                },
                                onTransferFolder = {
                                    pendingTransferDeviceId = device.id
                                    folderPicker.launch(null)
                                },
                                onCancelTransfer = { onCancelDeviceTransfer(device.id) },
                                onQuickText = { quickTextTarget = device },
                                onPing = {
                                    runDeviceTask(device) {
                                        onPingDevice(device.id)
                                        ActionFeedback(
                                            id = 0L,
                                            message = resources.getString(R.string.device_ping_success, device.name),
                                        )
                                    }
                                },
                                onSyncClipboard = { triggerSync(device, fromPullRefresh = false) },
                                onEdit = { editingDevice = device },
                                onDelete = { deletingDevice = device },
                            )
                        }
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        AddDeviceDialog(
            existingDevices = devices,
            onDiscover = onDiscoverDevice,
            onPairAt = onPairDeviceAt,
            onCreateFromMatch = onCreateFromMatch,
            onSaveProfile = { profile ->
                showAddDialog = false
                scope.launch { onSaveDevice(profile) }
            },
            onDismiss = { showAddDialog = false },
        )
    }

    quickTextTarget?.let { target ->
        QuickTextDialog(
            deviceName = target.name,
            onSend = { text ->
                quickTextTarget = null
                runDeviceTask(target) {
                    onSendTextToDevice(target.id, text)
                    ActionFeedback(
                        id = 0L,
                        message = resources.getString(R.string.device_push_success, target.name),
                    )
                }
            },
            onDismiss = { quickTextTarget = null },
        )
    }

    editingDevice?.let { target ->
        DeviceEditDialog(
            device = target,
            existingDevices = devices,
            onSave = { updated ->
                editingDevice = null
                scope.launch { onSaveDevice(updated) }
            },
            onDismiss = { editingDevice = null },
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
                        scope.launch { onDeleteDevice(target.id) }
                    },
                ) {
                    Text(stringResource(R.string.common_delete))
                }
            },
        )
    }

    if (showAboutDialog) {
        AlertDialog(
            onDismissRequest = { showAboutDialog = false },
            title = { Text(stringResource(R.string.home_about_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.home_about_body,
                        BuildConfig.VERSION_NAME,
                        BuildConfig.APPLICATION_ID,
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = { showAboutDialog = false }) {
                    Text(stringResource(R.string.common_close))
                }
            },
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

private const val MAX_PREVIEW_CHARS: Int = 40

private fun previewText(text: String): String {
    val singleLine = text.replace('\n', ' ').trim()
    return if (singleLine.length > MAX_PREVIEW_CHARS) {
        singleLine.substring(0, MAX_PREVIEW_CHARS) + "…"
    } else {
        singleLine
    }
}
