package com.doraemon.windsend.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.platform.FilePickerAppDiscovery
import com.doraemon.windsend.platform.FilePickerPreference
import com.doraemon.windsend.platform.InstalledFilePickerApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private enum class FilePickerChoice {
    SYSTEM_DOCUMENT,
    SYSTEM_CONTENT,
    CUSTOM_APP,
}

@Composable
internal fun FilePickerSettingDialog(
    currentPreference: FilePickerPreference,
    onConfirm: (FilePickerPreference) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var selectedChoice by remember(currentPreference) {
        mutableStateOf(
            when (currentPreference) {
                FilePickerPreference.SystemDocument -> FilePickerChoice.SYSTEM_DOCUMENT
                FilePickerPreference.SystemContent -> FilePickerChoice.SYSTEM_CONTENT
                is FilePickerPreference.CustomApp -> FilePickerChoice.CUSTOM_APP
            },
        )
    }
    var packageDraft by remember(currentPreference) {
        mutableStateOf((currentPreference as? FilePickerPreference.CustomApp)?.packageName.orEmpty())
    }
    var installedApps by remember { mutableStateOf<List<InstalledFilePickerApp>>(emptyList()) }
    var isScanningApps by remember { mutableStateOf(true) }

    // PackageManager discovery stays strictly lazy inside Settings and off the main thread.
    LaunchedEffect(context) {
        installedApps = withContext(Dispatchers.IO) {
            FilePickerAppDiscovery.queryInstalledApps(context)
        }
        isScanningApps = false
    }

    val trimmedPackage = packageDraft.trim()
    val isPackageValid = FilePickerPreference.isValidPackageName(trimmedPackage)
    val inDetectedList = installedApps.any { it.packageName == trimmedPackage }
    val manualPackageAvailable by produceState(
        initialValue = true,
        key1 = selectedChoice,
        key2 = trimmedPackage,
        key3 = isScanningApps,
    ) {
        value = when {
            selectedChoice != FilePickerChoice.CUSTOM_APP -> true
            !isPackageValid -> true
            inDetectedList -> true
            isScanningApps -> true
            else -> withContext(Dispatchers.IO) {
                FilePickerAppDiscovery.isCustomPickerAvailable(context, trimmedPackage)
            }
        }
    }

    val canSave = selectedChoice != FilePickerChoice.CUSTOM_APP || isPackageValid

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_file_picker)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                PickerOptionRow(
                    title = stringResource(R.string.settings_file_picker_system_document),
                    subtitle = stringResource(R.string.settings_file_picker_system_document_subtitle),
                    selected = selectedChoice == FilePickerChoice.SYSTEM_DOCUMENT,
                    onSelect = { selectedChoice = FilePickerChoice.SYSTEM_DOCUMENT },
                )
                PickerOptionRow(
                    title = stringResource(R.string.settings_file_picker_system_content),
                    subtitle = stringResource(R.string.settings_file_picker_system_content_subtitle),
                    selected = selectedChoice == FilePickerChoice.SYSTEM_CONTENT,
                    onSelect = { selectedChoice = FilePickerChoice.SYSTEM_CONTENT },
                )
                PickerOptionRow(
                    title = stringResource(R.string.settings_file_picker_custom_app),
                    subtitle = stringResource(R.string.settings_file_picker_custom_app_subtitle),
                    selected = selectedChoice == FilePickerChoice.CUSTOM_APP,
                    onSelect = { selectedChoice = FilePickerChoice.CUSTOM_APP },
                )

                if (selectedChoice == FilePickerChoice.CUSTOM_APP) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                    Text(
                        text = stringResource(R.string.settings_file_picker_detected_apps),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    if (isScanningApps) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = stringResource(R.string.settings_file_picker_scanning_apps),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else if (installedApps.isEmpty()) {
                        Text(
                            text = stringResource(R.string.settings_file_picker_no_detected_apps),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 4.dp),
                        )
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp, bottom = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            installedApps.forEach { app ->
                                val isChosen = trimmedPackage == app.packageName
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { packageDraft = app.packageName },
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (isChosen) {
                                        MaterialTheme.colorScheme.secondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.55f)
                                    },
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = app.label,
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = if (isChosen) {
                                                    MaterialTheme.colorScheme.onSecondaryContainer
                                                } else {
                                                    MaterialTheme.colorScheme.onSurface
                                                },
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = app.packageName,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = if (isChosen) {
                                                    MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
                                                } else {
                                                    MaterialTheme.colorScheme.onSurfaceVariant
                                                },
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        if (isChosen) {
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Icon(
                                                imageVector = Icons.Outlined.Check,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    OutlinedTextField(
                        value = packageDraft,
                        onValueChange = { packageDraft = it },
                        label = { Text(stringResource(R.string.settings_file_picker_package_label)) },
                        placeholder = { Text(stringResource(R.string.settings_file_picker_package_hint)) },
                        singleLine = true,
                        isError = trimmedPackage.isNotEmpty() && !isPackageValid,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            autoCorrectEnabled = false,
                        ),
                        supportingText = when {
                            trimmedPackage.isNotEmpty() && !isPackageValid -> {
                                { Text(stringResource(R.string.settings_file_picker_package_invalid)) }
                            }

                            isPackageValid && !manualPackageAvailable -> {
                                {
                                    Text(
                                        text = stringResource(R.string.settings_file_picker_package_not_found_hint),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }

                            else -> null
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val result = when (selectedChoice) {
                        FilePickerChoice.SYSTEM_DOCUMENT -> FilePickerPreference.SystemDocument
                        FilePickerChoice.SYSTEM_CONTENT -> FilePickerPreference.SystemContent
                        FilePickerChoice.CUSTOM_APP -> FilePickerPreference.customAppOrNull(packageDraft)
                    }
                    if (result != null) {
                        onConfirm(result)
                    }
                },
                enabled = canSave,
            ) {
                Text(stringResource(R.string.common_save))
            }
        },
    )
}

@Composable
private fun PickerOptionRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        RadioButton(
            selected = selected,
            onClick = onSelect,
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(start = 6.dp, top = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
