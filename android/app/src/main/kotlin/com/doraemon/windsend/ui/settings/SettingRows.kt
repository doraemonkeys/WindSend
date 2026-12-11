package com.doraemon.windsend.ui.settings

import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role

internal const val DISABLED_CONTENT_ALPHA: Float = 0.38f

@Composable
internal fun listItemColorsForEnabled(enabled: Boolean): ListItemColors {
    if (enabled) return ListItemDefaults.colors()
    val dimmed = MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA)
    return ListItemDefaults.colors(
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
