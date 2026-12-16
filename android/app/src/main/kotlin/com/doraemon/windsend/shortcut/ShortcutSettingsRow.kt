package com.doraemon.windsend.shortcut

import androidx.activity.compose.BackHandler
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
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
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
import kotlinx.coroutines.launch

@Composable
internal fun ShortcutSettingsRow(shortcuts: LauncherShortcuts, devices: List<DeviceProfile>, device: DeviceProfile? = null) {
    var editing by rememberSaveable(device?.id) { mutableStateOf(false) }
    ListItem(
        modifier = Modifier.clickable { editing = true },
        colors = listItemColorsForEnabled(true),
        leadingContent = { Icon(painterResource(R.drawable.ic_push_pin_outlined), null) },
        headlineContent = { Text(stringResource(R.string.shortcut_menu)) },
        supportingContent = {
            Text(if (device == null) stringResource(R.string.shortcut_settings_hint)
            else stringResource(R.string.shortcut_direct_hint, device.name))
        },
        trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), null) },
    )
    if (editing) ShortcutSheet(shortcuts, devices, device) { editing = false }
}

private val targetSaver = Saver<ShortcutTarget, String>(save = { it.suffix }, restore = { ShortcutTarget.parse(it) })

private sealed interface PinnedState {
    data object Loading : PinnedState
    data object Failed : PinnedState
    data class Ready(val entries: Map<ClipboardShortcut, ShortcutAppearance>) : PinnedState
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ShortcutSheet(
    shortcuts: LauncherShortcuts,
    devices: List<DeviceProfile>,
    fixed: DeviceProfile?,
    onDismiss: () -> Unit,
) {
    val drafts = rememberSaveableStateHolder()
    var pinned by remember(shortcuts) { mutableStateOf<PinnedState>(PinnedState.Loading) }
    var revision by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var edit by rememberSaveable { mutableStateOf<TransferDirection?>(null) }
    var selected by rememberSaveable(stateSaver = targetSaver) { mutableStateOf<ShortcutTarget>(ShortcutTarget.Automatic) }
    val target = fixed?.let { ShortcutTarget.Device(it.id) } ?: selected
    val device = devices.firstOrNull { it.id == (target as? ShortcutTarget.Device)?.id }
    val missing = target is ShortcutTarget.Device && device == null
    val scope = rememberCoroutineScope()
    var failed by remember(target) { mutableStateOf(false) }

    // Some launchers confirm a pin without delivering a callback.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { revision++ }
    LaunchedEffect(shortcuts, revision) {
        pinned = shortcuts.load()?.let { PinnedState.Ready(it) } ?: PinnedState.Failed
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        BackHandler(enabled = edit != null) { if (!busy) edit = null }
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val editing = edit
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (editing != null) IconButton(onClick = { edit = null }, enabled = !busy) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.common_back))
                }
                Text(stringResource(editing?.label ?: R.string.shortcut_menu), Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Outlined.Close, stringResource(R.string.common_close))
                }
            }
            TargetChoice(target, device, devices, fixed == null && editing == null, !busy) {
                selected = it
            }
            if (missing) return@Column
            when (val snapshot = pinned) {
                PinnedState.Loading -> CircularProgressIndicator()
                PinnedState.Failed -> {
                    Text(stringResource(R.string.shortcut_load_failed))
                    TextButton(onClick = { revision++ }) { Text(stringResource(R.string.common_retry)) }
                }
                is PinnedState.Ready -> {
                    val directions = editing?.let { listOf(it) } ?: TransferDirection.entries
                    for (direction in directions) {
                        val shortcut = ClipboardShortcut(direction, target)
                        val entry = snapshot.entries[shortcut]
                        val soleId = devices.singleOrNull()?.id
                        if (editing == null) {
                            QuickPinRow(direction, entry, !busy, onEdit = { edit = direction }, onAdd = {
                                scope.launch {
                                    busy = true
                                    try {
                                        val style = ShortcutAppearance.default(direction)
                                        failed = shortcuts.publish(shortcut, device?.name, style, soleId) == PublishResult.REJECTED
                                        revision++
                                    } finally {
                                        busy = false
                                    }
                                }
                            })
                        } else drafts.SaveableStateProvider(shortcut.id) {
                            ShortcutEditor(
                                shortcuts, shortcut, device?.name, entry, soleId, busy,
                                setBusy = { busy = it }, onPublished = { revision++ },
                            )
                        }
                    }
                    if (failed && editing == null) Text(stringResource(R.string.shortcut_pin_failed),
                        color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun TargetChoice(
    target: ShortcutTarget,
    device: DeviceProfile?,
    devices: List<DeviceProfile>,
    selectable: Boolean,
    enabled: Boolean,
    onSelect: (ShortcutTarget) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val automatic = stringResource(R.string.shortcut_automatic)
    val choose = stringResource(R.string.shortcut_ask)
    if (selectable) Box {
        val name = when (target) {
            ShortcutTarget.Automatic -> automatic
            ShortcutTarget.Choose -> choose
            is ShortcutTarget.Device -> device?.name ?: stringResource(R.string.shortcut_removed)
        }
        TextButton(onClick = { expanded = true }, enabled = enabled) {
            Text(stringResource(R.string.shortcut_target, name))
            Icon(painterResource(R.drawable.ic_chevron_right), null)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            val choices = listOf(ShortcutTarget.Automatic to automatic, ShortcutTarget.Choose to choose) +
                devices.map { ShortcutTarget.Device(it.id) to it.name }
            for ((item, label) in choices) {
                DropdownMenuItem(text = { Text(label) }, onClick = { expanded = false; onSelect(item) })
            }
        }
    }
    val hint = when (target) {
        ShortcutTarget.Automatic -> stringResource(R.string.shortcut_automatic_hint)
        ShortcutTarget.Choose -> stringResource(R.string.shortcut_ask_hint)
        is ShortcutTarget.Device -> if (device == null) stringResource(R.string.shortcut_removed)
        else stringResource(R.string.shortcut_direct_hint, device.name)
    }
    Text(hint, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun QuickPinRow(
    direction: TransferDirection,
    pinned: ShortcutAppearance?,
    enabled: Boolean,
    onEdit: () -> Unit,
    onAdd: () -> Unit,
) {
    val label = stringResource(direction.label)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(direction.glyph), null, tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(label, style = MaterialTheme.typography.titleMedium)
            val hint = if (direction == TransferDirection.UPLOAD) R.string.shortcut_upload_hint
            else R.string.shortcut_download_hint
            Text(pinned?.customName ?: stringResource(hint), style = MaterialTheme.typography.bodySmall)
        }
        TextButton(onClick = if (pinned == null) onAdd else onEdit, enabled = enabled) {
            Text(stringResource(if (pinned == null) R.string.shortcut_quick_add else R.string.shortcut_pinned_short))
        }
        IconButton(onClick = onEdit, enabled = enabled) {
            Icon(Icons.Outlined.Edit, stringResource(R.string.shortcut_customize, label))
        }
    }
}
