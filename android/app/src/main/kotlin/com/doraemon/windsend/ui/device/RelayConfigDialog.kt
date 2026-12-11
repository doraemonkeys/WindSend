package com.doraemon.windsend.ui.device

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.relay.RelayKdfCache
import com.doraemon.windsend.protocol.relay.RelayPingResult
import com.doraemon.windsend.ui.home.StatusBanner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class RelayTestStatus {
    IDLE,
    TESTING,
    SUCCESS,
    ERROR,
}

@Composable
fun RelayConfigDialog(
    device: DeviceProfile,
    nextDiagnosticOpId: () -> String,
    onTestRelay: suspend (host: String, port: Int, secretKey: String?, cachedKdf: RelayKdfCache?) -> RelayPingResult,
    onSave: (serverAddress: String, secretKey: String?, kdfCache: RelayKdfCache?) -> Unit,
    onOpenDiagnostics: ((String) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val parsedInitial = remember(device.relayServerAddress) {
        DeviceEndpoint.parseAuthorityOrNull(device.relayServerAddress)
    }

    var host by remember(device.id) { mutableStateOf(parsedInitial?.host.orEmpty()) }
    var portText by remember(device.id) { mutableStateOf(parsedInitial?.port?.toString().orEmpty()) }
    var usePassword by remember(device.id) { mutableStateOf(device.relaySecretKey != null) }
    var password by remember(device.id) { mutableStateOf(device.relaySecretKey.orEmpty()) }
    var obscurePassword by remember { mutableStateOf(true) }
    var testStatus by remember { mutableStateOf(RelayTestStatus.IDLE) }
    var testMessage by remember { mutableStateOf<String?>(null) }
    var testFailedOpId by remember { mutableStateOf<String?>(null) }
    val testedKdfCache = remember(device.id) { mutableMapOf<String, RelayKdfCache?>() }

    fun cacheKey(h: String, p: Int, secret: String?): String = "$h|$p|${secret ?: "<none>"}"

    fun resetTestFeedback() {
        if (testStatus != RelayTestStatus.IDLE) {
            testStatus = RelayTestStatus.IDLE
            testMessage = null
            testFailedOpId = null
        }
    }

    fun validateInputs(): Pair<DeviceEndpoint, String?>? {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty()) {
            testStatus = RelayTestStatus.ERROR
            testMessage = resources.getString(R.string.pairing_err_host_empty)
            return null
        }
        val port = portText.trim().toIntOrNull()
        if (port == null || port !in DeviceEndpoint.MIN_PORT..DeviceEndpoint.MAX_PORT) {
            testStatus = RelayTestStatus.ERROR
            testMessage = resources.getString(R.string.pairing_err_port_invalid)
            return null
        }
        val endpoint = DeviceEndpoint.parseOrNull(cleanHost, port)
        if (endpoint == null) {
            testStatus = RelayTestStatus.ERROR
            testMessage = resources.getString(R.string.pairing_err_host_empty)
            return null
        }
        val secret = if (usePassword) password else null
        return endpoint to secret
    }

    val isTesting = testStatus == RelayTestStatus.TESTING

    AlertDialog(
        onDismissRequest = { if (!isTesting) onDismiss() },
        title = { Text(stringResource(R.string.device_settings_relay_dialog_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = host,
                        onValueChange = {
                            host = it
                            resetTestFeedback()
                        },
                        enabled = !isTesting,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            autoCorrectEnabled = false,
                        ),
                        label = { Text(stringResource(R.string.pairing_field_host)) },
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = portText,
                        onValueChange = {
                            portText = it.filter(Char::isDigit)
                            resetTestFeedback()
                        },
                        enabled = !isTesting,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        label = { Text(stringResource(R.string.pairing_field_port)) },
                        modifier = Modifier.width(96.dp),
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !isTesting) {
                            usePassword = !usePassword
                            if (!usePassword) password = ""
                            resetTestFeedback()
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = usePassword,
                        enabled = !isTesting,
                        onCheckedChange = { checked ->
                            usePassword = checked
                            if (!checked) password = ""
                            resetTestFeedback()
                        },
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.device_settings_relay_use_password),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }

                if (usePassword) {
                    OutlinedTextField(
                        value = password,
                        onValueChange = {
                            password = it
                            resetTestFeedback()
                        },
                        enabled = !isTesting,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            autoCorrectEnabled = false,
                        ),
                        label = { Text(stringResource(R.string.device_settings_relay_password_label)) },
                        visualTransformation = if (obscurePassword) {
                            PasswordVisualTransformation()
                        } else {
                            VisualTransformation.None
                        },
                        trailingIcon = {
                            IconButton(onClick = { obscurePassword = !obscurePassword }) {
                                Icon(
                                    painter = painterResource(
                                        if (obscurePassword) R.drawable.ic_visibility else R.drawable.ic_visibility_off,
                                    ),
                                    contentDescription = stringResource(
                                        if (obscurePassword) {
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
                }

                TextButton(
                    enabled = !isTesting,
                    onClick = {
                        val (endpoint, secret) = validateInputs() ?: return@TextButton
                        val key = cacheKey(endpoint.host, endpoint.port, secret)
                        val existingCache = testedKdfCache[key] ?: if (
                            endpoint.authority == device.relayServerAddress &&
                            secret == device.relaySecretKey
                        ) {
                            device.relayKdfCache
                        } else {
                            null
                        }

                        testStatus = RelayTestStatus.TESTING
                        testMessage = resources.getString(R.string.device_settings_relay_testing)
                        testFailedOpId = null
                        val opId = nextDiagnosticOpId()
                        scope.launch(DiagnosticOperationContext(opId)) {
                            try {
                                val result = onTestRelay(endpoint.host, endpoint.port, secret, existingCache)
                                testedKdfCache[key] = result.kdfCache
                                testStatus = RelayTestStatus.SUCCESS
                                testMessage = resources.getString(R.string.device_settings_relay_test_ok)
                            } catch (err: CancellationException) {
                                throw err
                            } catch (err: Throwable) {
                                testStatus = RelayTestStatus.ERROR
                                testFailedOpId = opId
                                testMessage = UserErrorMessageMapper.formatThrowable(resources, err)
                            }
                        }
                    },
                ) {
                    if (isTesting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                    Text(stringResource(R.string.device_settings_relay_test))
                }

                testMessage?.let { msg ->
                    val (bg, fg) = when (testStatus) {
                        RelayTestStatus.ERROR -> {
                            MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
                        }

                        RelayTestStatus.SUCCESS -> {
                            MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
                        }

                        else -> {
                            MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    }
                    val failedOpId = testFailedOpId
                    StatusBanner(
                        containerColor = bg,
                        contentColor = fg,
                        text = msg,
                        actionLabel = if (testStatus == RelayTestStatus.ERROR &&
                            !failedOpId.isNullOrBlank() &&
                            onOpenDiagnostics != null
                        ) {
                            stringResource(R.string.feedback_action_diagnostics)
                        } else {
                            null
                        },
                        onAction = if (testStatus == RelayTestStatus.ERROR &&
                            !failedOpId.isNullOrBlank() &&
                            onOpenDiagnostics != null
                        ) {
                            { onOpenDiagnostics(failedOpId) }
                        } else {
                            null
                        },
                    )
                }
            }
        },
        dismissButton = {
            TextButton(enabled = !isTesting, onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
        confirmButton = {
            Button(
                enabled = !isTesting,
                onClick = {
                    val (endpoint, secret) = validateInputs() ?: return@Button
                    val cached = testedKdfCache[cacheKey(endpoint.host, endpoint.port, secret)]
                    onSave(endpoint.authority, secret, cached)
                },
            ) {
                Text(stringResource(R.string.common_save))
            }
        },
    )
}
