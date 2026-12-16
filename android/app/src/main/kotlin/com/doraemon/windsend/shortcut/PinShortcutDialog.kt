package com.doraemon.windsend.shortcut

import android.content.pm.ShortcutManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.doraemon.windsend.R
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.transfer.TransferDirection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun PinShortcutDialog(
    target: ShortcutTarget,
    devices: List<DeviceProfile>,
    diagnostics: DiagnosticRecorder,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val device = devices.firstOrNull { it.id == (target as? ShortcutTarget.Device)?.id }
    var rejected by remember { mutableStateOf(false) }
    var pinned by remember { mutableStateOf(emptySet<String>()) }
    val scope = rememberCoroutineScope()
    // The launcher may decline a submitted request, so recheck its pinned list after confirmation.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        scope.launch {
            pinned = withContext(Dispatchers.IO) {
                runCatching {
                    context.getSystemService(ShortcutManager::class.java)?.pinnedShortcuts.orEmpty().map { it.id }.toSet()
                }.getOrDefault(emptySet())
            }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.shortcut_menu)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (target is ShortcutTarget.Device && device == null) {
                    Text(stringResource(R.string.shortcut_removed))
                    return@Column
                }
                Text(
                    if (device == null) stringResource(R.string.shortcut_automatic_hint)
                    else stringResource(R.string.shortcut_direct_hint, device.name),
                )
                for (direction in TransferDirection.entries) {
                    val shortcut = ClipboardShortcut(direction, target)
                    val added = shortcut.id in pinned
                    Row(
                        Modifier.fillMaxWidth().clickable {
                            rejected = !requestPin(context, shortcut, device?.name, diagnostics)
                        }.padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Surface(shape = CircleShape, color = Color(direction.iconColor), contentColor = Color.White) {
                            Icon(painterResource(direction.glyph), null, Modifier.padding(8.dp).size(24.dp))
                        }
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(direction.label), style = MaterialTheme.typography.titleMedium)
                            Text(
                                stringResource(
                                    if (direction == TransferDirection.UPLOAD) R.string.shortcut_upload_hint
                                    else R.string.shortcut_download_hint,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Icon(
                            if (added) Icons.Outlined.Check else Icons.Outlined.Add,
                            stringResource(if (added) R.string.shortcut_pinned else R.string.shortcut_add),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                if (rejected) Text(stringResource(R.string.shortcut_pin_failed), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) } },
    )
}
