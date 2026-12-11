package com.doraemon.windsend.ui.home

import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.doraemon.windsend.R
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.ui.settings.DISABLED_CONTENT_ALPHA

/**
 * Centered Material 3 action sheet triggered by long-pressing a [DeviceCard] header.
 *
 * Replaces a top-left anchored `DropdownMenu` so multi-device users always see the target device's
 * name and endpoint before invoking secondary or destructive actions, while matching Flutter's
 * centered modal muscle memory.
 */
@Composable
internal fun DeviceActionsDialog(
    device: DeviceProfile,
    subtitle: String,
    clipboardActionsEnabled: Boolean,
    transferActionsEnabled: Boolean,
    onTransferFolder: () -> Unit,
    onTransferMedia: () -> Unit,
    onPing: () -> Unit,
    onSyncClipboard: () -> Unit,
    onOpenClipboardSync: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier
                .widthIn(max = DIALOG_MAX_WIDTH_DP)
                .fillMaxWidth(),
            shape = RoundedCornerShape(DIALOG_CORNER_RADIUS_DP),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
            shadowElevation = 8.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 14.dp),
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
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

                if (device.actionPasteFile) {
                    DeviceActionDialogRow(
                        iconRes = R.drawable.ic_folder,
                        label = stringResource(R.string.device_menu_send_folder),
                        enabled = transferActionsEnabled,
                        onClick = {
                            onDismiss()
                            onTransferFolder()
                        },
                    )
                    DeviceActionDialogRow(
                        iconRes = R.drawable.ic_image,
                        label = stringResource(R.string.device_menu_send_media),
                        enabled = transferActionsEnabled,
                        onClick = {
                            onDismiss()
                            onTransferMedia()
                        },
                    )
                }
                DeviceActionDialogRow(
                    iconRes = R.drawable.ic_radar,
                    label = stringResource(R.string.device_menu_test_connection),
                    enabled = clipboardActionsEnabled,
                    onClick = {
                        onDismiss()
                        onPing()
                    },
                )
                DeviceActionDialogRow(
                    iconRes = R.drawable.ic_sync,
                    label = stringResource(R.string.device_menu_sync_clipboard),
                    enabled = clipboardActionsEnabled,
                    onClick = {
                        onDismiss()
                        onSyncClipboard()
                    },
                )
                DeviceActionDialogRow(
                    iconRes = R.drawable.ic_sync_alt,
                    label = stringResource(R.string.device_menu_live_clipboard_sync),
                    enabled = true,
                    onClick = {
                        onDismiss()
                        onOpenClipboardSync()
                    },
                )
                DeviceActionDialogVectorRow(
                    icon = Icons.Outlined.Edit,
                    label = stringResource(R.string.device_menu_edit),
                    enabled = true,
                    onClick = {
                        onDismiss()
                        onEdit()
                    },
                )

                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 4.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                )

                DeviceActionDialogVectorRow(
                    icon = Icons.Outlined.Delete,
                    label = stringResource(R.string.device_menu_delete),
                    enabled = true,
                    tint = MaterialTheme.colorScheme.error,
                    onClick = {
                        onDismiss()
                        onDelete()
                    },
                )
            }
        }
    }
}

@Composable
private fun DeviceActionDialogRow(
    @DrawableRes iconRes: Int,
    label: String,
    enabled: Boolean,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    onClick: () -> Unit,
) {
    val contentColor = if (enabled) tint else MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = ACTION_ROW_MIN_HEIGHT_DP)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(22.dp),
        )
        Spacer(modifier = Modifier.width(16.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun DeviceActionDialogVectorRow(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    onClick: () -> Unit,
) {
    val contentColor = if (enabled) tint else MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = ACTION_ROW_MIN_HEIGHT_DP)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(22.dp),
        )
        Spacer(modifier = Modifier.width(16.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private val DIALOG_MAX_WIDTH_DP = 360.dp
private val DIALOG_CORNER_RADIUS_DP = 28.dp
private val ACTION_ROW_MIN_HEIGHT_DP = 52.dp
