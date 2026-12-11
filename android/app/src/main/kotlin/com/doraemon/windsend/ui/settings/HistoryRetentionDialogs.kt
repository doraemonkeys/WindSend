package com.doraemon.windsend.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.history.HistoryRetentionPolicy
import com.doraemon.windsend.ui.history.formatRetentionCount
import com.doraemon.windsend.ui.history.formatRetentionDays

@Composable
internal fun HistoryRetentionDaysDialog(
    currentDays: Int,
    onSelectDays: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val resources = LocalResources.current
    var showCustomInput by remember { mutableStateOf(false) }

    if (showCustomInput) {
        CustomNumericRetentionDialog(
            title = stringResource(R.string.settings_history_max_days),
            hint = stringResource(R.string.settings_history_custom_days_hint),
            initialValue = currentDays,
            onConfirm = { value ->
                showCustomInput = false
                onSelectDays(value)
            },
            onDismiss = { showCustomInput = false },
        )
        return
    }

    val isPreset = currentDays in HistoryRetentionPolicy.PRESET_DAYS
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_history_max_days)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                HistoryRetentionPolicy.PRESET_DAYS.forEach { preset ->
                    RetentionRadioRow(
                        label = formatRetentionDays(resources, preset),
                        supporting = if (preset == 0) {
                            stringResource(R.string.settings_history_days_forever_hint)
                        } else {
                            null
                        },
                        selected = isPreset && currentDays == preset,
                        onSelect = { onSelectDays(preset) },
                    )
                }
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                RetentionRadioRow(
                    label = if (isPreset) {
                        stringResource(R.string.settings_history_custom_value)
                    } else {
                        "${stringResource(R.string.settings_history_custom_value)} (${formatRetentionDays(resources, currentDays)})"
                    },
                    supporting = null,
                    selected = !isPreset,
                    onSelect = { showCustomInput = true },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_close))
            }
        },
    )
}

@Composable
internal fun HistoryRetentionCountDialog(
    currentCount: Int,
    onSelectCount: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val resources = LocalResources.current
    var showCustomInput by remember { mutableStateOf(false) }

    if (showCustomInput) {
        CustomNumericRetentionDialog(
            title = stringResource(R.string.settings_history_max_count),
            hint = stringResource(R.string.settings_history_custom_count_hint),
            initialValue = currentCount,
            onConfirm = { value ->
                showCustomInput = false
                onSelectCount(value)
            },
            onDismiss = { showCustomInput = false },
        )
        return
    }

    val isPreset = currentCount in HistoryRetentionPolicy.PRESET_COUNTS
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_history_max_count)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                HistoryRetentionPolicy.PRESET_COUNTS.forEach { preset ->
                    RetentionRadioRow(
                        label = formatRetentionCount(resources, preset),
                        supporting = if (preset == 0) {
                            stringResource(R.string.settings_history_count_unlimited_hint)
                        } else {
                            null
                        },
                        selected = isPreset && currentCount == preset,
                        onSelect = { onSelectCount(preset) },
                    )
                }
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                RetentionRadioRow(
                    label = if (isPreset) {
                        stringResource(R.string.settings_history_custom_value)
                    } else {
                        "${stringResource(R.string.settings_history_custom_value)} (${formatRetentionCount(resources, currentCount)})"
                    },
                    supporting = null,
                    selected = !isPreset,
                    onSelect = { showCustomInput = true },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_close))
            }
        },
    )
}

@Composable
private fun RetentionRadioRow(
    label: String,
    supporting: String?,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Column(modifier = Modifier.padding(start = 8.dp)) {
            Text(text = label, style = MaterialTheme.typography.bodyLarge)
            if (supporting != null) {
                Text(
                    text = supporting,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun CustomNumericRetentionDialog(
    title: String,
    hint: String,
    initialValue: Int,
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember(initialValue) { mutableStateOf(initialValue.toString()) }
    val parsed = draft.trim().toIntOrNull()?.takeIf { it >= 0 }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = draft,
                    onValueChange = { next ->
                        if (next.all { it.isDigit() } && next.length <= 7) {
                            draft = next
                        }
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        autoCorrectEnabled = false,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
        confirmButton = {
            Button(
                onClick = { parsed?.let(onConfirm) },
                enabled = parsed != null,
            ) {
                Text(stringResource(R.string.common_save))
            }
        },
    )
}
