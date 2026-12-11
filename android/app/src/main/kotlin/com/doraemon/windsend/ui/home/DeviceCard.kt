package com.doraemon.windsend.ui.home

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.protocol.device.DeviceProfile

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
    onToggleExpanded: (Boolean) -> Unit,
    onCopy: () -> Unit,
    onPush: () -> Unit,
    onTransferFile: () -> Unit,
    onQuickText: () -> Unit,
    onPing: () -> Unit,
    onSyncClipboard: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    var showContextMenu by remember { mutableStateOf(false) }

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
                        painter = painterResource(R.drawable.ic_computer),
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
                        Text(
                            text = device.endpoint.authority,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(
                        onClick = onQuickText,
                        enabled = !isBusy,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_edit_note),
                            contentDescription = stringResource(R.string.device_action_quick_text),
                        )
                    }
                    IconButton(onClick = { onToggleExpanded(!device.unfolded) }) {
                        Icon(
                            painter = painterResource(
                                if (device.unfolded) R.drawable.ic_expand_less else R.drawable.ic_expand_more,
                            ),
                            contentDescription = stringResource(
                                if (device.unfolded) R.string.device_action_collapse else R.string.device_action_expand,
                            ),
                        )
                    }
                }

                DropdownMenu(
                    expanded = showContextMenu,
                    onDismissRequest = { showContextMenu = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.device_menu_test_connection)) },
                        leadingIcon = {
                            Icon(painterResource(R.drawable.ic_radar), contentDescription = null)
                        },
                        enabled = !isBusy,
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
                        enabled = !isBusy,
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

            if (isBusy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            AnimatedVisibility(visible = device.unfolded) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    if (device.actionCopy) {
                        DeviceActionRow(
                            iconRes = R.drawable.ic_content_copy,
                            label = stringResource(R.string.device_action_copy),
                            enabled = !isBusy,
                            onClick = onCopy,
                        )
                    }
                    if (device.actionPasteText) {
                        DeviceActionRow(
                            iconRes = R.drawable.ic_content_paste,
                            label = stringResource(R.string.device_action_push),
                            enabled = !isBusy,
                            onClick = onPush,
                        )
                    }
                    if (device.actionPasteFile) {
                        DeviceActionRow(
                            iconRes = R.drawable.ic_file_present,
                            label = stringResource(R.string.device_action_transfer_file),
                            enabled = !isBusy,
                            onClick = onTransferFile,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DeviceActionRow(
    @DrawableRes iconRes: Int,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
            .combinedClickable(enabled = enabled, onClick = onClick)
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
            color = if (enabled) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
            },
        )
    }
}
