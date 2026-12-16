package com.doraemon.windsend.ui.device

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.crypto.AesGcmCipher
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.relay.RelayKdfCache
import com.doraemon.windsend.protocol.relay.RelayPingResult
import com.doraemon.windsend.protocol.tls.CertificateInspector
import com.doraemon.windsend.shortcut.LauncherShortcuts
import com.doraemon.windsend.shortcut.ShortcutSettingsRow
import com.doraemon.windsend.ui.home.StatusBanner
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth
import com.doraemon.windsend.ui.layout.withoutBottom
import com.doraemon.windsend.ui.settings.SettingsSectionCard
import com.doraemon.windsend.ui.settings.SwitchSettingRow
import com.doraemon.windsend.ui.settings.listItemColorsForEnabled
import kotlinx.coroutines.CancellationException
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
internal fun DeviceSettingsScreen(
    shortcuts: LauncherShortcuts,
    device: DeviceProfile?,
    existingDevices: List<DeviceProfile>,
    nextDiagnosticOpId: () -> String,
    onRecordActionFailure: (deviceId: String, opId: String, err: Throwable) -> Unit,
    onOpenDiagnostics: (String) -> Unit,
    onBack: () -> Unit,
    onUpdateDevice: (deviceId: String, transform: (DeviceProfile) -> DeviceProfile) -> Unit,
    onOpenCertificateDetail: (String) -> Unit,
    onTestRelay: suspend (host: String, port: Int, secretKey: String?, cachedKdf: RelayKdfCache?) -> RelayPingResult,
    onPushRelayConfig: suspend (DeviceProfile) -> Unit,
) {
    val layoutDirection = LocalLayoutDirection.current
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
    var pushFailedOpId by remember(device.id) { mutableStateOf<String?>(null) }

    fun updateDevice(transform: (DeviceProfile) -> DeviceProfile) {
        onUpdateDevice(device.id, transform)
    }

    fun resetPushStatus() {
        pushStatus = PushRelayStatus.IDLE
        pushMessage = null
        pushFailedOpId = null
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
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding.withoutBottom(layoutDirection))
                .verticalScroll(rememberScrollState()),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .centeredMaxContentWidth()
                    .padding(
                        start = 16.dp,
                        top = 16.dp,
                        end = 16.dp,
                        bottom = 16.dp + innerPadding.calculateBottomPadding(),
                    ),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                SectionHeader(stringResource(R.string.device_settings_section_connection))
                SettingsSectionCard {
                    ListItem(
                        modifier = Modifier.clickable { activeFieldDialog = InlineFieldEdit.NAME },
                        colors = listItemColorsForEnabled(true),
                        leadingContent = { Icon(painterResource(R.drawable.ic_computer), contentDescription = null) },
                        headlineContent = { Text(stringResource(R.string.pairing_field_name)) },
                        supportingContent = { DeviceName(device) },
                        trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null) },
                    )
                    HorizontalDivider()
                    ShortcutSettingsRow(shortcuts, device = device)
                    HorizontalDivider()
                    ListItem(
                        modifier = Modifier.clickable { activeFieldDialog = InlineFieldEdit.HOST },
                        colors = listItemColorsForEnabled(true),
                        leadingContent = { Icon(painterResource(R.drawable.ic_link), contentDescription = null) },
                        headlineContent = { Text(stringResource(R.string.pairing_field_host)) },
                        supportingContent = {
                            Text(
                                text = device.ip.ifBlank {
                                    if (device.canUseRelay) {
                                        stringResource(R.string.device_settings_host_empty_relay_only)
                                    } else {
                                        stringResource(R.string.device_settings_relay_not_configured)
                                    }
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null) },
                    )
                    HorizontalDivider()
                    ListItem(
                        modifier = Modifier.clickable { activeFieldDialog = InlineFieldEdit.PORT },
                        colors = listItemColorsForEnabled(true),
                        leadingContent = { Icon(painterResource(R.drawable.ic_tune), contentDescription = null) },
                        headlineContent = { Text(stringResource(R.string.pairing_field_port)) },
                        supportingContent = { Text(device.port.toString()) },
                        trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null) },
                    )
                    HorizontalDivider()
                    ListItem(
                        modifier = Modifier.clickable { activeFieldDialog = InlineFieldEdit.SECRET },
                        colors = listItemColorsForEnabled(true),
                        leadingContent = { Icon(painterResource(R.drawable.ic_key), contentDescription = null) },
                        headlineContent = { Text(stringResource(R.string.pairing_field_secret)) },
                        supportingContent = { Text(maskSecretKey(device.secretKeyHex)) },
                        trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null) },
                    )
                    HorizontalDivider()
                    ListItem(
                        modifier = Modifier.clickable { onOpenCertificateDetail(device.id) },
                        colors = listItemColorsForEnabled(true),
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
                    SwitchSettingRow(
                        leadingContent = { Icon(painterResource(R.drawable.ic_radar), contentDescription = null) },
                        headlineContent = { Text(stringResource(R.string.pairing_auto_select_ip)) },
                        checked = device.autoSelect,
                        enabled = !device.isRelayOnly,
                        onCheckedChange = { checked -> updateDevice { it.copy(autoSelect = checked) } },
                    )
                }

                SectionHeader(stringResource(R.string.device_settings_section_relay))
                SettingsSectionCard {
                    val canDisableRelay = device.hasDirectEndpoint
                    val relaySwitchEnabled = canDisableRelay || !device.enableRelay
                    SwitchSettingRow(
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
                        supportingContent = {
                            Text(
                                stringResource(
                                    if (!canDisableRelay && device.enableRelay) {
                                        R.string.device_settings_relay_disable_needs_host
                                    } else {
                                        R.string.device_settings_relay_enable_subtitle
                                    },
                                ),
                            )
                        },
                        checked = device.enableRelay,
                        enabled = relaySwitchEnabled,
                        onCheckedChange = { enabled ->
                            if (!canToggleRelayEnabled(device, enabled) || enabled == device.enableRelay) {
                                return@SwitchSettingRow
                            }
                            resetPushStatus()
                            updateDevice { current -> applyRelayEnabledToggle(current, enabled) }
                        },
                    )
                    HorizontalDivider()
                    SwitchSettingRow(
                        leadingContent = { Icon(painterResource(R.drawable.ic_cloud), contentDescription = null) },
                        headlineContent = { Text(stringResource(R.string.device_settings_relay_force)) },
                        supportingContent = { Text(stringResource(R.string.device_settings_relay_force_subtitle)) },
                        checked = device.onlyUseRelay,
                        enabled = device.enableRelay,
                        onCheckedChange = { forced -> updateDevice { it.copy(onlyUseRelay = forced) } },
                    )
                    HorizontalDivider()
                    ListItem(
                        modifier = Modifier.clickable(enabled = device.enableRelay) { showRelayConfigDialog = true },
                        colors = listItemColorsForEnabled(device.enableRelay),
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
                    val canPushRelay = pushStatus != PushRelayStatus.PUSHING &&
                        (!device.enableRelay || device.relayEndpointOrNull != null)
                    ListItem(
                        modifier = Modifier.clickable(enabled = canPushRelay) {
                            pushStatus = PushRelayStatus.PUSHING
                            pushMessage = null
                            pushFailedOpId = null
                            val opId = nextDiagnosticOpId()
                            scope.launch(DiagnosticOperationContext(opId)) {
                                try {
                                    onPushRelayConfig(device)
                                    pushStatus = PushRelayStatus.SUCCESS
                                    pushMessage = resources.getString(
                                        R.string.device_settings_relay_push_success,
                                    )
                                } catch (err: CancellationException) {
                                    throw err
                                } catch (err: Throwable) {
                                    if (err !is ProtocolException) {
                                        onRecordActionFailure(device.id, opId, err)
                                    }
                                    pushStatus = PushRelayStatus.FAILED
                                    pushFailedOpId = opId
                                    pushMessage = UserErrorMessageMapper.formatThrowable(resources, err)
                                }
                            }
                        },
                        colors = listItemColorsForEnabled(canPushRelay),
                        leadingContent = { Icon(painterResource(R.drawable.ic_send), contentDescription = null) },
                        headlineContent = { Text(stringResource(R.string.device_settings_relay_push)) },
                        supportingContent = {
                            val supportingColor = when {
                                !canPushRelay && pushStatus == PushRelayStatus.IDLE ->
                                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)

                                pushStatus == PushRelayStatus.FAILED -> MaterialTheme.colorScheme.error
                                pushStatus == PushRelayStatus.SUCCESS -> MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            }
                            Column {
                                Text(
                                    text = pushMessage ?: stringResource(R.string.device_settings_relay_push_subtitle),
                                    color = supportingColor,
                                )
                                val failedOpId = pushFailedOpId
                                if (pushStatus == PushRelayStatus.FAILED && !failedOpId.isNullOrBlank()) {
                                    TextButton(
                                        onClick = { onOpenDiagnostics(failedOpId) },
                                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp),
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_bug_report),
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(stringResource(R.string.feedback_action_diagnostics))
                                    }
                                }
                            }
                        },
                        trailingContent = {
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
                        },
                    )
                }

                SectionHeader(stringResource(R.string.device_settings_section_transfer))
                SettingsSectionCard {
                    ThreadSliderRow(
                        labelRes = R.string.device_settings_upload_threads,
                        value = device.uploadThreads,
                        onValueChangeFinished = { threads -> updateDevice { it.copy(uploadThreads = threads) } },
                    )
                    HorizontalDivider()
                    ThreadSliderRow(
                        labelRes = R.string.device_settings_download_threads,
                        value = device.downloadThreads,
                        onValueChangeFinished = { threads -> updateDevice { it.copy(downloadThreads = threads) } },
                    )
                }

                SectionHeader(stringResource(R.string.device_settings_section_actions))
                SettingsSectionCard {
                    SwitchSettingRow(
                        leadingContent = { Icon(painterResource(R.drawable.ic_content_copy), contentDescription = null) },
                        headlineContent = { Text(stringResource(R.string.device_action_copy)) },
                        checked = device.actionCopy,
                        onCheckedChange = { enabled -> updateDevice { it.copy(actionCopy = enabled) } },
                    )
                    HorizontalDivider()
                    SwitchSettingRow(
                        leadingContent = { Icon(painterResource(R.drawable.ic_content_paste), contentDescription = null) },
                        headlineContent = { Text(stringResource(R.string.device_action_push)) },
                        checked = device.actionPasteText,
                        onCheckedChange = { enabled -> updateDevice { it.copy(actionPasteText = enabled) } },
                    )
                    HorizontalDivider()
                    SwitchSettingRow(
                        leadingContent = { Icon(painterResource(R.drawable.ic_file_present), contentDescription = null) },
                        headlineContent = { Text(stringResource(R.string.device_action_transfer_file)) },
                        checked = device.actionPasteFile,
                        onCheckedChange = { enabled -> updateDevice { it.copy(actionPasteFile = enabled) } },
                    )
                }
            }
        }
    }

    activeFieldDialog?.let { field ->
        EditSingleFieldDialog(
            field = field,
            device = device,
            existingDevices = existingDevices,
            onSave = { transform ->
                activeFieldDialog = null
                updateDevice(transform)
            },
            onDismiss = { activeFieldDialog = null },
        )
    }

    if (showRelayConfigDialog) {
        RelayConfigDialog(
            device = device,
            nextDiagnosticOpId = nextDiagnosticOpId,
            onTestRelay = onTestRelay,
            onSave = { address, secret, cache ->
                showRelayConfigDialog = false
                resetPushStatus()
                updateDevice { current ->
                    current.withRelayServer(serverAddress = address, secretKey = secret, kdfCache = cache)
                }
            },
            onOpenDiagnostics = { opId ->
                showRelayConfigDialog = false
                onOpenDiagnostics(opId)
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
    onSave: ((DeviceProfile) -> DeviceProfile) -> Unit,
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
                    keyboardOptions = when (field) {
                        InlineFieldEdit.PORT -> KeyboardOptions(
                            keyboardType = KeyboardType.Number,
                            autoCorrectEnabled = false,
                        )

                        InlineFieldEdit.HOST -> KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            autoCorrectEnabled = false,
                        )

                        InlineFieldEdit.SECRET -> KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            autoCorrectEnabled = false,
                        )

                        InlineFieldEdit.NAME -> KeyboardOptions.Default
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
                                onSave { it.copy(name = trimmed) }
                            }
                        }

                        InlineFieldEdit.HOST -> {
                            if (trimmed.isEmpty()) {
                                if (device.canUseRelay) {
                                    onSave { it.copy(ip = "") }
                                } else {
                                    errorMsg = resources.getString(R.string.pairing_err_host_empty)
                                }
                            } else {
                                val normalized = DeviceEndpoint.parseOrNull(trimmed, device.port)
                                if (normalized == null) {
                                    errorMsg = resources.getString(R.string.pairing_err_host_empty)
                                } else {
                                    onSave { it.copy(ip = normalized.host) }
                                }
                            }
                        }

                        InlineFieldEdit.PORT -> {
                            val parsed = trimmed.toIntOrNull()
                            if (parsed == null || parsed !in DeviceEndpoint.MIN_PORT..DeviceEndpoint.MAX_PORT) {
                                errorMsg = resources.getString(R.string.pairing_err_port_invalid)
                            } else {
                                onSave { it.copy(port = parsed) }
                            }
                        }

                        InlineFieldEdit.SECRET -> {
                            if (runCatching { AesGcmCipher.fromHex(trimmed) }.isFailure) {
                                errorMsg = resources.getString(R.string.pairing_err_secret_invalid)
                            } else {
                                onSave { it.copy(secretKeyHex = trimmed) }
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

/**
 * Prevents creating a zombie device with neither a direct LAN endpoint nor relay enabled.
 */
internal fun canToggleRelayEnabled(device: DeviceProfile, targetEnabled: Boolean): Boolean {
    return targetEnabled || device.hasDirectEndpoint
}

internal fun applyRelayEnabledToggle(device: DeviceProfile, targetEnabled: Boolean): DeviceProfile {
    if (!canToggleRelayEnabled(device, targetEnabled)) return device
    return device.copy(
        enableRelay = targetEnabled,
        onlyUseRelay = if (targetEnabled) device.onlyUseRelay else false,
    )
}
