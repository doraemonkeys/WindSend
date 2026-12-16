package com.doraemon.windsend.ui.sync

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.doraemon.windsend.R
import com.doraemon.windsend.sync.ClipboardSyncController
import com.doraemon.windsend.sync.ClipboardSyncTimelineItem
import com.doraemon.windsend.sync.ClipboardSyncUiPhase
import com.doraemon.windsend.sync.ClipboardSyncUiState
import com.doraemon.windsend.sync.ManualTextSendOutcome
import com.doraemon.windsend.ui.history.InlineModalFeedback
import com.doraemon.windsend.ui.home.ActionFeedback
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth
import com.doraemon.windsend.ui.layout.withoutBottom
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Dedicated continuous clipboard sync session page (`subscribeClipboard` v1, Phase 1).
 *
 * Strictly lazy and zero-permission: observes foreground clipboard events while resumed, catches
 * up automatically on returning from other apps, and leaves Home's high-frequency paths untouched.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ClipboardSyncScreen(
    controller: ClipboardSyncController?,
    isCurrentRoute: () -> Boolean,
    onBack: () -> Unit,
    onOpenDiagnostics: (query: String) -> Unit,
    onPostFeedback: (ActionFeedback) -> Unit,
) {
    if (controller == null) {
        MissingSyncDeviceScaffold(onBack = onBack)
        return
    }

    val state by controller.uiState.collectAsState()
    val resources = LocalResources.current
    val layoutDirection = LocalLayoutDirection.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val windowInfo = LocalWindowInfo.current
    val latestWindowFocused by rememberUpdatedState(windowInfo.isWindowFocused)
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    var draftText by rememberSaveable(state.deviceId) { mutableStateOf("") }
    var isSendingManualText by remember(state.deviceId) { mutableStateOf(false) }
    var previewImageItem by remember { mutableStateOf<ClipboardSyncTimelineItem.EventItem?>(null) }
    var modalFeedbackSeq by remember { mutableLongStateOf(0L) }
    var modalFeedback by remember { mutableStateOf<InlineModalFeedback?>(null) }

    fun showModalFeedback(message: String, isError: Boolean = false) {
        modalFeedbackSeq += 1L
        modalFeedback = InlineModalFeedback(
            id = modalFeedbackSeq,
            message = message,
            isError = isError,
        )
    }

    // A notification can resume the Activity before AnimatedContent retires this
    // screen. Check the live route at callback time as well as during composition.
    if (isCurrentRoute()) {
        DisposableEffect(lifecycleOwner, controller) {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> if (isCurrentRoute()) {
                        controller.onScreenResumed(hasWindowFocus = latestWindowFocused)
                    }
                    Lifecycle.Event.ON_PAUSE -> controller.onScreenBackgrounded()
                    else -> Unit
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose {
                lifecycleOwner.lifecycle.removeObserver(observer)
                controller.onScreenBackgrounded()
            }
        }

        LaunchedEffect(windowInfo, controller) {
            snapshotFlow { windowInfo.isWindowFocused }
                .distinctUntilChanged()
                .collect { focused ->
                    if (isCurrentRoute()) controller.onWindowFocusChanged(focused)
                }
        }
    }

    // Auto-scroll to newest entry only when the user is already near the bottom of the timeline.
    // Key on the last item's monotonic ID (not timeline.size) so scrolling keeps working after
    // ClipboardSyncTimelinePolicy reaches its 200-item sliding window cap.
    val timelineSize = state.timeline.size
    val lastTimelineItemId = state.timeline.lastOrNull()?.id
    LaunchedEffect(lastTimelineItemId) {
        if (timelineSize <= 0 || lastTimelineItemId == null) return@LaunchedEffect
        val visibleItems = listState.layoutInfo.visibleItemsInfo
        val lastVisible = visibleItems.lastOrNull()?.index ?: 0
        val nearBottom = visibleItems.isEmpty() || timelineSize <= 2 || lastVisible >= (timelineSize - 2)
        if (nearBottom) {
            listState.animateScrollToItem(timelineSize)
        }
    }

    val statusDotColor = resolveStatusDotColor(state.phase)
    val phaseLabel = ClipboardSyncFormatting.formatPhaseLabel(resources, state.phase, state.transportMode)

    fun submitManualText() {
        val rawDraft = draftText
        val text = rawDraft.trim()
        if (text.isEmpty() || !state.isRunning || isSendingManualText) return
        isSendingManualText = true
        scope.launch {
            try {
                when (val outcome = controller.sendManualText(text)) {
                    is ManualTextSendOutcome.Sent -> {
                        if (draftText == rawDraft) {
                            draftText = ""
                        }
                        if (!outcome.mirroredToLocalClipboard) {
                            onPostFeedback(
                                ActionFeedback(
                                    id = 0L,
                                    message = resources.getString(R.string.sync_manual_sent_local_clipboard_skipped),
                                    isError = false,
                                ),
                            )
                        }
                    }

                    ManualTextSendOutcome.Empty -> Unit

                    ManualTextSendOutcome.SessionNotRunning -> {
                        onPostFeedback(
                            ActionFeedback(
                                id = 0L,
                                message = resources.getString(R.string.sync_session_not_running),
                                isError = true,
                            ),
                        )
                    }

                    is ManualTextSendOutcome.Rejected -> {
                        onPostFeedback(
                            ActionFeedback(
                                id = 0L,
                                message = ClipboardSyncFormatting.formatRejection(resources, outcome.kind),
                                isError = true,
                            ),
                        )
                    }
                }
            } finally {
                isSendingManualText = false
            }
        }
    }

    fun triggerCurrentClipboardPush() {
        scope.launch {
            val outcome = controller.sendCurrentClipboard()
            val (msg, isError) = ClipboardSyncFormatting.formatManualPushFeedback(resources, outcome)
            onPostFeedback(ActionFeedback(id = 0L, message = msg, isError = isError))
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = stringResource(R.string.common_back),
                        )
                    }
                },
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.sync_title),
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(statusDotColor),
                            )
                            Text(
                                text = "${state.deviceName} · $phaseLabel",
                                style = MaterialTheme.typography.bodySmall,
                                color = statusDotColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                },
                actions = {
                    IconButton(
                        onClick = {
                            val query = state.sessionId.ifBlank { state.lastDiagnosticOpId.orEmpty() }
                            onOpenDiagnostics(query)
                        },
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_bug_report),
                            contentDescription = stringResource(R.string.feedback_action_diagnostics),
                        )
                    }
                    Switch(
                        checked = state.isRunning,
                        onCheckedChange = controller::toggleRunning,
                        modifier = Modifier.padding(end = 12.dp),
                    )
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding.withoutBottom(layoutDirection))
                .imePadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerLowest),
                contentAlignment = Alignment.TopCenter,
            ) {
                val eventCount = remember(state.timeline) {
                    state.timeline.count { it is ClipboardSyncTimelineItem.EventItem }
                }
                if (eventCount == 0 && state.timeline.size <= 2) {
                    EmptySyncTimeline(
                        state = state,
                        onReconnect = controller::reconnectNow,
                        onSendCurrentClipboard = ::triggerCurrentClipboardPush,
                        onOpenDiagnostics = onOpenDiagnostics,
                        modifier = Modifier.centeredMaxContentWidth().fillMaxSize(),
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.centeredMaxContentWidth().fillMaxSize(),
                        contentPadding = PaddingValues(top = 8.dp, bottom = 12.dp),
                    ) {
                        item(key = "session_header") {
                            SessionStatusBanner(
                                state = state,
                                onReconnect = controller::reconnectNow,
                                onOpenDiagnostics = onOpenDiagnostics,
                            )
                        }
                        items(items = state.timeline, key = { it.id }) { item ->
                            when (item) {
                                is ClipboardSyncTimelineItem.EventItem -> ClipboardSyncEventBubble(
                                    item = item,
                                    onCopy = {
                                        scope.launch {
                                            val ok = controller.copyTimelineItem(item)
                                            val messageRes = when {
                                                item.isImage && ok -> R.string.history_copied_image
                                                item.isImage -> R.string.history_copy_image_failed
                                                ok -> R.string.history_copied_text
                                                else -> R.string.sync_clipboard_write_failed
                                            }
                                            onPostFeedback(
                                                ActionFeedback(
                                                    id = 0L,
                                                    message = resources.getString(messageRes),
                                                    isError = !ok,
                                                ),
                                            )
                                        }
                                    },
                                    onSaveImage = {
                                        scope.launch {
                                            val saved = controller.saveImageItem(item)
                                            onPostFeedback(
                                                ActionFeedback(
                                                    id = 0L,
                                                    message = if (saved != null) {
                                                        resources.getString(R.string.sync_image_saved, saved.displayName)
                                                    } else {
                                                        resources.getString(R.string.sync_image_save_failed)
                                                    },
                                                    isError = saved == null,
                                                ),
                                            )
                                        }
                                    },
                                    onPreviewImage = { previewImageItem = item },
                                    onDelete = { controller.removeTimelineItem(item.id) },
                                )

                                is ClipboardSyncTimelineItem.StatusItem -> ClipboardSyncStatusPill(
                                    item = item,
                                    deviceName = state.deviceName,
                                    onOpenDiagnostics = onOpenDiagnostics,
                                )
                            }
                        }
                    }
                }
            }

            SyncComposerBar(
                draftText = draftText,
                isRunning = state.isRunning,
                onDraftChanged = { draftText = it },
                onSendCurrentClipboard = ::triggerCurrentClipboardPush,
                onSendManualText = ::submitManualText,
            )
        }
    }

    previewImageItem?.let { currentImage ->
        ClipboardSyncImagePreviewDialog(
            item = currentImage,
            inlineFeedback = modalFeedback,
            onDismissInlineFeedback = { modalFeedback = null },
            onCopyImage = {
                scope.launch {
                    val ok = controller.copyTimelineItem(currentImage)
                    showModalFeedback(
                        message = resources.getString(
                            if (ok) R.string.history_copied_image else R.string.history_copy_image_failed,
                        ),
                        isError = !ok,
                    )
                }
            },
            onSaveImage = {
                scope.launch {
                    val saved = controller.saveImageItem(currentImage)
                    showModalFeedback(
                        message = if (saved != null) {
                            resources.getString(R.string.sync_image_saved, saved.displayName)
                        } else {
                            resources.getString(R.string.sync_image_save_failed)
                        },
                        isError = saved == null,
                    )
                }
            },
            onDismiss = {
                previewImageItem = null
                modalFeedback = null
            },
        )
    }
}

@Composable
private fun SessionStatusBanner(
    state: ClipboardSyncUiState,
    onReconnect: () -> Unit,
    onOpenDiagnostics: (String) -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 6.dp),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Info,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Text(
                    text = stringResource(
                        if (state.isPausedByUser) R.string.sync_notice_paused else R.string.sync_mode_foreground_title,
                    ),
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.weight(1f),
                )
                if (state.outboundAckUpTo > 0L) {
                    Text(
                        text = stringResource(R.string.sync_ack_badge, state.outboundAckUpTo),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f),
                    )
                }
                if (state.pendingOutboundCount > 0) {
                    Text(
                        text = pluralStringResource(
                            R.plurals.sync_pending_badge,
                            state.pendingOutboundCount,
                            state.pendingOutboundCount,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Text(
                text = stringResource(
                    if (state.isPausedByUser) R.string.sync_paused_body else R.string.sync_mode_foreground_body,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f),
            )
            if (state.canReconnectNow) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val diagQuery = state.lastDiagnosticOpId ?: state.sessionId
                    if (diagQuery.isNotBlank()) {
                        TextButton(onClick = { onOpenDiagnostics(diagQuery) }) {
                            Text(stringResource(R.string.feedback_action_diagnostics))
                        }
                    }
                    TextButton(onClick = onReconnect) {
                        Icon(
                            imageVector = Icons.Outlined.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(stringResource(R.string.sync_action_reconnect))
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptySyncTimeline(
    state: ClipboardSyncUiState,
    onReconnect: () -> Unit,
    onSendCurrentClipboard: () -> Unit,
    onOpenDiagnostics: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(bottom = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        SessionStatusBanner(
            state = state,
            onReconnect = onReconnect,
            onOpenDiagnostics = onOpenDiagnostics,
        )
        if (state.isPausedByUser) return@Column
        state.timeline.filterIsInstance<ClipboardSyncTimelineItem.StatusItem>().takeLast(2).forEach { status ->
            ClipboardSyncStatusPill(
                item = status,
                deviceName = state.deviceName,
                onOpenDiagnostics = onOpenDiagnostics,
            )
        }
        Spacer(modifier = Modifier.height(36.dp))
        Box(
            modifier = Modifier
                .size(72.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_sync_alt),
                contentDescription = null,
                modifier = Modifier.size(36.dp),
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = stringResource(R.string.sync_empty_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.sync_empty_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 32.dp),
        )
        Spacer(modifier = Modifier.height(18.dp))
        FilledTonalButton(
            onClick = onSendCurrentClipboard,
            enabled = state.isRunning,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_content_paste),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(stringResource(R.string.sync_action_send_current_clipboard))
        }
    }
}

@Composable
private fun SyncComposerBar(
    draftText: String,
    isRunning: Boolean,
    onDraftChanged: (String) -> Unit,
    onSendCurrentClipboard: () -> Unit,
    onSendManualText: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 2.dp,
        shadowElevation = 4.dp,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                modifier = Modifier
                    .centeredMaxContentWidth()
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                IconButton(
                    onClick = onSendCurrentClipboard,
                    enabled = isRunning,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_content_paste),
                        contentDescription = stringResource(R.string.sync_action_send_current_clipboard),
                        tint = if (isRunning) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                        },
                    )
                }

                OutlinedTextField(
                    value = draftText,
                    onValueChange = onDraftChanged,
                    enabled = isRunning,
                    modifier = Modifier.weight(1f),
                    placeholder = {
                        Text(
                            text = stringResource(R.string.sync_input_placeholder),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    minLines = 1,
                    maxLines = 4,
                    shape = RoundedCornerShape(24.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Color.Transparent,
                        unfocusedBorderColor = Color.Transparent,
                        disabledBorderColor = Color.Transparent,
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.6f),
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.6f),
                        disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.35f),
                    ),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { onSendManualText() }),
                )

                val canSend = isRunning && draftText.isNotBlank()
                Surface(
                    shape = CircleShape,
                    color = if (canSend) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHighest
                    },
                    modifier = Modifier.padding(bottom = 2.dp),
                ) {
                    IconButton(
                        onClick = onSendManualText,
                        enabled = canSend,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_send),
                            contentDescription = stringResource(R.string.common_send),
                            tint = if (canSend) {
                                MaterialTheme.colorScheme.onPrimary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MissingSyncDeviceScaffold(onBack: () -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = stringResource(R.string.common_back),
                        )
                    }
                },
                title = { Text(stringResource(R.string.sync_title)) },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stringResource(R.string.device_settings_missing),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun resolveStatusDotColor(phase: ClipboardSyncUiPhase): Color {
    val isDarkSurface = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    return when (phase) {
        ClipboardSyncUiPhase.ACTIVE -> if (isDarkSurface) STATUS_ACTIVE_GREEN_DARK else STATUS_ACTIVE_GREEN_LIGHT
        ClipboardSyncUiPhase.CONNECTING,
        ClipboardSyncUiPhase.SUBSCRIBING,
        ClipboardSyncUiPhase.RECONNECTING,
        -> if (isDarkSurface) STATUS_CONNECTING_AMBER_DARK else STATUS_CONNECTING_AMBER_LIGHT

        ClipboardSyncUiPhase.PAUSED -> MaterialTheme.colorScheme.onSurfaceVariant
        ClipboardSyncUiPhase.CLOSING,
        ClipboardSyncUiPhase.CLOSED,
        -> MaterialTheme.colorScheme.error
    }
}

private val STATUS_ACTIVE_GREEN_LIGHT = Color(0xFF2E7D32)
private val STATUS_ACTIVE_GREEN_DARK = Color(0xFF66BB6A)
private val STATUS_CONNECTING_AMBER_LIGHT = Color(0xFFEF6C00)
private val STATUS_CONNECTING_AMBER_DARK = Color(0xFFFFB74D)
