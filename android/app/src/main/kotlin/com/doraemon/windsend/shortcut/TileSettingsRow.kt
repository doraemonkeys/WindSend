package com.doraemon.windsend.shortcut

import android.content.Intent
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.ui.settings.listItemColorsForEnabled
import kotlinx.coroutines.launch

@Composable
internal fun TileSettingsRow() {
    val context = LocalContext.current
    ListItem(
        modifier = Modifier.clickable {
            // On Android 8–12 the locale override can supply a non-Activity context.
            context.startActivity(
                Intent(context, TilePreferencesActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        },
        colors = listItemColorsForEnabled(true),
        leadingContent = { Icon(painterResource(R.drawable.ic_quick_settings), null) },
        headlineContent = { Text(stringResource(R.string.tile_menu)) },
        supportingContent = { Text(stringResource(R.string.tile_settings_hint)) },
        trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), null) },
    )
}

private sealed interface TileLoad {
    data object Loading : TileLoad
    data object Failed : TileLoad
    data class Ready(val styles: TileAppearances) : TileLoad
}

@Composable
internal fun TileEditorSheet(
    tiles: ClipboardTiles,
    direction: TransferDirection,
    onSelect: (TransferDirection) -> Unit,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
) {
    var load by remember(tiles) { mutableStateOf<TileLoad>(TileLoad.Loading) }
    LaunchedEffect(tiles, load) {
        if (load == TileLoad.Loading) load = tiles.load()?.let(TileLoad::Ready) ?: TileLoad.Failed
    }
    ShortcutEditorSheet(R.string.tile_menu, 16.dp, onDismiss) {
        when (val state = load) {
            TileLoad.Loading -> CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
            TileLoad.Failed -> {
                Text(stringResource(R.string.tile_load_failed))
                TextButton(onClick = { load = TileLoad.Loading }) { Text(stringResource(R.string.common_retry)) }
            }
            is TileLoad.Ready -> TileEditor(state.styles, direction, onSelect, tiles.addRequester) { draft ->
                val saved = tiles.save(draft)
                if (saved) onSaved()
                saved
            }
        }
    }
}

private val draftSaver = listSaver<TileAppearances, String>(
    save = { listOf(it.upload.name, it.upload.preset.key, it.download.name, it.download.preset.key) },
    restore = { TileAppearances(TileAppearance.restore(it[0], it[1]), TileAppearance.restore(it[2], it[3])) },
)

@Composable
private fun TileEditor(
    initial: TileAppearances,
    direction: TransferDirection,
    onSelect: (TransferDirection) -> Unit,
    addRequester: TileAddRequester?,
    save: suspend (TileAppearances) -> Boolean,
) {
    var draft by rememberSaveable(stateSaver = draftSaver) { mutableStateOf(initial) }
    val current = draft[direction]
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failed by remember(draft) { mutableStateOf(false) }

    TilePreviews(draft, direction, !busy, onSelect)
    Text(
        stringResource(R.string.shortcut_automatic_hint),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    // Never carry an unfinished IME composition into the other name.
    key(direction) {
        ShortcutNameField(
            name = current.name,
            label = R.string.tile_name,
            placeholder = stringResource(direction.clipboardLabel),
            maxLength = TileAppearance.MAX_NAME_LENGTH,
            enabled = !busy,
            suffix = { Text("${current.name.codePointCount(0, current.name.length)}/${TileAppearance.MAX_NAME_LENGTH}") },
        ) { name -> draft = draft.with(direction, current.copy(name = name)) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(R.string.tile_preset, stringResource(current.preset.description)),
            style = MaterialTheme.typography.titleSmall,
        )
        Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (preset in TilePreset.entries) {
                ShortcutIconChoice(preset.icon(direction), preset.description, current.preset == preset, !busy) {
                    draft = draft.with(direction, current.copy(preset = preset))
                }
            }
        }
    }
    if (addRequester != null) {
        TileAddAction(addRequester, direction, initial, current != initial[direction], enabled = !busy)
    } else if (!failed) {
        TileAddHint(R.string.tile_add_hint)
    }
    if (failed) {
        Text(
            stringResource(R.string.tile_save_failed),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
        )
    }
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        TextButton(
            onClick = { draft = draft.with(direction, TileAppearance()) },
            enabled = !busy && current != TileAppearance(),
        ) {
            Text(stringResource(R.string.shortcut_reset))
        }
        Button(
            onClick = {
                busy = true
                scope.launch {
                    failed = !save(draft)
                    busy = false
                }
            },
            enabled = !busy && draft != initial,
            modifier = Modifier.weight(1f),
        ) {
            Text(stringResource(R.string.shortcut_save))
        }
    }
}

@Composable
private fun TileAddAction(
    requester: TileAddRequester,
    direction: TransferDirection,
    saved: TileAppearances,
    hasChanges: Boolean,
    enabled: Boolean,
) {
    // Android allows one request per package. Feedback belongs only to the selection that initiated it.
    var pending by remember { mutableStateOf(false) }
    var result by remember(direction) { mutableStateOf<TileAddResult?>(null) }
    val label = stringResource(direction.label)
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        TextButton(
            enabled = enabled && !pending,
            onClick = {
                if (pending) return@TextButton
                pending = true
                result = null
                requester.request(direction, saved) {
                    pending = false
                    result = it
                }
            },
        ) {
            Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(stringResource(R.string.tile_add, label), Modifier.padding(start = 6.dp))
        }
        if (hasChanges) TileAddHint(R.string.tile_add_saved_style)
        Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
            when (result) {
                TileAddResult.ADDED -> TileAddHint(R.string.tile_added, label)
                TileAddResult.ALREADY_ADDED -> TileAddHint(R.string.tile_already_added, label)
                TileAddResult.NOT_ADDED -> TileAddHint(R.string.tile_add_hint)
                TileAddResult.FAILED -> {
                    Text(stringResource(R.string.tile_add_failed), color = MaterialTheme.colorScheme.error)
                    TileAddHint(R.string.tile_add_hint)
                }
                null -> Unit
            }
        }
    }
}

@Composable
private fun TileAddHint(@StringRes message: Int, vararg args: Any) {
    Text(
        stringResource(message, *args),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun TilePreviews(
    draft: TileAppearances,
    selected: TransferDirection,
    enabled: Boolean,
    onSelect: (TransferDirection) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.large
    Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        for (direction in TransferDirection.entries) {
            val style = draft[direction]
            val active = selected == direction
            val outline = if (active) Modifier.border(2.dp, colors.primary, shape) else Modifier
            val tint = if (active) colors.onPrimaryContainer else colors.onSurface
            Column(
                Modifier.weight(1f).clip(shape).then(outline)
                    .background(if (active) colors.primaryContainer else colors.surfaceContainerHigh)
                    .selectable(active, enabled, Role.RadioButton) { onSelect(direction) }
                    .padding(horizontal = 8.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(stringResource(direction.label), style = MaterialTheme.typography.labelMedium, color = tint)
                Icon(painterResource(style.preset.icon(direction)), null, Modifier.size(30.dp), tint)
                Text(
                    style.label(stringResource(direction.clipboardLabel)),
                    style = MaterialTheme.typography.titleSmall,
                    color = tint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
