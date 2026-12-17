package com.doraemon.windsend.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R

internal const val DISABLED_CONTENT_ALPHA: Float = 0.38f
private const val SECTION_CARD_BORDER_ALPHA: Float = 0.72f

/**
 * Grouped Material 3 card container for Settings and Device Settings sections.
 *
 * Uses `surfaceContainerLow` plus a hairline outline border (and transparent inner `ListItem`
 * containers via [listItemColorsForEnabled]) so grouped rows stay visually distinct from the
 * page surface instead of blending flatly into `colorScheme.surface`.
 */
@Composable
internal fun SettingsSectionCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    OutlinedCard(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.outlinedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        border = BorderStroke(
            width = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = SECTION_CARD_BORDER_ALPHA),
        ),
        content = content,
    )
}

@Composable
internal fun listItemColorsForEnabled(enabled: Boolean): ListItemColors {
    if (enabled) {
        return ListItemDefaults.colors(containerColor = Color.Transparent)
    }
    val dimmed = MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA)
    return ListItemDefaults.colors(
        containerColor = Color.Transparent,
        headlineColor = dimmed,
        supportingColor = dimmed,
        leadingIconColor = dimmed,
        trailingIconColor = dimmed,
    )
}

/**
 * Full-row toggleable Material 3 switch row with proper accessibility semantics and dimmed
 * disabled colors, avoiding tiny switch-only touch targets across Settings screens.
 */
@Composable
internal fun SwitchSettingRow(
    headlineContent: @Composable () -> Unit,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    supportingContent: (@Composable () -> Unit)? = null,
    leadingContent: (@Composable () -> Unit)? = null,
) {
    ListItem(
        modifier = modifier.toggleable(
            value = checked,
            enabled = enabled,
            role = Role.Switch,
            onValueChange = onCheckedChange,
        ),
        colors = listItemColorsForEnabled(enabled),
        leadingContent = leadingContent,
        headlineContent = headlineContent,
        supportingContent = supportingContent,
        trailingContent = {
            Switch(
                checked = checked,
                enabled = enabled,
                onCheckedChange = null,
            )
        },
    )
}

@Composable
internal fun BackupSettingsRow(onOpenBackup: () -> Unit) {
    ListItem(
        modifier = Modifier.clickable(onClick = onOpenBackup),
        colors = listItemColorsForEnabled(true),
        leadingContent = { Icon(painterResource(R.drawable.ic_backup), contentDescription = null) },
        headlineContent = { Text(stringResource(R.string.backup_title)) },
        supportingContent = { Text(stringResource(R.string.backup_subtitle)) },
        trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null) },
    )
}
