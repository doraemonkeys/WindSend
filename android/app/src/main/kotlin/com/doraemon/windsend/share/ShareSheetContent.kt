package com.doraemon.windsend.share

import android.content.res.Resources
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.transfer.ActiveTransferState
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Translucent bottom-sheet UI for system Share intents (`ACTION_SEND` / `ACTION_SEND_MULTIPLE`).
 *
 * Overlays the calling app directly so users select a peer and drop straight back into their
 * previous app without cold-starting `MainActivity` or losing selected files on transient errors.
 */
@Composable
fun ShareSheetContent(
    visible: Boolean,
    onHidden: () -> Unit,
    state: ShareSheetState,
    payload: SharedPayload,
    activeTransfer: ActiveTransferState?,
    onSelectDevice: (DeviceProfile) -> Unit,
    onRetry: () -> Unit,
    onSwitchDevice: () -> Unit,
    onContinueInBackground: (() -> Unit)?,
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

    val visibility = remember { MutableTransitionState(false) }
    // Keep list composition off the translucent window's first draw. A dismissal can
    // race entry or skip motion entirely, so await the settled state, not a duration.
    LaunchedEffect(visible) {
        visibility.targetState = visible
        if (!visible) {
            snapshotFlow { visibility.isIdle && !visibility.currentState }.first { it }
            onHidden()
        }
    }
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
            visibleState = visibility,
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
                .statusBarsPadding()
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

                        is ShareSheetState.DeviceLoadFailed -> ShareFailureSection(
                            title = stringResource(R.string.home_title),
                            errorMessage = stringResource(R.string.err_device_load_failed),
                            retryLabel = stringResource(R.string.common_retry),
                            canSwitchDevice = false,
                            onRetry = onRetry,
                            onSwitchDevice = {},
                            onOpenDiagnostics = onOpenDiagnostics?.let { open -> { open(state.diagnosticOpId) } },
                            onDismiss = onDismiss,
                        )

                        ShareSheetState.NoDevices -> NoDevicesSection(
                            onOpenMainApp = onOpenMainApp,
                            onDismiss = onDismiss,
                        )

                        is ShareSheetState.SelectDevice -> SelectDeviceSection(
                            devices = state.devices,
                            reason = state.reason,
                            payload = payload,
                            onSelectDevice = onSelectDevice,
                            onDismiss = onDismiss,
                        )

                        is ShareSheetState.Sending -> SendingSection(
                            device = state.device,
                            payload = payload,
                            companionTextOnly = state.phase == ShareSendPhase.CompanionText,
                            activeTransfer = activeTransfer,
                            onContinueInBackground = onContinueInBackground,
                            onCancel = onDismiss,
                        )

                        is ShareSheetState.Failed -> {
                            val files = payload is SharedPayload.Files
                            val unconfirmed = state.failure.summary() == ShareFailure.Summary.Unconfirmed
                            val opId = state.diagnosticOpId
                            ShareFailureSection(
                                title = stringResource(
                                    if (unconfirmed) R.string.share_unconfirmed_title else R.string.share_failed_title,
                                    state.device.name,
                                ),
                                errorMessage = state.failure.message(LocalResources.current, files),
                                retryLabel = stringResource(
                                    when {
                                        !unconfirmed -> R.string.share_retry
                                        files -> R.string.share_resend_files
                                        else -> R.string.share_resend_text
                                    },
                                ),
                                canSwitchDevice = state.canSwitchDevice,
                                onRetry = onRetry,
                                onSwitchDevice = onSwitchDevice,
                                onOpenDiagnostics = if (!opId.isNullOrBlank() && onOpenDiagnostics != null) {
                                    { onOpenDiagnostics(opId) }
                                } else {
                                    null
                                },
                                onDismiss = onDismiss,
                            )
                        }

                        is ShareSheetState.CompanionTargetUnavailable -> ShareFailureSection(
                            title = stringResource(R.string.share_files_already_sent),
                            errorMessage = stringResource(R.string.share_companion_target_unavailable),
                            retryLabel = null,
                            canSwitchDevice = false,
                            onRetry = {},
                            onSwitchDevice = {},
                            onOpenDiagnostics = onOpenDiagnostics?.let { open -> { open(state.diagnosticOpId) } },
                            onDismiss = onDismiss,
                        )

                        is ShareSheetState.CompanionTextFailed -> {
                            val localizedError = state.failure.message(LocalResources.current, files = false)
                            val opId = state.diagnosticOpId
                            ShareFailureSection(
                                title = stringResource(R.string.share_files_sent_title, state.device.name),
                                errorMessage = stringResource(R.string.share_companion_text_status, localizedError),
                                retryLabel = stringResource(
                                    if (state.failure.summary() == ShareFailure.Summary.Unconfirmed) {
                                        R.string.share_resend_text
                                    } else {
                                        R.string.share_retry_text
                                    },
                                ),
                                canSwitchDevice = false,
                                onRetry = onRetry,
                                onSwitchDevice = {},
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

private fun ShareFailure.message(resources: Resources, files: Boolean): String = when (this) {
    is ShareFailure.Transfer -> UserErrorMessageMapper.formatTransferFailure(resources, outcome)
    is ShareFailure.Error -> UserErrorMessageMapper.formatThrowable(resources, throwable)
    is ShareFailure.Summary.Known -> UserErrorMessageMapper.formatErrorKind(resources, kind)
    ShareFailure.Summary.Unconfirmed -> resources.getString(
        if (files) R.string.share_files_unconfirmed else R.string.err_text_delivery_unconfirmed,
    )
}

private const val SHARE_SHEET_ENTER_MS: Int = 180
private const val SHARE_SHEET_FADE_IN_MS: Int = 140
private const val SHARE_SHEET_EXIT_MS: Int = 150
private val SHEET_DISMISS_DISTANCE_DP = 96.dp
private val SHEET_DISMISS_VELOCITY_DP_PER_SEC = 560.dp
