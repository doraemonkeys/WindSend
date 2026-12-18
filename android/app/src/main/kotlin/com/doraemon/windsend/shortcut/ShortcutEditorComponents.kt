package com.doraemon.windsend.shortcut

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ShortcutEditorSheet(
    @StringRes title: Int,
    spacing: Dp,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(spacing),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Outlined.Close, stringResource(R.string.common_close))
                }
            }
            content()
        }
    }
}

@Composable
internal fun ShortcutNameField(
    name: String,
    @StringRes label: Int,
    placeholder: String,
    maxLength: Int,
    enabled: Boolean,
    suffix: @Composable (() -> Unit)? = null,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = name,
        onValueChange = {
            if (it.codePointCount(0, it.length) <= maxLength) onChange(it.replace('\n', ' ').replace('\r', ' '))
        },
        label = { Text(stringResource(label)) },
        placeholder = { Text(placeholder) },
        trailingIcon = if (name.isEmpty()) null else {
            {
                IconButton(onClick = { onChange("") }, enabled = enabled) {
                    Icon(Icons.Outlined.Close, stringResource(R.string.common_clear))
                }
            }
        },
        suffix = suffix,
        enabled = enabled,
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}
