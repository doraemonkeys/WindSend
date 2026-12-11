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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import com.doraemon.windsend.data.DeviceNameResolver
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.protocol.client.MatchOutcome
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private enum class PairingMode {
    AUTO,
    DIRECT,
    MANUAL,
}

private sealed interface PairingAttempt {
    data object Idle : PairingAttempt

    data class Running(val targetAuthority: String?) : PairingAttempt

    data class Ready(val outcome: MatchOutcome) : PairingAttempt

    data class Failed(
        val message: String,
        val diagnosticOpId: String? = null,
    ) : PairingAttempt
}

/**
 * Three-mode device pairing dialog faithful to Flutter WindSend's `AddNewDeviceDialog`:
 * Automatic LAN Quick Pair, Direct IP:Port Quick Pair, and complete Manual configuration.
 */
@Composable
fun AddDeviceDialog(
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
    val scope = rememberCoroutineScope()

    var mode by remember { mutableStateOf(PairingMode.AUTO) }
    var attempt by remember { mutableStateOf<PairingAttempt>(PairingAttempt.Idle) }
    var activeJob by remember { mutableStateOf<Job?>(null) }

    var deviceName by remember { mutableStateOf("") }
    var pairedDeviceName by remember { mutableStateOf("") }
    var updateExistingOnMatch by remember { mutableStateOf(false) }
    var host by remember { mutableStateOf("") }
    var portText by remember { mutableStateOf(DeviceEndpoint.DEFAULT_PORT.toString()) }
    var secretKey by remember { mutableStateOf("") }
    var certPem by remember { mutableStateOf("") }
    var autoSelect by remember { mutableStateOf(true) }
    var obscureSecret by remember { mutableStateOf(true) }
    var validationError by remember { mutableStateOf<String?>(null) }
    val directHostFocusRequester = remember { FocusRequester() }

    DisposableEffect(Unit) {
        onDispose { activeJob?.cancel() }
    }

    LaunchedEffect(mode) {
        if (mode == PairingMode.DIRECT) {
            runCatching { directHostFocusRequester.requestFocus() }
        }
    }

    val isPairing = attempt is PairingAttempt.Running
    val readyOutcome = (attempt as? PairingAttempt.Ready)?.outcome
    val matchingExistingDevice = remember(readyOutcome, existingDevices) {
        val rawName = readyOutcome?.deviceName?.trim() ?: return@remember null
        existingDevices.firstOrNull { it.name.trim() == rawName }
    }
    val canSubmit = !isPairing && (mode == PairingMode.MANUAL || readyOutcome != null)

    fun applyReadyOutcome(outcome: MatchOutcome) {
        val existingNames = existingDevices.map { it.name }
        pairedDeviceName = DeviceNameResolver.nextAvailableName(outcome.deviceName, existingNames)
        updateExistingOnMatch = false
        validationError = null
        attempt = PairingAttempt.Ready(outcome)
    }

    fun startDiscovery() {
        activeJob?.cancel()
        attempt = PairingAttempt.Running(targetAuthority = null)
        val opId = nextDiagnosticOpId()
        activeJob = scope.launch(DiagnosticOperationContext(opId)) {
            try {
                applyReadyOutcome(onDiscover())
            } catch (err: CancellationException) {
                throw err
            } catch (err: Throwable) {
                attempt = PairingAttempt.Failed(
                    message = mapDiscoveryFailureMessage(resources, err),
                    diagnosticOpId = opId,
                )
            }
        }
    }

    fun startDirectPair() {
        val port = portText.trim().toIntOrNull()
        if (host.trim().isEmpty()) {
            validationError = resources.getString(R.string.pairing_err_host_empty)
            return
        }
        if (port == null || port !in DeviceEndpoint.MIN_PORT..DeviceEndpoint.MAX_PORT) {
            validationError = resources.getString(R.string.pairing_err_port_invalid)
            return
        }
        val endpoint = DeviceEndpoint.parseOrNull(host, port)
        if (endpoint == null) {
            validationError = resources.getString(R.string.pairing_err_host_empty)
            return
        }
        validationError = null
        activeJob?.cancel()
        attempt = PairingAttempt.Running(targetAuthority = endpoint.authority)
        val opId = nextDiagnosticOpId()
        activeJob = scope.launch(DiagnosticOperationContext(opId)) {
            try {
                applyReadyOutcome(onPairAt(endpoint))
            } catch (err: CancellationException) {
                throw err
            } catch (err: Throwable) {
                attempt = PairingAttempt.Failed(
                    message = mapDiscoveryFailureMessage(resources, err),
                    diagnosticOpId = opId,
                )
            }
        }
    }

    fun submit() {
        if (mode != PairingMode.MANUAL) {
            val outcome = readyOutcome ?: return
            val existingTarget = if (updateExistingOnMatch) matchingExistingDevice else null
            if (existingTarget != null) {
                validationError = null
                onSaveProfile(onCreateFromMatch(outcome, autoSelect, existingTarget.name, existingTarget))
                return
            }
            val cleanName = pairedDeviceName.trim()
            if (cleanName.isEmpty()) {
                validationError = resources.getString(R.string.pairing_err_name_empty)
                return
            }
            if (existingDevices.any { it.name.trim() == cleanName }) {
                validationError = resources.getString(R.string.pairing_err_name_duplicate)
                return
            }
            validationError = null
            onSaveProfile(onCreateFromMatch(outcome, autoSelect, cleanName, null))
            return
        }
        validateManualDevice(
            resources = resources,
            existingDevices = existingDevices,
            editingId = null,
            name = deviceName,
            host = host,
            portText = portText,
            secretKey = secretKey,
            certPem = certPem,
            autoSelect = autoSelect,
        ).onSuccess { profile ->
            validationError = null
            onSaveProfile(profile)
        }.onFailure { err ->
            validationError = err.message
        }
    }

    AlertDialog(
        onDismissRequest = {
            activeJob?.cancel()
            onDismiss()
        },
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
                        if (next != mode) {
                            mode = next
                            attempt = PairingAttempt.Idle
                            // Match Flutter semantics: auto-discover defaults on only for LAN Auto mode.
                            autoSelect = (next == PairingMode.AUTO)
                            validationError = null
                        }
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
                            value = host,
                            onValueChange = {
                                host = it
                                validationError = null
                                if (attempt !is PairingAttempt.Idle && !isPairing) {
                                    attempt = PairingAttempt.Idle
                                }
                            },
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
                            value = portText,
                            onValueChange = { next ->
                                portText = next.filter(Char::isDigit)
                                validationError = null
                                if (attempt !is PairingAttempt.Idle && !isPairing) {
                                    attempt = PairingAttempt.Idle
                                }
                            },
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
                            value = deviceName,
                            onValueChange = { deviceName = it; validationError = null },
                            singleLine = true,
                            label = { Text(stringResource(R.string.pairing_field_name)) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = host,
                            onValueChange = { host = it; validationError = null },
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
                    }
                }

                validationError?.let { msg ->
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
                                        value = updateExistingOnMatch,
                                        enabled = !isPairing,
                                        role = Role.Switch,
                                        onValueChange = { checked ->
                                            updateExistingOnMatch = checked
                                            validationError = null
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
                                    checked = updateExistingOnMatch,
                                    enabled = !isPairing,
                                    onCheckedChange = null,
                                )
                            }
                        }
                        if (!updateExistingOnMatch || matchingExistingDevice == null) {
                            OutlinedTextField(
                                value = pairedDeviceName,
                                onValueChange = {
                                    pairedDeviceName = it
                                    validationError = null
                                },
                                enabled = !isPairing,
                                singleLine = true,
                                label = { Text(stringResource(R.string.pairing_field_name)) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        AutoSelectSwitchRow(
                            checked = autoSelect,
                            enabled = !isPairing,
                            onCheckedChange = { autoSelect = it },
                        )
                    }
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    activeJob?.cancel()
                    onDismiss()
                },
            ) {
                Text(stringResource(R.string.common_cancel))
            }
        },
        confirmButton = {
            Button(
                onClick = ::submit,
                enabled = canSubmit,
            ) {
                val submitRes = if (mode != PairingMode.MANUAL && updateExistingOnMatch && matchingExistingDevice != null) {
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
                text = attempt.message,
                actionLabel = if (!opId.isNullOrBlank() && onOpenDiagnostics != null) {
                    stringResource(R.string.feedback_action_diagnostics)
                } else {
                    null
                },
                onAction = if (!opId.isNullOrBlank() && onOpenDiagnostics != null) {
                    { onOpenDiagnostics(opId) }
                } else {
                    null
                },
            )
        }
    }
}
