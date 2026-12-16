package com.doraemon.windsend.shortcut

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.doraemon.windsend.R
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.ui.settings.listItemColorsForEnabled

@Composable
internal fun ShortcutSettingsRow(shortcuts: LauncherShortcuts, device: DeviceProfile?) {
    var editing by rememberSaveable(device?.id) { mutableStateOf(false) }
    val description = if (device == null) stringResource(R.string.shortcut_automatic_hint)
    else stringResource(R.string.shortcut_direct_hint, device.name)
    ListItem(
        modifier = Modifier.clickable { editing = true },
        colors = listItemColorsForEnabled(true),
        leadingContent = { Icon(painterResource(R.drawable.ic_push_pin_outlined), null) },
        headlineContent = { Text(stringResource(R.string.shortcut_menu)) },
        supportingContent = { Text(description) },
        trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), null) },
    )
    if (editing) {
        val target = device?.let { ShortcutTarget.Device(it.id) } ?: ShortcutTarget.Automatic
        ShortcutSheet(shortcuts, target, device?.name, description, onDismiss = { editing = false })
    }
}

private sealed interface PinnedState {
    data object Loading : PinnedState
    data object Failed : PinnedState
    data class Ready(val entries: Map<ClipboardShortcut, ShortcutAppearance>) : PinnedState
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ShortcutSheet(
    shortcuts: LauncherShortcuts,
    target: ShortcutTarget,
    deviceName: String?,
    description: String,
    onDismiss: () -> Unit,
) {
    var direction by rememberSaveable { mutableStateOf(TransferDirection.UPLOAD) }
    val shortcut = ClipboardShortcut(direction, target)
    val drafts = rememberSaveableStateHolder()
    var pinned by remember(shortcuts) { mutableStateOf<PinnedState>(PinnedState.Loading) }
    var revision by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }

    // Launchers may decline a pin without a callback. Recheck when the system dialog closes.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { revision++ }
    LaunchedEffect(shortcuts, revision) {
        pinned = shortcuts.load()?.let { PinnedState.Ready(it) } ?: PinnedState.Failed
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.shortcut_menu), style = MaterialTheme.typography.titleLarge)
                    Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Outlined.Close, stringResource(R.string.common_close))
                }
            }
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                TransferDirection.entries.forEachIndexed { index, item ->
                    SegmentedButton(
                        selected = direction == item,
                        onClick = { direction = item },
                        enabled = !busy,
                        shape = SegmentedButtonDefaults.itemShape(index, TransferDirection.entries.size),
                        icon = { Icon(painterResource(item.glyph), null) },
                        label = { Text(stringResource(item.label)) },
                    )
                }
            }
            when (val snapshot = pinned) {
                PinnedState.Loading -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                PinnedState.Failed -> {
                    Text(stringResource(R.string.shortcut_load_failed))
                    TextButton(onClick = { revision++ }) { Text(stringResource(R.string.common_retry)) }
                }
                is PinnedState.Ready -> drafts.SaveableStateProvider(shortcut.id) {
                    ShortcutEditor(
                        shortcuts = shortcuts,
                        shortcut = shortcut,
                        deviceName = deviceName,
                        pinned = snapshot.entries[shortcut],
                        busy = busy,
                        setBusy = { busy = it },
                        onPublished = { revision++ },
                    )
                }
            }
        }
    }
}
