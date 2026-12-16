package com.doraemon.windsend.shortcut

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.runtime.ClipboardOutcome
import com.doraemon.windsend.runtime.ClipboardStatus
import com.doraemon.windsend.transfer.ActiveTransferState
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.ui.device.DeviceIdentity
import com.doraemon.windsend.ui.device.TransferProgressStrip
import com.doraemon.windsend.ui.home.ActionFeedback
import com.doraemon.windsend.ui.home.FeedbackActions
import com.doraemon.windsend.ui.home.FeedbackButtons

@Composable
internal fun ShortcutOverlay(
    shortcut: ClipboardShortcut,
    state: ShortcutState,
    active: ActiveTransferState?,
    onSelect: (String, SelectionPolicy) -> Unit,
    onRetry: () -> Unit,
    onSendCurrent: () -> Unit,
    fileActions: ActionFeedback?,
    feedbackActions: FeedbackActions,
    onCopy: () -> Unit,
    onBackground: () -> Unit,
    onDismiss: () -> Unit,
    onOpenApp: () -> Unit,
) {
    if (state == ShortcutState.Closed || state == ShortcutState.Background) return
    val direction = shortcut.direction
    val upload = direction == TransferDirection.UPLOAD
    Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
        if (state !is ShortcutState.Transferring && state !is ShortcutState.Running) {
            Box(Modifier.matchParentSize().clickable(interactionSource = null, indication = null, onClick = onDismiss))
        }
        Surface(
            modifier = Modifier.padding(24.dp).widthIn(max = 360.dp).fillMaxWidth(),
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shadowElevation = 8.dp,
        ) {
            Column(
                modifier = Modifier.animateContentSize().verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (state) {
                    ShortcutState.Opening, is ShortcutState.Running, is ShortcutState.Transferring -> {
                        ProgressMark(direction, active == null)
                        Title(stringResource(if (upload) R.string.shortcut_uploading else R.string.shortcut_downloading))
                        when (state) {
                            is ShortcutState.Running -> {
                                Detail(state.device.name)
                                TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
                                TextButton(onClick = onBackground) { Text(stringResource(R.string.share_continue_background)) }
                            }
                            is ShortcutState.Transferring -> {
                                Detail(state.device.name)
                                if (active != null) {
                                    TransferProgressStrip(active, onDismiss)
                                    TextButton(onClick = onBackground) {
                                        Text(stringResource(R.string.share_continue_background))
                                    }
                                }
                            }
                            else -> Unit
                        }
                    }
                    is ShortcutState.Choose -> {
                        Title(stringResource(if (upload) R.string.shortcut_choose_upload else R.string.shortcut_choose_download))
                        val sole = state.devices.singleOrNull()?.takeIf { shortcut.target == ShortcutTarget.Automatic }
                        var rememberDevice by rememberSaveable(sole?.id) { mutableStateOf(false) }
                        if (sole != null) {
                            Row(
                                Modifier.fillMaxWidth()
                                    .toggleable(rememberDevice, role = Role.Checkbox) { rememberDevice = it }
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(checked = rememberDevice, onCheckedChange = null)
                                Text(stringResource(R.string.shortcut_remember_sole, sole.name), Modifier.padding(start = 8.dp))
                            }
                        }
                        val policy = if (rememberDevice) SelectionPolicy.WHEN_SOLE else SelectionPolicy.ONCE
                        state.devices.forEach { device ->
                            Row(
                                Modifier.fillMaxWidth().clickable { onSelect(device.id, policy) }.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) { DeviceIdentity(device) }
                        }
                        TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
                    }
                    is ShortcutState.Finished -> {
                        val status = state.result.status
                        val canRetry = !upload || state.original != null
                        ResultMark(status)
                        val message = state.result.message(LocalResources.current)
                        when (status) {
                            ClipboardStatus.SUCCESS, ClipboardStatus.EMPTY -> {
                                Title(message)
                                if (state.result !is ClipboardOutcome.Files) Detail(state.device.name)
                            }
                            ClipboardStatus.NOTICE -> {
                                Title(stringResource(R.string.shortcut_notice))
                                Detail(message)
                            }
                            ClipboardStatus.FAILURE -> {
                                Title(stringResource(if (upload) R.string.shortcut_upload_failed else R.string.shortcut_download_failed))
                                Detail(state.device.name)
                                Detail(message)
                                if (state.original == PushSource.URI) Detail(stringResource(R.string.shortcut_source_hint))
                                if (canRetry) {
                                    val retry = when (state.original) {
                                        PushSource.TEXT -> R.string.shortcut_retry_original
                                        PushSource.URI -> R.string.shortcut_retry_files
                                        null -> R.string.common_retry
                                    }
                                    Actions(retry, onRetry, onDismiss)
                                }
                                if (upload) TextButton(onClick = onSendCurrent) {
                                    Text(stringResource(R.string.shortcut_send_current))
                                }
                            }
                        }
                        if (fileActions != null) {
                            Row {
                                FeedbackButtons(fileActions, feedbackActions, MaterialTheme.colorScheme.primary, showLabels = true)
                            }
                        }
                        if (state.result.canCopy) Button(onClick = onCopy) {
                            Text(stringResource(R.string.history_action_copy))
                        }
                        if (status == ClipboardStatus.NOTICE || fileActions != null ||
                            (status == ClipboardStatus.FAILURE && !canRetry)
                        ) {
                            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) }
                        }
                    }
                    ShortcutState.NoDevices, ShortcutState.Removed, is ShortcutState.LoadFailed -> {
                        ResultMark(ClipboardStatus.NOTICE)
                        Title(stringResource(direction.label))
                        Detail(
                            stringResource(
                                when (state) {
                                    ShortcutState.NoDevices -> R.string.shortcut_no_devices
                                    ShortcutState.Removed -> R.string.shortcut_removed
                                    else -> R.string.err_device_load_failed
                                },
                            ),
                        )
                        if (state is ShortcutState.LoadFailed) Actions(R.string.common_retry, onRetry, onDismiss)
                        else Actions(R.string.share_open_app, onOpenApp, onDismiss)
                    }
                    ShortcutState.Closed, ShortcutState.Background -> Unit
                }
            }
        }
    }
}

@Composable
private fun Title(text: String) {
    Text(
        text, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun Detail(text: String) {
    Text(
        text, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun Actions(label: Int, action: () -> Unit, dismiss: () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onClick = dismiss) { Text(stringResource(R.string.common_close)) }
        Button(onClick = action) { Text(stringResource(label)) }
    }
}

@Composable
private fun ProgressMark(direction: TransferDirection, spinning: Boolean) {
    Box(Modifier.size(64.dp), contentAlignment = Alignment.Center) {
        Icon(
            painterResource(direction.glyph), null, modifier = Modifier.size(36.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        if (spinning) CircularProgressIndicator(Modifier.fillMaxSize(), strokeWidth = 3.dp)
    }
}

private val SuccessGreen = Color(0xFF138452)
private const val RESULT_ANIMATION_MS = 200

@Composable
private fun ResultMark(status: ClipboardStatus) {
    val (background, glyph) = when (status) {
        ClipboardStatus.SUCCESS -> SuccessGreen to Icons.Outlined.Check
        ClipboardStatus.FAILURE -> MaterialTheme.colorScheme.error to Icons.Outlined.Close
        ClipboardStatus.NOTICE, ClipboardStatus.EMPTY -> MaterialTheme.colorScheme.primary to Icons.Outlined.Info
    }
    val scale = remember(status) { Animatable(0.6f) }
    LaunchedEffect(scale) { scale.animateTo(1f, tween(RESULT_ANIMATION_MS)) }
    Surface(Modifier.size(64.dp).scale(scale.value), shape = CircleShape, color = background) {
        Icon(glyph, null, modifier = Modifier.padding(12.dp), tint = Color.White)
    }
}
