package com.doraemon.windsend.ui.device

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.crypto.AesGcmCipher
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.relay.RelayKdfCache
import com.doraemon.windsend.protocol.relay.RelayPingResult
import com.doraemon.windsend.protocol.tls.CertificateInspector
import com.doraemon.windsend.ui.home.StatusBanner
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private enum class PushRelayStatus {
    IDLE,
    PUSHING,
    SUCCESS,
    FAILED,
}

private enum class InlineFieldEdit {
    NAME,
    HOST,
    PORT,
    SECRET,
}

/**
 * Full-screen Material 3 device configuration screen matching and extending Flutter's
 * `DeviceSettingPage` (connection identity, certificate inspector link, cross-network Relay
 * settings + live test + push to desktop, upload/download thread sliders, and Home card toggles).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeviceSettingsScreen(
    device: DeviceProfile?,
    existingDevices: List<DeviceProfile>,
    onBack: () -> Unit,
    onSaveDevice: suspend (DeviceProfile) -> Unit,
    onOpenCertificateDetail: (String) -> Unit,
    onTestRelay: suspend (host: String, port: Int, secretKey: String?, cachedKdf: RelayKdfCache?) -> RelayPingResult,
    onPushRelayConfig: suspend (DeviceProfile) -> Unit,
) {
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()

    if (device == null) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(R.string.device_settings_title)) },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(
                                Icons.AutoMirrored.Outlined.ArrowBack,
                                contentDescription = stringResource(R.string.common_back),
                            )
                        }
                    },
                )
            },
        ) { innerPadding ->
            Column(modifier = Modifier.fillMaxSize().padding(innerPadding).padding(24.dp)) {
                Text(stringResource(R.string.device_settings_missing))
            }
        }
        return
    }

    var activeFieldDialog by remember { mutableStateOf<InlineFieldEdit?>(null) }
    var showRelayConfigDialog by remember { mutableStateOf(false) }
    var showRelayInfoDialog by remember { mutableStateOf(false) }
    var pushStatus by remember(device.id) { mutableStateOf(PushRelayStatus.IDLE) }
    var pushMessage by remember(device.id) { mutableStateOf<String?>(null) }

    fun persist(updated: DeviceProfile) {
        scope.launch { onSaveDevice(updated) }
    }

    val certSubtitle = remember(device.trustedCertificatePem) {
        runCatching {
            val summary = CertificateInspector.inspect(device.trustedCertificatePem)
            summary.commonName?.takeIf { it.isNotBlank() } ?: summary.subjectDn
        }.getOrNull()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.device_settings_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = stringResource(R.string.common_back),
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SectionHeader(stringResource(R.string.device_settings_section_connection))
            Card(modifier = Modifier.fillMaxWidth()) {
                ListItem(
                    modifier = Modifier.clickable { activeFieldDialog = InlineFieldEdit.NAME },
                    leadingContent = { Icon(painterResource(R.drawable.ic_computer), contentDescription = null) },
                    headlineContent = { Text(stringResource(R.string.pairing_field_name)) },
                    supportingContent = { Text(device.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null) },
                )
                HorizontalDivider()
                ListItem(
                    modifier = Modifier.clickable { activeFieldDialog = InlineFieldEdit.HOST },
                    leadingContent = { Icon(painterResource(R.drawable.ic_link), contentDescription = null) },
                    headlineContent = { Text(stringResource(R.string.pairing_field_host)) },
                    supportingContent = {
                        Text(
                            text = device.ip.ifBlank { stringResource(R.string.device_settings_host_empty_relay_only) },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null) },
                )
                HorizontalDivider()
                ListItem(
                    modifier = Modifier.clickable { activeFieldDialog = InlineFieldEdit.PORT },
                    leadingContent = { Icon(painterResource(R.drawable.ic_tune), contentDescription = null) },
                    headlineContent = { Text(stringResource(R.string.pairing_field_port)) },
                    supportingContent = { Text(device.port.toString()) },
                    trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null) },
                )
                HorizontalDivider()
                ListItem(
                    modifier = Modifier.clickable { activeFieldDialog = InlineFieldEdit.SECRET },
                    leadingContent = { Icon(painterResource(R.drawable.ic_key), contentDescription = null) },
                    headlineContent = { Text(stringResource(R.string.pairing_field_secret)) },
                    supportingContent = { Text(maskSecretKey(device.secretKeyHex)) },
                    trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null) },
                )
                HorizontalDivider()
                ListItem(
                    modifier = Modifier.clickable { onOpenCertificateDetail(device.id) },
                    leadingContent = { Icon(painterResource(R.drawable.ic_security), contentDescription = null) },
                    headlineContent = { Text(stringResource(R.string.cert_detail_title)) },
                    supportingContent = {
                        Text(
                            text = certSubtitle ?: stringResource(R.string.device_settings_cert_not_set),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null) },
                )
                HorizontalDivider()
                ListItem(
                    leadingContent = { Icon(painterResource(R.drawable.ic_radar), contentDescription = null) },
                    headlineContent = { Text(stringResource(R.string.pairing_auto_select_ip)) },
                    trailingContent = {
                        Switch(
                            checked = device.autoSelect,
                            enabled = !device.isRelayOnly,
                            onCheckedChange = { checked -> persist(device.copy(autoSelect = checked)) },
                        )
                    },
                )
            }

            SectionHeader(stringResource(R.string.device_settings_section_relay))
            Card(modifier = Modifier.fillMaxWidth()) {
                ListItem(
                    leadingContent = { Icon(painterResource(R.drawable.ic_cloud), contentDescription = null) },
                    headlineContent = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = stringResource(R.string.device_settings_relay_enable),
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            IconButton(
                                onClick = { showRelayInfoDialog = true },
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Info,
                                    contentDescription = stringResource(R.string.device_settings_relay_info_title),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    },
                    supportingContent = { Text(stringResource(R.string.device_settings_relay_enable_subtitle)) },
                    trailingContent = {
                        Switch(
                            checked = device.enableRelay,
                            onCheckedChange = { enabled ->
                                persist(
                                    device.copy(
                                        enableRelay = enabled,
                                        onlyUseRelay = if (enabled) device.onlyUseRelay else false,
                                    ),
                                )
                            },
                        )
                    },
                )
                HorizontalDivider()
                ListItem(
                    leadingContent = { Icon(painterResource(R.drawable.ic_cloud), contentDescription = null) },
                    headlineContent = { Text(stringResource(R.string.device_settings_relay_force)) },
                    supportingContent = { Text(stringResource(R.string.device_settings_relay_force_subtitle)) },
                    trailingContent = {
                        Switch(
                            checked = device.onlyUseRelay,
                            enabled = device.enableRelay,
                            onCheckedChange = { forced -> persist(device.copy(onlyUseRelay = forced)) },
                        )
                    },
                )
                HorizontalDivider()
                ListItem(
                    modifier = Modifier.clickable(enabled = device.enableRelay) { showRelayConfigDialog = true },
                    leadingContent = { Icon(painterResource(R.drawable.ic_link), contentDescription = null) },
                    headlineContent = { Text(stringResource(R.string.device_settings_relay_server)) },
                    supportingContent = {
                        Text(
                            text = device.relayServerAddress.ifBlank {
                                stringResource(R.string.device_settings_relay_not_configured)
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null) },
                )
                HorizontalDivider()
                ListItem(
                    leadingContent = { Icon(painterResource(R.drawable.ic_send), contentDescription = null) },
                    headlineContent = { Text(stringResource(R.string.device_settings_relay_push)) },
                    supportingContent = {
                        Text(
                            text = pushMessage ?: stringResource(R.string.device_settings_relay_push_subtitle),
                            color = when (pushStatus) {
                                PushRelayStatus.FAILED -> MaterialTheme.colorScheme.error
                                PushRelayStatus.SUCCESS -> MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    },
                    trailingContent = {
                        IconButton(
                            enabled = pushStatus != PushRelayStatus.PUSHING &&
                                (!device.enableRelay || device.relayEndpointOrNull != null),
                            onClick = {
                                pushStatus = PushRelayStatus.PUSHING
                                pushMessage = null
                                scope.launch {
                                    runCatching { onPushRelayConfig(device) }
                                        .onSuccess {
                                            pushStatus = PushRelayStatus.SUCCESS
                                            pushMessage = resources.getString(
                                                R.string.device_settings_relay_push_success,
                                            )
                                        }
                                        .onFailure { err ->
                                            pushStatus = PushRelayStatus.FAILED
                                            pushMessage = UserErrorMessageMapper.formatThrowable(resources, err)
                                        }
                                }
                            },
                        ) {
                            when (pushStatus) {
                                PushRelayStatus.PUSHING -> CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                )

                                PushRelayStatus.SUCCESS -> Icon(
                                    imageVector = Icons.Outlined.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                )

                                PushRelayStatus.FAILED -> Icon(
                                    imageVector = Icons.Outlined.Warning,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                )

                                PushRelayStatus.IDLE -> Icon(
                                    painter = painterResource(R.drawable.ic_send),
                                    contentDescription = stringResource(R.string.device_settings_relay_push),
                                )
                            }
                        }
                    },
                )
            }

            SectionHeader(stringResource(R.string.device_settings_section_transfer))
            Card(modifier = Modifier.fillMaxWidth()) {
                ThreadSliderRow(
                    labelRes = R.string.device_settings_upload_threads,
                    value = device.uploadThreads,
                    onValueChangeFinished = { threads -> persist(device.copy(uploadThreads = threads)) },
                )
                HorizontalDivider()
                ThreadSliderRow(
                    labelRes = R.string.device_settings_download_threads,
                    value = device.downloadThreads,
                    onValueChangeFinished = { threads -> persist(device.copy(downloadThreads = threads)) },
                )
            }

            SectionHeader(stringResource(R.string.device_settings_section_actions))
            Card(modifier = Modifier.fillMaxWidth()) {
                ListItem(
                    leadingContent = { Icon(painterResource(R.drawable.ic_content_copy), contentDescription = null) },
                    headlineContent = { Text(stringResource(R.string.device_action_copy)) },
                    trailingContent = {
                        Switch(
                            checked = device.actionCopy,
                            onCheckedChange = { enabled -> persist(device.copy(actionCopy = enabled)) },
                        )
                    },
                )
                HorizontalDivider()
                ListItem(
                    leadingContent = { Icon(painterResource(R.drawable.ic_content_paste), contentDescription = null) },
                    headlineContent = { Text(stringResource(R.string.device_action_push)) },
                    trailingContent = {
                        Switch(
                            checked = device.actionPasteText,
                            onCheckedChange = { enabled -> persist(device.copy(actionPasteText = enabled)) },
                        )
                    },
                )
                HorizontalDivider()
                ListItem(
                    leadingContent = { Icon(painterResource(R.drawable.ic_file_present), contentDescription = null) },
                    headlineContent = { Text(stringResource(R.string.device_action_transfer_file)) },
                    trailingContent = {
                        Switch(
                            checked = device.actionPasteFile,
                            onCheckedChange = { enabled -> persist(device.copy(actionPasteFile = enabled)) },
                        )
                    },
                )
            }
        }
    }

    activeFieldDialog?.let { field ->
        EditSingleFieldDialog(
            field = field,
            device = device,
            existingDevices = existingDevices,
            onSave = { updated ->
                activeFieldDialog = null
                persist(updated)
            },
            onDismiss = { activeFieldDialog = null },
        )
    }

    if (showRelayConfigDialog) {
        RelayConfigDialog(
            device = device,
            onTestRelay = onTestRelay,
            onSave = { address, secret, cache ->
                showRelayConfigDialog = false
                pushStatus = PushRelayStatus.IDLE
                pushMessage = null
                persist(device.withRelayServer(serverAddress = address, secretKey = secret, kdfCache = cache))
            },
            onDismiss = { showRelayConfigDialog = false },
        )
    }

    if (showRelayInfoDialog) {
        AlertDialog(
            onDismissRequest = { showRelayInfoDialog = false },
            title = { Text(stringResource(R.string.device_settings_relay_info_title)) },
            text = { Text(stringResource(R.string.device_settings_relay_info_body)) },
            confirmButton = {
                TextButton(onClick = { showRelayInfoDialog = false }) {
                    Text(stringResource(R.string.common_close))
                }
            },
        )
    }
}

@Composable
private fun ThreadSliderRow(
    @StringRes labelRes: Int,
    value: Int,
    onValueChangeFinished: (Int) -> Unit,
) {
    var sliderValue by remember(value) { mutableFloatStateOf(value.toFloat()) }
    val displayThreads = sliderValue.roundToInt().coerceIn(
        DeviceProfile.MIN_TRANSFER_THREADS,
        DeviceProfile.MAX_TRANSFER_THREADS,
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Text(
            text = stringResource(labelRes, displayThreads),
            style = MaterialTheme.typography.bodyLarge,
        )
        Slider(
            value = sliderValue,
            onValueChange = { sliderValue = it },
            onValueChangeFinished = {
                if (displayThreads != value) {
                    onValueChangeFinished(displayThreads)
                }
            },
            valueRange = DeviceProfile.MIN_TRANSFER_THREADS.toFloat()..DeviceProfile.MAX_TRANSFER_THREADS.toFloat(),
            steps = DeviceProfile.MAX_TRANSFER_THREADS - DeviceProfile.MIN_TRANSFER_THREADS - 1,
        )
    }
}

@Composable
private fun EditSingleFieldDialog(
    field: InlineFieldEdit,
    device: DeviceProfile,
    existingDevices: List<DeviceProfile>,
    onSave: (DeviceProfile) -> Unit,
    onDismiss: () -> Unit,
) {
    val resources = LocalResources.current
    var draft by remember(field, device.id) {
        mutableStateOf(
            when (field) {
                InlineFieldEdit.NAME -> device.name
                InlineFieldEdit.HOST -> device.ip
                InlineFieldEdit.PORT -> device.port.toString()
                InlineFieldEdit.SECRET -> device.secretKeyHex
            },
        )
    }
    var obscureSecret by remember { mutableStateOf(true) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    val titleRes = when (field) {
        InlineFieldEdit.NAME -> R.string.pairing_field_name
        InlineFieldEdit.HOST -> R.string.pairing_field_host
        InlineFieldEdit.PORT -> R.string.pairing_field_port
        InlineFieldEdit.SECRET -> R.string.pairing_field_secret
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(titleRes)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (field == InlineFieldEdit.HOST && device.canUseRelay) {
                    Text(
                        text = stringResource(R.string.device_settings_host_optional_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedTextField(
                    value = draft,
                    onValueChange = { next ->
                        draft = if (field == InlineFieldEdit.PORT) next.filter(Char::isDigit) else next
                        errorMsg = null
                    },
                    singleLine = true,
                    keyboardOptions = if (field == InlineFieldEdit.PORT) {
                        KeyboardOptions(keyboardType = KeyboardType.Number)
                    } else {
                        KeyboardOptions.Default
                    },
                    visualTransformation = if (field == InlineFieldEdit.SECRET && obscureSecret) {
                        PasswordVisualTransformation()
                    } else {
                        VisualTransformation.None
                    },
                    trailingIcon = if (field == InlineFieldEdit.SECRET) {
                        {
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
                        }
                    } else {
                        null
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                errorMsg?.let { msg ->
                    StatusBanner(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        text = msg,
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
        confirmButton = {
            Button(
                onClick = {
                    val trimmed = draft.trim()
                    when (field) {
                        InlineFieldEdit.NAME -> {
                            if (trimmed.isEmpty()) {
                                errorMsg = resources.getString(R.string.pairing_err_name_empty)
                            } else if (existingDevices.any { it.id != device.id && it.name == trimmed }) {
                                errorMsg = resources.getString(R.string.pairing_err_name_duplicate)
                            } else {
                                onSave(device.copy(name = trimmed))
                            }
                        }

                        InlineFieldEdit.HOST -> {
                            if (trimmed.isEmpty()) {
                                if (device.canUseRelay) {
                                    onSave(device.copy(ip = ""))
                                } else {
                                    errorMsg = resources.getString(R.string.pairing_err_host_empty)
                                }
                            } else {
                                val normalized = DeviceEndpoint.parseOrNull(trimmed, device.port)
                                if (normalized == null) {
                                    errorMsg = resources.getString(R.string.pairing_err_host_empty)
                                } else {
                                    onSave(device.copy(ip = normalized.host))
                                }
                            }
                        }

                        InlineFieldEdit.PORT -> {
                            val parsed = trimmed.toIntOrNull()
                            if (parsed == null || parsed !in DeviceEndpoint.MIN_PORT..DeviceEndpoint.MAX_PORT) {
                                errorMsg = resources.getString(R.string.pairing_err_port_invalid)
                            } else {
                                onSave(device.copy(port = parsed))
                            }
                        }

                        InlineFieldEdit.SECRET -> {
                            if (runCatching { AesGcmCipher.fromHex(trimmed) }.isFailure) {
                                errorMsg = resources.getString(R.string.pairing_err_secret_invalid)
                            } else {
                                onSave(device.copy(secretKeyHex = trimmed))
                            }
                        }
                    }
                },
            ) {
                Text(stringResource(R.string.common_save))
            }
        },
    )
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 4.dp),
    )
}

private fun maskSecretKey(hex: String): String {
    if (hex.length <= 8) return "••••"
    return "${hex.take(4)}••••••••${hex.takeLast(4)}"
}
