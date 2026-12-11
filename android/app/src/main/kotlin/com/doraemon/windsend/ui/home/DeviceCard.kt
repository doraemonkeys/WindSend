package com.doraemon.windsend.ui.home

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.transfer.ActiveTransferState
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.transfer.TransferFormatting
import com.doraemon.windsend.transfer.TransferPhase

/**
 * Primary high-frequency interaction surface for a paired desktop peer.
 *
 * Mirrors Flutter WindSend's immediate muscle memory: expanded by default on open with centered
 * one-tap Copy, Push, and Transfer File rows, plus a quick text compose shortcut on the header
 * and long-press access to Ping, Swap Clipboard, Edit, and Delete.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DeviceCard(
    device: DeviceProfile,
    isBusy: Boolean,
    showBusyIndicator: Boolean = isBusy,
    activeTransfer: ActiveTransferState?,
    onToggleExpanded: (Boolean) -> Unit,
    onCopy: () -> Unit,
    onPush: () -> Unit,
    onTransferFile: () -> Unit,
    onTransferFolder: () -> Unit,
    onCancelTransfer: () -> Unit,
    onQuickText: () -> Unit,
    onPing: () -> Unit,
    onSyncClipboard: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    var showContextMenu by remember { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current
    // Keep lightweight clipboard actions responsive while a background file transfer runs;
    // only gate overlapping file/folder transfers to respect per-device transfer exclusivity.
    val clipboardActionsEnabled = !isBusy
    val transferActionsEnabled = !isBusy && activeTransfer == null

    Card(
        modifier = Modifier.fillMaxWidth(),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Box {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .combinedClickable(
                            onClick = { onToggleExpanded(!device.unfolded) },
                            onLongClick = { showContextMenu = true },
                        )
                        .padding(start = 16.dp, end = 4.dp, top = 12.dp, bottom = 12.dp),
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
                            style = MaterialTheme.typography.titleMedium,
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
                    IconButton(
                        onClick = onQuickText,
                        enabled = clipboardActionsEnabled,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_edit_note),
                            contentDescription = stringResource(R.string.device_action_quick_text),
                        )
                    }
                    val expandArrowRotation by animateFloatAsState(
                        targetValue = if (device.unfolded) 180f else 0f,
                        animationSpec = tween(durationMillis = EXPAND_CHEVRON_ANIM_MS),
                        label = "deviceCardExpandArrow",
                    )
                    IconButton(onClick = { onToggleExpanded(!device.unfolded) }) {
                        Icon(
                            painter = painterResource(R.drawable.ic_expand_more),
                            contentDescription = stringResource(
                                if (device.unfolded) R.string.device_action_collapse else R.string.device_action_expand,
                            ),
                            modifier = Modifier.graphicsLayer { rotationZ = expandArrowRotation },
                        )
                    }
                }

                DropdownMenu(
                    expanded = showContextMenu,
                    onDismissRequest = { showContextMenu = false },
                ) {
                    if (device.actionPasteFile) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.device_menu_send_folder)) },
                            leadingIcon = {
                                Icon(painterResource(R.drawable.ic_folder), contentDescription = null)
                            },
                            enabled = transferActionsEnabled,
                            onClick = {
                                showContextMenu = false
                                onTransferFolder()
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.device_menu_test_connection)) },
                        leadingIcon = {
                            Icon(painterResource(R.drawable.ic_radar), contentDescription = null)
                        },
                        enabled = clipboardActionsEnabled,
                        onClick = {
                            showContextMenu = false
                            onPing()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.device_menu_sync_clipboard)) },
                        leadingIcon = {
                            Icon(painterResource(R.drawable.ic_sync), contentDescription = null)
                        },
                        enabled = clipboardActionsEnabled,
                        onClick = {
                            showContextMenu = false
                            onSyncClipboard()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.device_menu_edit)) },
                        leadingIcon = { Icon(Icons.Outlined.Edit, contentDescription = null) },
                        onClick = {
                            showContextMenu = false
                            onEdit()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.device_menu_delete)) },
                        leadingIcon = { Icon(Icons.Outlined.Delete, contentDescription = null) },
                        onClick = {
                            showContextMenu = false
                            onDelete()
                        },
                    )
                }
            }

            if (activeTransfer != null) {
                TransferProgressStrip(
                    transfer = activeTransfer,
                    onCancel = onCancelTransfer,
                )
            } else if (showBusyIndicator) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            AnimatedVisibility(visible = device.unfolded) {
                val copyLabel = stringResource(R.string.device_action_copy)
                val pushLabel = stringResource(R.string.device_action_push)
                val transferFileLabel = stringResource(R.string.device_action_transfer_file)
                val actionLabelStyle = MaterialTheme.typography.bodyLarge
                val textMeasurer = rememberTextMeasurer()
                val density = LocalDensity.current
                val alignedLabelWidth = remember(copyLabel, pushLabel, transferFileLabel, actionLabelStyle, density) {
                    val maxWidthPx = listOf(copyLabel, pushLabel, transferFileLabel).maxOf { text ->
                        textMeasurer.measure(text = text, style = actionLabelStyle, maxLines = 1).size.width
                    }
                    with(density) { maxWidthPx.toDp() }
                }

                Column(modifier = Modifier.fillMaxWidth()) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    if (device.actionCopy) {
                        DeviceActionRow(
                            iconRes = R.drawable.ic_content_copy,
                            label = copyLabel,
                            labelWidth = alignedLabelWidth,
                            enabled = clipboardActionsEnabled,
                            onClick = onCopy,
                        )
                    }
                    if (device.actionPasteText) {
                        DeviceActionRow(
                            iconRes = R.drawable.ic_content_paste,
                            label = pushLabel,
                            labelWidth = alignedLabelWidth,
                            enabled = clipboardActionsEnabled,
                            onClick = onPush,
                        )
                    }
                    if (device.actionPasteFile) {
                        DeviceActionRow(
                            iconRes = R.drawable.ic_file_present,
                            label = transferFileLabel,
                            labelWidth = alignedLabelWidth,
                            enabled = transferActionsEnabled,
                            onClick = onTransferFile,
                            onLongClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onTransferFolder()
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TransferProgressStrip(
    transfer: ActiveTransferState,
    onCancel: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, bottom = 10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val headline = if (transfer.phase == TransferPhase.PREPARING || transfer.currentFileName.isBlank()) {
                stringResource(
                    if (transfer.direction == TransferDirection.DOWNLOAD) {
                        R.string.transfer_preparing_download
                    } else {
                        R.string.transfer_preparing
                    },
                )
            } else {
                val arrow = if (transfer.direction == TransferDirection.DOWNLOAD) "↓" else "↑"
                "$arrow ${transfer.currentFileName}"
            }
            Text(
                text = headline,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = onCancel,
                modifier = Modifier.size(32.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = stringResource(R.string.transfer_cancel),
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        val fraction = transfer.progressFraction
        if (fraction != null) {
            val animatedFraction by animateFloatAsState(
                targetValue = fraction.coerceIn(0f, 1f),
                animationSpec = ProgressIndicatorDefaults.ProgressAnimationSpec,
                label = "deviceCardTransferProgress",
            )
            LinearProgressIndicator(
                progress = { animatedFraction },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = 8.dp),
            )
        } else {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = 8.dp),
            )
        }

        if (transfer.phase == TransferPhase.TRANSFERRING) {
            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val sizeProgress = buildString {
                    append(TransferFormatting.formatBytes(transfer.transferredBytes))
                    append(" / ")
                    append(TransferFormatting.formatBytes(transfer.totalBytes))
                    if (transfer.totalFiles > 1) {
                        append(" · ")
                        append("${transfer.completedFiles}/${transfer.totalFiles}")
                    }
                }
                Text(
                    text = sizeProgress,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val relayLabel = if (transfer.connectionMode == ConnectionMode.RELAY) {
                    stringResource(R.string.transfer_mode_relay)
                } else {
                    null
                }
                val speedAndPercent = buildString {
                    if (relayLabel != null) {
                        append(relayLabel)
                        append(" · ")
                    }
                    append("${TransferFormatting.formatPercent(fraction ?: 0f)}%")
                    if (transfer.bytesPerSecond > 0L) {
                        append(" · ")
                        append(TransferFormatting.formatSpeed(transfer.bytesPerSecond))
                    }
                }
                Text(
                    text = speedAndPercent,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DeviceActionRow(
    @DrawableRes iconRes: Int,
    label: String,
    labelWidth: Dp,
    enabled: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
            .combinedClickable(
                enabled = enabled,
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .padding(horizontal = 20.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = if (enabled) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
            },
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = if (enabled) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
            },
            modifier = Modifier.width(labelWidth),
        )
    }
}

private const val EXPAND_CHEVRON_ANIM_MS: Int = 200
