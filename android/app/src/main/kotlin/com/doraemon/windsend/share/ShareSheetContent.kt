package com.doraemon.windsend.share

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.transfer.ActiveTransferState
import com.doraemon.windsend.transfer.TransferFormatting
import com.doraemon.windsend.transfer.TransferPhase
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth
import kotlinx.coroutines.launch

/**
 * Translucent bottom-sheet UI for system Share intents (`ACTION_SEND` / `ACTION_SEND_MULTIPLE`).
 *
 * Overlays the calling app directly so users select a peer and drop straight back into their
 * previous app without cold-starting `MainActivity` or losing selected files on transient errors.
 */
@Composable
fun ShareSheetContent(
    visible: Boolean = true,
    state: ShareSheetState,
    payload: SharedPayload,
    activeTransfer: ActiveTransferState?,
    onSelectDevice: (DeviceProfile) -> Unit,
    onRetry: (DeviceProfile) -> Unit,
    onSwitchDevice: (List<DeviceProfile>) -> Unit,
    onContinueInBackground: (() -> Unit)?,
    onCancelTransfer: () -> Unit,
    onOpenMainApp: () -> Unit,
    onOpenDiagnostics: ((String) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val canSwipeOrTapDismiss = state !is ShareSheetState.Sending
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val dismissDistancePx = with(density) { SHEET_DISMISS_DISTANCE_DP.toPx() }
    val dismissVelocityPx = with(density) { SHEET_DISMISS_VELOCITY_DP_PER_SEC.toPx() }
    val dragOffsetY = remember { Animatable(0f) }

    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    LaunchedEffect(canSwipeOrTapDismiss) {
        if (!canSwipeOrTapDismiss && dragOffsetY.value != 0f) {
            dragOffsetY.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow))
        }
    }

    val dragState = rememberDraggableState { delta ->
        val next = (dragOffsetY.value + delta).coerceAtLeast(0f)
        scope.launch { dragOffsetY.snapTo(next) }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // Scrim tap outside the sheet dismisses when not actively transferring.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    enabled = canSwipeOrTapDismiss && visible,
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = onDismiss,
                ),
        )

        AnimatedVisibility(
            visible = visible && entered,
            enter = slideInVertically(
                animationSpec = tween(durationMillis = SHARE_SHEET_ENTER_MS, easing = FastOutSlowInEasing),
                initialOffsetY = { it },
            ) + fadeIn(animationSpec = tween(durationMillis = SHARE_SHEET_FADE_IN_MS)),
            exit = slideOutVertically(
                animationSpec = tween(durationMillis = SHARE_SHEET_EXIT_MS, easing = FastOutSlowInEasing),
                targetOffsetY = { it },
            ) + fadeOut(animationSpec = tween(durationMillis = SHARE_SHEET_EXIT_MS)),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .centeredMaxContentWidth()
                .graphicsLayer { translationY = dragOffsetY.value },
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .draggable(
                        state = dragState,
                        orientation = Orientation.Vertical,
                        enabled = canSwipeOrTapDismiss && visible,
                        onDragStopped = { velocity ->
                            if (shouldDismissSheetDrag(
                                    offsetPx = dragOffsetY.value,
                                    velocityPxPerSec = velocity,
                                    dismissDistancePx = dismissDistancePx,
                                    dismissVelocityPxPerSec = dismissVelocityPx,
                                )
                            ) {
                                onDismiss()
                            } else {
                                scope.launch {
                                    dragOffsetY.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow))
                                }
                            }
                        },
                    ),
                shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                tonalElevation = 6.dp,
                shadowElevation = 12.dp,
                color = MaterialTheme.colorScheme.surface,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(bottom = 16.dp),
                ) {
                    // Functional drag handle (dimmed while Sending prevents accidental cancellation).
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp, bottom = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Surface(
                            modifier = Modifier.size(width = 36.dp, height = 4.dp),
                            shape = RoundedCornerShape(2.dp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                                alpha = if (canSwipeOrTapDismiss) 0.40f else 0.16f,
                            ),
                        ) {}
                    }

                    when (state) {
                        ShareSheetState.LoadingDevices -> {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 24.dp, vertical = 28.dp),
                            ) {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                        }

                        ShareSheetState.NoDevices -> NoDevicesSection(
                            onOpenMainApp = onOpenMainApp,
                            onDismiss = onDismiss,
                        )

                        is ShareSheetState.SelectDevice -> SelectDeviceSection(
                            devices = state.devices,
                            payload = payload,
                            onSelectDevice = onSelectDevice,
                            onDismiss = onDismiss,
                        )

                        is ShareSheetState.Sending -> SendingSection(
                            device = state.device,
                            payload = payload,
                            activeTransfer = activeTransfer,
                            onContinueInBackground = onContinueInBackground,
                            onCancel = onCancelTransfer,
                        )

                        is ShareSheetState.Failed -> {
                            val resources = LocalResources.current
                            val localizedMessage = when (val failure = state.failure) {
                                is ShareFailure.Transfer -> UserErrorMessageMapper.formatTransferFailure(
                                    resources = resources,
                                    outcome = failure.outcome,
                                )

                                is ShareFailure.Error -> UserErrorMessageMapper.formatThrowable(
                                    resources = resources,
                                    err = failure.throwable,
                                )
                            }
                            val opId = state.diagnosticOpId
                            FailedSection(
                                device = state.device,
                                errorMessage = localizedMessage,
                                canSwitchDevice = state.allDevices.size > 1,
                                onRetry = { onRetry(state.device) },
                                onSwitchDevice = { onSwitchDevice(state.allDevices) },
                                onOpenDiagnostics = if (!opId.isNullOrBlank() && onOpenDiagnostics != null) {
                                    { onOpenDiagnostics(opId) }
                                } else {
                                    null
                                },
                                onDismiss = onDismiss,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SelectDeviceSection(
    devices: List<DeviceProfile>,
    payload: SharedPayload,
    onSelectDevice: (DeviceProfile) -> Unit,
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 24.dp, end = 12.dp, top = 4.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_devices),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier
                    .padding(10.dp)
                    .size(22.dp),
            )
        }
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.share_select_device_title),
                style = MaterialTheme.typography.titleMedium,
            )
            PayloadSubtitle(payload = payload)
        }
        IconButton(onClick = onDismiss) {
            Icon(
                imageVector = Icons.Outlined.Close,
                contentDescription = stringResource(R.string.common_close),
            )
        }
    }

    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

    LazyColumn(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 360.dp),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(items = devices, key = { it.id }) { device ->
            Surface(
                onClick = { onSelectDevice(device) },
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painter = painterResource(
                            if (device.isRelayOnly) R.drawable.ic_cloud else R.drawable.ic_computer,
                        ),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = device.name,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val subtitle = when {
                            device.isRelayOnly -> stringResource(
                                R.string.device_subtitle_relay_only,
                                device.displayAuthority,
                            )

                            device.canUseRelay -> stringResource(
                                R.string.device_subtitle_with_relay,
                                device.displayAuthority,
                            )

                            else -> device.displayAuthority
                        }
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Icon(
                        painter = painterResource(R.drawable.ic_chevron_right),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun SendingSection(
    device: DeviceProfile,
    payload: SharedPayload,
    activeTransfer: ActiveTransferState?,
    onContinueInBackground: (() -> Unit)?,
    onCancel: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(
                    if (device.isRelayOnly) R.drawable.ic_cloud else R.drawable.ic_computer,
                ),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.share_sending_to, device.name),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val subtitle = when {
                    activeTransfer != null && activeTransfer.phase == TransferPhase.TRANSFERRING &&
                        activeTransfer.currentFileName.isNotBlank() -> activeTransfer.currentFileName

                    activeTransfer != null && activeTransfer.phase == TransferPhase.PREPARING ->
                        stringResource(R.string.transfer_preparing)

                    else -> null
                }
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    PayloadSubtitle(payload = payload)
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        val fraction = activeTransfer?.progressFraction
        if (fraction != null) {
            val animatedFraction by animateFloatAsState(
                targetValue = fraction.coerceIn(0f, 1f),
                animationSpec = ProgressIndicatorDefaults.ProgressAnimationSpec,
                label = "shareTransferProgress",
            )
            LinearProgressIndicator(
                progress = { animatedFraction },
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        if (activeTransfer != null && activeTransfer.phase == TransferPhase.TRANSFERRING) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                val left = buildString {
                    append(TransferFormatting.formatBytes(activeTransfer.transferredBytes))
                    append(" / ")
                    append(TransferFormatting.formatBytes(activeTransfer.totalBytes))
                    if (activeTransfer.totalFiles > 1) {
                        append(" · ${activeTransfer.completedFiles}/${activeTransfer.totalFiles}")
                    }
                }
                Text(
                    text = left,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val relayLabel = if (activeTransfer.connectionMode == ConnectionMode.RELAY) {
                    stringResource(R.string.transfer_mode_relay)
                } else {
                    null
                }
                val right = buildString {
                    if (relayLabel != null) {
                        append(relayLabel)
                        append(" · ")
                    }
                    append("${TransferFormatting.formatPercent(fraction ?: 0f)}%")
                    if (activeTransfer.bytesPerSecond > 0L) {
                        append(" · ${TransferFormatting.formatSpeed(activeTransfer.bytesPerSecond)}")
                    }
                }
                Text(
                    text = right,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            OutlinedButton(onClick = onCancel) {
                Text(stringResource(R.string.common_cancel))
            }
            if (onContinueInBackground != null) {
                FilledTonalButton(onClick = onContinueInBackground) {
                    Text(stringResource(R.string.share_continue_background))
                }
            }
        }
    }
}

@Composable
private fun FailedSection(
    device: DeviceProfile,
    errorMessage: String,
    canSwitchDevice: Boolean,
    onRetry: () -> Unit,
    onSwitchDevice: () -> Unit,
    onOpenDiagnostics: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.share_failed_title, device.name),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.error,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            // Keep the bottom recovery button row uncluttered (Close / Switch / Retry) on narrow
            // screens by placing the low-emphasis diagnostic trace entry in the failure header.
            if (onOpenDiagnostics != null) {
                TextButton(
                    onClick = onOpenDiagnostics,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_bug_report),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.feedback_action_diagnostics),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = errorMessage,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(18.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            OutlinedButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_close))
            }
            if (canSwitchDevice) {
                FilledTonalButton(onClick = onSwitchDevice) {
                    Text(stringResource(R.string.share_switch_device))
                }
            }
            Button(onClick = onRetry) {
                Icon(
                    imageVector = Icons.Outlined.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(stringResource(R.string.share_retry))
            }
        }
    }
}

@Composable
private fun NoDevicesSection(
    onOpenMainApp: () -> Unit,
    onDismiss: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 12.dp),
    ) {
        Text(
            text = stringResource(R.string.share_no_devices_title),
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.share_no_devices_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(18.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            OutlinedButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_close))
            }
            Button(onClick = onOpenMainApp) {
                Text(stringResource(R.string.share_open_app))
            }
        }
    }
}

@Composable
private fun PayloadSubtitle(payload: SharedPayload) {
    val label = when (payload) {
        SharedPayload.Empty -> ""
        is SharedPayload.TextOnly -> {
            val preview = payload.text.replace('\n', ' ').trim()
            if (preview.length > MAX_TEXT_PREVIEW) {
                preview.substring(0, MAX_TEXT_PREVIEW) + "…"
            } else {
                preview.ifEmpty { stringResource(R.string.share_payload_text_label) }
            }
        }

        is SharedPayload.Files -> pluralStringResource(
            R.plurals.share_payload_files_label,
            payload.uris.size,
            payload.uris.size,
        )
    }
    if (label.isNotEmpty()) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private const val MAX_TEXT_PREVIEW: Int = 48
private const val SHARE_SHEET_ENTER_MS: Int = 180
private const val SHARE_SHEET_FADE_IN_MS: Int = 140
internal const val SHARE_SHEET_EXIT_MS: Int = 150
private val SHEET_DISMISS_DISTANCE_DP = 96.dp
private val SHEET_DISMISS_VELOCITY_DP_PER_SEC = 560.dp
