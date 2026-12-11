package com.doraemon.windsend.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.protocol.device.DeviceProfile

@Composable
fun QuickTextDialog(
    deviceName: String,
    onSend: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var content by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.quick_text_title, deviceName)) },
        text = {
            OutlinedTextField(
                value = content,
                onValueChange = { content = it },
                minLines = 3,
                maxLines = 8,
                placeholder = { Text(stringResource(R.string.quick_text_placeholder)) },
                modifier = Modifier.fillMaxWidth(),
            )
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
        confirmButton = {
            Button(
                onClick = { onSend(content) },
                enabled = content.isNotEmpty(),
            ) {
                Text(stringResource(R.string.common_send))
            }
        },
    )
}

@Composable
fun DeviceEditDialog(
    device: DeviceProfile,
    existingDevices: List<DeviceProfile>,
    onSave: (DeviceProfile) -> Unit,
    onDismiss: () -> Unit,
) {
    val resources = LocalResources.current
    var name by remember(device.id) { mutableStateOf(device.name) }
    var host by remember(device.id) { mutableStateOf(device.ip) }
    var portText by remember(device.id) { mutableStateOf(device.port.toString()) }
    var secretKey by remember(device.id) { mutableStateOf(device.secretKeyHex) }
    var certPem by remember(device.id) { mutableStateOf(device.trustedCertificatePem) }
    var autoSelect by remember(device.id) { mutableStateOf(device.autoSelect) }
    var obscureSecret by remember { mutableStateOf(true) }
    var validationError by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.edit_device_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it; validationError = null },
                    singleLine = true,
                    label = { Text(stringResource(R.string.pairing_field_name)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it; validationError = null },
                    singleLine = true,
                    label = { Text(stringResource(R.string.pairing_field_host)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter(Char::isDigit); validationError = null },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    label = { Text(stringResource(R.string.pairing_field_port)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = secretKey,
                    onValueChange = { secretKey = it; validationError = null },
                    singleLine = true,
                    label = { Text(stringResource(R.string.pairing_field_secret)) },
                    visualTransformation = if (obscureSecret) {
                        PasswordVisualTransformation()
                    } else {
                        VisualTransformation.None
                    },
                    trailingIcon = {
                        IconButton(onClick = { obscureSecret = !obscureSecret }) {
                            Icon(
                                painter = painterResource(
                                    if (obscureSecret) R.drawable.ic_visibility else R.drawable.ic_visibility_off,
                                ),
                                contentDescription = stringResource(
                                    if (obscureSecret) {
                                        R.string.pairing_toggle_secret_show
                                    } else {
                                        R.string.pairing_toggle_secret_hide
                                    },
                                ),
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = certPem,
                    onValueChange = { certPem = it; validationError = null },
                    minLines = 3,
                    maxLines = 5,
                    label = { Text(stringResource(R.string.pairing_field_cert)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                AutoSelectSwitchRow(
                    checked = autoSelect,
                    enabled = true,
                    onCheckedChange = { autoSelect = it },
                )
                validationError?.let { msg ->
                    StatusBanner(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        text = msg,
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
                    val result = validateManualDevice(
                        resources = resources,
                        existingDevices = existingDevices,
                        editingId = device.id,
                        name = name,
                        host = host,
                        portText = portText,
                        secretKey = secretKey,
                        certPem = certPem,
                        autoSelect = autoSelect,
                    )
                    result.onSuccess(onSave).onFailure { err ->
                        validationError = err.message
                    }
                },
            ) {
                Text(stringResource(R.string.common_save))
            }
        },
    )
}
