package com.doraemon.windsend.shortcut

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.transfer.TransferDirection

private val palette = listOf(
    ShortcutAppearance.default(TransferDirection.UPLOAD).background,
    ShortcutAppearance.default(TransferDirection.DOWNLOAD).background,
    0xFFFFB330.toInt(), 0xFFE14F38.toInt(), 0xFF923FA9.toInt(), 0xFF364150.toInt(),
)
private const val SYMBOLS_PER_ROW = 5

@Composable
internal fun ColorChoices(
    rgb: String,
    onColor: (String) -> Unit,
    showHex: Boolean,
    onShowHex: (Boolean) -> Unit,
    enabled: Boolean,
) {
    val selected = parseShortcutColor(rgb)
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.shortcut_background_color),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall,
            )
            TextButton(onClick = { onShowHex(!showHex) }, enabled = enabled && selected != null) {
                Text(if (selected == null) "#" else "#" + selected.rgbHex())
                Icon(Icons.Outlined.Edit, null, Modifier.padding(start = 6.dp).size(16.dp))
            }
        }
        Row(Modifier.fillMaxWidth().selectableGroup()) {
            for (color in palette) {
                val active = selected == color
                Box(
                    Modifier.weight(1f).height(48.dp).clip(CircleShape)
                        .selectable(active, enabled, Role.RadioButton) { onColor(color.rgbHex()) }
                        .semantics { contentDescription = "#" + color.rgbHex() },
                    contentAlignment = Alignment.Center,
                ) {
                    val ring = if (active) Modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                    else Modifier
                    Box(ring.padding(4.dp).size(34.dp).background(Color(color), CircleShape))
                }
            }
        }
        if (showHex) {
            OutlinedTextField(
                value = rgb,
                onValueChange = { onColor(it.trim().removePrefix("#")) },
                label = { Text(stringResource(R.string.shortcut_background_color)) },
                prefix = { Text("#") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                enabled = enabled,
                singleLine = true,
                isError = selected == null,
                supportingText = if (selected == null) {
                    { Text(stringResource(R.string.shortcut_color_invalid)) }
                } else null,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
internal fun ArtworkChoices(
    selected: ShortcutArtwork,
    onSelect: (ShortcutArtwork) -> Unit,
    onPickPhoto: () -> Unit,
    enabled: Boolean,
) {
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.shortcut_icon),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall,
            )
            TextButton(onClick = onPickPhoto, enabled = enabled) {
                Text(stringResource(R.string.shortcut_pick_image))
            }
        }
        ShortcutArtwork.Symbol.entries.chunked(SYMBOLS_PER_ROW).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { symbol ->
                    ShortcutIconChoice(symbol.glyph, symbol.description, selected == symbol, enabled) {
                        onSelect(symbol)
                    }
                }
            }
        }
    }
}

@Composable
internal fun RowScope.ShortcutIconChoice(
    @DrawableRes glyph: Int,
    @StringRes description: Int,
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.weight(1f).height(48.dp).clip(MaterialTheme.shapes.medium)
            .background(if (selected) colors.primaryContainer else colors.surfaceContainerHigh)
            .selectable(selected, enabled, Role.RadioButton, onClick = onSelect),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(glyph),
            stringResource(description),
            tint = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
        )
    }
}
