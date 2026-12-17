package com.doraemon.windsend.ui.backup

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.RetainedEffect
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.backup.BackupService
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.runtime.AppUiSettings
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth
import com.doraemon.windsend.ui.settings.SettingsSectionCard
import com.doraemon.windsend.ui.settings.SwitchSettingRow
import com.doraemon.windsend.ui.settings.listItemColorsForEnabled
import com.doraemon.windsend.ui.theme.scaffoldTopBarColors
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BackupScreen(
    service: BackupService,
    diagnostics: DiagnosticRecorder,
    devices: List<DeviceProfile>,
    settings: AppUiSettings,
    onBack: () -> Unit,
) {
    val session = retain { BackupSession(service, diagnostics) }
    RetainedEffect(session) { onRetire { session.close() } }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json"), session::save)
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), session::open)
    val step = session.step
    val progress = session.progress
    val busy = progress != null || step is BackupStep.Save
    val back = {
        if (!busy) {
            if (step is BackupStep.Unlock || step is BackupStep.Review) session.reset() else onBack()
        }
    }
    BackHandler(enabled = busy || step is BackupStep.Unlock || step is BackupStep.Review, onBack = back)

    LaunchedEffect(step) {
        // Reattaching to an open system picker after rotation must not create a second document.
        if (step is BackupStep.Save && !step.launched) {
            step.launched = true
            val date = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
            try {
                save.launch("WindSend-$date.json")
            } catch (failure: Exception) {
                session.pickerFailed(failure)
            }
        }
    }

    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = {
            TopAppBar(
                colors = scaffoldTopBarColors(),
                title = { Text(stringResource(if (step is BackupStep.Review) R.string.backup_review else R.string.backup_title)) },
                navigationIcon = {
                    IconButton(enabled = !busy, onClick = back) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.common_back))
                    }
                },
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            if (busy) {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    CircularProgressIndicator()
                    Text(stringResource(progress ?: R.string.backup_destination))
                }
            } else if (step is BackupStep.Review) {
                RestorePreview(step, devices, settings, session::confirm)
            } else {
                LazyColumn(
                    modifier = Modifier.centeredMaxContentWidth(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    if (step is BackupStep.Unlock) {
                        item { UnlockForm(session::unlock) }
                    } else {
                        if (step == BackupStep.Exported || step is BackupStep.Restored) {
                            item { SuccessMessage(step) }
                        }
                        item {
                            SettingsSectionCard {
                                ListItem(
                                    modifier = Modifier.clickable {
                                        try {
                                            open.launch(arrayOf("*/*"))
                                        } catch (failure: Exception) {
                                            session.pickerFailed(failure)
                                        }
                                    },
                                    colors = listItemColorsForEnabled(true),
                                    headlineContent = { Text(stringResource(R.string.backup_open)) },
                                    supportingContent = { Text(stringResource(R.string.backup_open_hint)) },
                                    leadingContent = { Icon(painterResource(R.drawable.ic_download), null) },
                                    trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), null) },
                                )
                            }
                        }
                        item { ExportForm(devices.size, session::prepare) }
                    }
                }
            }
        }
    }
    session.error?.let { message ->
        AlertDialog(
            onDismissRequest = session::dismissError,
            text = { Text(stringResource(message)) },
            confirmButton = {
                TextButton(onClick = session::dismissError) { Text(stringResource(R.string.common_close)) }
            },
        )
    }
}

@Composable
private fun SuccessMessage(step: BackupStep) {
    val message = if (step is BackupStep.Restored) {
        val summary = stringResource(R.string.backup_counts, step.added, step.updated, step.skipped)
        listOfNotNull(
            stringResource(R.string.backup_restored),
            summary.takeIf { step.added + step.updated + step.skipped > 0 },
            stringResource(R.string.backup_settings_restored).takeIf { step.settings },
            stringResource(R.string.backup_refresh_error).takeIf { step.refreshFailed },
        ).joinToString("\n")
    } else {
        stringResource(R.string.backup_saved)
    }
    Text(message, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun ExportForm(count: Int, onCreate: (Boolean, Boolean, CharArray?) -> Unit) {
    var devices by remember(count) { mutableStateOf(count > 0) }
    var settings by remember { mutableStateOf(true) }
    var encrypt by remember { mutableStateOf(true) }
    var password by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.backup_create), style = MaterialTheme.typography.titleMedium)
        SettingsSectionCard {
            SwitchSettingRow(
                headlineContent = { Text(stringResource(R.string.backup_devices, count)) },
                supportingContent = { Text(stringResource(R.string.backup_devices_hint)) },
                checked = devices,
                enabled = count > 0,
                onCheckedChange = { devices = it },
            )
            HorizontalDivider()
            SwitchSettingRow(
                headlineContent = { Text(stringResource(R.string.backup_settings)) },
                supportingContent = { Text(stringResource(R.string.backup_settings_hint)) },
                checked = settings,
                onCheckedChange = { settings = it },
            )
            HorizontalDivider()
            SwitchSettingRow(
                headlineContent = { Text(stringResource(R.string.backup_encryption)) },
                leadingContent = { Icon(painterResource(R.drawable.ic_key), null) },
                checked = encrypt,
                onCheckedChange = {
                    encrypt = it
                    password = ""
                    confirmation = ""
                },
            )
        }
        if (encrypt) {
            PasswordField(R.string.backup_password, password) { password = it }
            PasswordField(R.string.backup_confirm_password, confirmation) { confirmation = it }
            val mismatch = confirmation.isNotEmpty() && password != confirmation
            Text(
                stringResource(if (mismatch) R.string.backup_mismatch else R.string.backup_password_hint),
                color = if (mismatch) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        } else {
            Text(stringResource(R.string.backup_plain_warning), color = MaterialTheme.colorScheme.error)
        }
        Button(
            modifier = Modifier.fillMaxWidth(),
            enabled = (devices || settings) && (!encrypt || password.isNotBlank() && password == confirmation),
            onClick = { onCreate(devices, settings, if (encrypt) password.toCharArray() else null) },
        ) {
            Text(stringResource(R.string.backup_destination))
        }
    }
}

@Composable
private fun UnlockForm(onUnlock: (CharArray) -> Unit) {
    var password by remember { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(stringResource(R.string.backup_locked), style = MaterialTheme.typography.titleMedium)
        PasswordField(R.string.backup_password, password) { password = it }
        Button(
            modifier = Modifier.fillMaxWidth(),
            enabled = password.isNotBlank(),
            onClick = { onUnlock(password.toCharArray()) },
        ) {
            Text(stringResource(R.string.backup_unlock))
        }
    }
}

@Composable
private fun PasswordField(label: Int, value: String, onChange: (String) -> Unit) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(label)) },
        singleLine = true,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = {
            IconButton(onClick = { visible = !visible }) {
                Icon(
                    painterResource(if (visible) R.drawable.ic_visibility_off else R.drawable.ic_visibility),
                    stringResource(if (visible) R.string.backup_hide_password else R.string.backup_show_password),
                )
            }
        },
    )
}
