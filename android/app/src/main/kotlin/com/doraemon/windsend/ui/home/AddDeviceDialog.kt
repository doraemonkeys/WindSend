package com.doraemon.windsend.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.protocol.client.MatchOutcome
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile

/**
 * Three-mode device pairing dialog faithful to Flutter WindSend's `AddNewDeviceDialog`:
 * Automatic LAN Quick Pair, Direct IP:Port Quick Pair, and complete Manual configuration.
 */
@Composable
internal fun AddDeviceDialog(
    session: PairingSession,
    existingDevices: List<DeviceProfile>,
    nextDiagnosticOpId: () -> String,
    onDiscover: suspend () -> MatchOutcome,
    onPairAt: suspend (DeviceEndpoint) -> MatchOutcome,
    onCreateFromMatch: (
        outcome: MatchOutcome,
        autoSelect: Boolean,
        customName: String?,
        updateExistingDevice: DeviceProfile?,
    ) -> DeviceProfile,
    onSaveProfile: (DeviceProfile) -> Unit,
    onOpenDiagnostics: ((String) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val resources = LocalResources.current
    var obscureSecret by remember { mutableStateOf(true) }
    var focusDirectHost by remember { mutableStateOf(false) }
    val directHostFocusRequester = remember { FocusRequester() }
    LaunchedEffect(focusDirectHost) {
        if (focusDirectHost) {
            directHostFocusRequester.requestFocus()
            focusDirectHost = false
        }
    }

    val mode = session.mode
    val attempt = session.attempt
    val isPairing = attempt is PairingAttempt.Running
    val readyOutcome = (attempt as? PairingAttempt.Ready)?.outcome
    val matchingExistingDevice = remember(readyOutcome, existingDevices) {
        val rawName = readyOutcome?.deviceName?.trim() ?: return@remember null
        existingDevices.firstOrNull { it.name.trim() == rawName }
    }
    val canSubmit = !isPairing && (mode == PairingMode.MANUAL || readyOutcome != null)

    fun startDiscovery() {
        session.start(null, nextDiagnosticOpId(), existingDevices.map { it.name }, onDiscover)
    }

    fun startDirectPair() {
        val port = session.portText.trim().toIntOrNull()
        if (session.host.trim().isEmpty()) {
            session.validationError = resources.getString(R.string.pairing_err_host_empty)
            return
        }
        if (port == null || port !in DeviceEndpoint.MIN_PORT..DeviceEndpoint.MAX_PORT) {
            session.validationError = resources.getString(R.string.pairing_err_port_invalid)
            return
        }
        val endpoint = DeviceEndpoint.parseOrNull(session.host, port)
        if (endpoint == null) {
            session.validationError = resources.getString(R.string.pairing_err_host_empty)
            return
        }
        session.start(endpoint, nextDiagnosticOpId(), existingDevices.map { it.name }) { onPairAt(endpoint) }
    }

    fun submit() {
        if (mode != PairingMode.MANUAL) {
            val outcome = readyOutcome ?: return
            val existingTarget = if (session.updateExistingOnMatch) matchingExistingDevice else null
            if (existingTarget != null) {
                session.validationError = null
                onSaveProfile(onCreateFromMatch(outcome, session.autoSelect, existingTarget.name, existingTarget))
                return
            }
            val cleanName = session.pairedDeviceName.trim()
            if (cleanName.isEmpty()) {
                session.validationError = resources.getString(R.string.pairing_err_name_empty)
                return
            }
            if (existingDevices.any { it.name.trim() == cleanName }) {
                session.validationError = resources.getString(R.string.pairing_err_name_duplicate)
                return
            }
            session.validationError = null
            onSaveProfile(onCreateFromMatch(outcome, session.autoSelect, cleanName, null))
            return
        }
        validateManualDevice(
            resources = resources,
            existingDevices = existingDevices,
            editingId = null,
            name = session.deviceName,
            host = session.host,
            portText = session.portText,
            secretKey = session.secretKey,
            certPem = session.certPem,
            autoSelect = session.autoSelect,
        ).onSuccess { profile ->
            session.validationError = null
            onSaveProfile(profile)
        }.onFailure { err ->
            session.validationError = err.message
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.add_device_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PairingModeSelector(
                    selected = mode,
                    enabled = !isPairing,
                    onSelect = { next ->
                        focusDirectHost = next == PairingMode.DIRECT && next != mode
                        session.selectMode(next)
                    },
                )

                if (mode != PairingMode.MANUAL) {
                    QuickPairNoticeCard()
                }

                when (mode) {
                    PairingMode.AUTO -> {
                        Button(
                            onClick = ::startDiscovery,
                            enabled = !isPairing,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(painterResource(R.drawable.ic_radar), contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.pairing_start_discovery))
                        }
                    }

                    PairingMode.DIRECT -> {
                        OutlinedTextField(
                            value = session.host,
                            onValueChange = session::changeHost,
                            enabled = !isPairing,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                autoCorrectEnabled = false,
                            ),
                            label = { Text(stringResource(R.string.pairing_field_host)) },
                            placeholder = { Text(stringResource(R.string.pairing_field_host_hint)) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(directHostFocusRequester),
                        )
                        OutlinedTextField(
                            value = session.portText,
                            onValueChange = session::changePort,
                            enabled = !isPairing,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            label = { Text(stringResource(R.string.pairing_field_port)) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(
                            onClick = ::startDirectPair,
                            enabled = !isPairing,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(painterResource(R.drawable.ic_link), contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.pairing_connect_fetch))
                        }
                    }

                    PairingMode.MANUAL -> {
                        Text(
                            text = stringResource(R.string.pairing_manual_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedTextField(
                            value = session.deviceName,
                            onValueChange = { session.deviceName = it; session.validationError = null },
                            singleLine = true,
                            label = { Text(stringResource(R.string.pairing_field_name)) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = session.host,
                            onValueChange = session::changeHost,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                autoCorrectEnabled = false,
                            ),
                            label = { Text(stringResource(R.string.pairing_field_host)) },
                            placeholder = { Text(stringResource(R.string.pairing_field_host_hint)) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = session.portText,
                            onValueChange = session::changePort,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            label = { Text(stringResource(R.string.pairing_field_port)) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = session.secretKey,
                            onValueChange = { session.secretKey = it; session.validationError = null },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Password,
                                autoCorrectEnabled = false,
                            ),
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
                            value = session.certPem,
                            onValueChange = { session.certPem = it; session.validationError = null },
                            minLines = 3,
                            maxLines = 5,
                            label = { Text(stringResource(R.string.pairing_field_cert)) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        AutoSelectSwitchRow(
                            checked = session.autoSelect,
                            enabled = true,
                            onCheckedChange = { session.autoSelect = it },
                        )
                    }
                }

                session.validationError?.let { msg ->
                    StatusBanner(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        text = msg,
                    )
                }

                if (mode != PairingMode.MANUAL) {
                    PairingFeedbackCard(
                        attempt = attempt,
                        onOpenDiagnostics = onOpenDiagnostics,
                    )
                    if (readyOutcome != null) {
                        if (matchingExistingDevice != null) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .toggleable(
                                        value = session.updateExistingOnMatch,
                                        enabled = !isPairing,
                                        role = Role.Switch,
                                        onValueChange = { checked ->
                                            session.updateExistingOnMatch = checked
                                            session.validationError = null
                                        },
                                    )
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(
                                            R.string.pairing_update_existing_title,
                                            matchingExistingDevice.name,
                                        ),
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    Text(
                                        text = stringResource(R.string.pairing_update_existing_subtitle),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = session.updateExistingOnMatch,
                                    enabled = !isPairing,
                                    onCheckedChange = null,
                                )
                            }
                        }
                        if (!session.updateExistingOnMatch || matchingExistingDevice == null) {
                            OutlinedTextField(
                                value = session.pairedDeviceName,
                                onValueChange = {
                                    session.pairedDeviceName = it
                                    session.validationError = null
                                },
                                enabled = !isPairing,
                                singleLine = true,
                                label = { Text(stringResource(R.string.pairing_field_name)) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        AutoSelectSwitchRow(
                            checked = session.autoSelect,
                            enabled = !isPairing,
                            onCheckedChange = { session.autoSelect = it },
                        )
                    }
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
            ) {
                Text(stringResource(R.string.common_cancel))
            }
        },
        confirmButton = {
            Button(
                onClick = ::submit,
                enabled = canSubmit,
            ) {
                val submitRes = if (mode != PairingMode.MANUAL && session.updateExistingOnMatch && matchingExistingDevice != null) {
                    R.string.add_device_update_submit
                } else {
                    R.string.add_device_submit
                }
                Text(stringResource(submitRes))
            }
        },
    )
}

@Composable
private fun PairingModeSelector(
    selected: PairingMode,
    enabled: Boolean,
    onSelect: (PairingMode) -> Unit,
) {
    val modes = listOf(
        PairingMode.AUTO to R.string.pairing_mode_auto,
        PairingMode.DIRECT to R.string.pairing_mode_direct,
        PairingMode.MANUAL to R.string.pairing_mode_manual,
    )
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        modes.forEachIndexed { index, (candidate, labelRes) ->
            SegmentedButton(
                selected = selected == candidate,
                onClick = { if (enabled) onSelect(candidate) },
                shape = SegmentedButtonDefaults.itemShape(index = index, count = modes.size),
                enabled = enabled,
                icon = {},
                label = { Text(stringResource(labelRes), maxLines = 1) },
            )
        }
    }
}

@Composable
private fun QuickPairNoticeCard() {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(R.string.pairing_notice_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Text(
                text = stringResource(R.string.pairing_notice_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
}

@Composable
private fun PairingFeedbackCard(
    attempt: PairingAttempt,
    onOpenDiagnostics: ((String) -> Unit)? = null,
) {
    when (attempt) {
        PairingAttempt.Idle -> Unit

        is PairingAttempt.Running -> {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text(
                        text = attempt.targetAuthority?.let {
                            stringResource(R.string.pairing_connecting_to, it)
                        } ?: stringResource(R.string.pairing_scanning),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }

        is PairingAttempt.Ready -> {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = attempt.outcome.deviceName,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Text(
                        text = attempt.outcome.endpoint.authority,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = stringResource(R.string.pairing_ready_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
        }

        is PairingAttempt.Failed -> {
            val opId = attempt.diagnosticOpId
            StatusBanner(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                text = mapDiscoveryFailureMessage(LocalResources.current, attempt.error),
                actionLabel = if (onOpenDiagnostics != null) {
                    stringResource(R.string.feedback_action_diagnostics)
                } else {
                    null
                },
                onAction = if (onOpenDiagnostics != null) {
                    { onOpenDiagnostics(opId) }
                } else {
                    null
                },
            )
        }
    }
}
