package com.doraemon.windsend.ui.settings

import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.doraemon.windsend.R
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.feedback.hasNotificationPermission
import com.doraemon.windsend.io.DownloadStorageStore
import com.doraemon.windsend.platform.AppLanguage
import com.doraemon.windsend.platform.FilePickerAppDiscovery
import com.doraemon.windsend.platform.FilePickerLaunchCoordinator
import com.doraemon.windsend.platform.FilePickerPreference
import com.doraemon.windsend.platform.GuardedPickerAttemptOutcome
import com.doraemon.windsend.platform.VpnRouting
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.runtime.AppUiSettings
import com.doraemon.windsend.runtime.PullSyncTarget
import com.doraemon.windsend.runtime.StartupMetrics
import com.doraemon.windsend.shortcut.LauncherShortcuts
import com.doraemon.windsend.shortcut.ShortcutSettingsRow
import com.doraemon.windsend.ui.feedback.ActionFeedback
import com.doraemon.windsend.ui.history.formatRetentionCount
import com.doraemon.windsend.ui.history.formatRetentionDays
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth
import com.doraemon.windsend.ui.layout.withoutBottom
import com.doraemon.windsend.ui.theme.ThemePreference
import com.doraemon.windsend.ui.theme.scaffoldTopBarColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsScreen(
    shortcuts: LauncherShortcuts,
    settings: AppUiSettings,
    devices: List<DeviceProfile>,
    startupMetrics: StartupMetrics,
    recordedEventCount: Long,
    onBack: () -> Unit,
    onOpenBackup: () -> Unit,
    onLocalDeviceNameChanged: (String) -> Unit,
    onVpnRoutingChanged: (VpnRouting) -> Unit,
    onFileSaveTreeChanged: (Uri?) -> Unit,
    onImageSaveTreeChanged: (Uri?) -> Unit,
    onFilePickerPreferenceChanged: (FilePickerPreference) -> Unit,
    onPullSyncTargetChanged: (PullSyncTarget) -> Unit,
    onEnableTransferNotifications: () -> Unit,
    onLanguageChanged: (AppLanguage) -> Unit,
    onFollowSystemThemeChanged: (Boolean) -> Unit,
    onDynamicColorChanged: (Boolean) -> Unit,
    onHistoryMaxDaysChanged: (Int) -> Unit,
    onHistoryMaxCountChanged: (Int) -> Unit,
    onOpenHistory: () -> Unit,
    onDiagnosticLevelChanged: (DiagnosticLevel) -> Unit,
    onOpenDiagnostics: () -> Unit,
    onPostFeedback: (ActionFeedback) -> Unit,
    nextDiagnosticOpId: () -> String,
    onRecordPickerFailure: (purpose: String, opId: String, err: Throwable) -> Unit,
) {
    val context = LocalContext.current
    val layoutDirection = LocalLayoutDirection.current
    val resources = LocalResources.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var showLevelMenu by remember { mutableStateOf(false) }
    var showDeviceNameDialog by remember { mutableStateOf(false) }
    var showFilePickerDialog by remember { mutableStateOf(false) }
    val syncTarget = settings.pullSyncTarget
    val syncDevice = (syncTarget as? PullSyncTarget.Specific)?.resolve(devices)
    val followsFirstDevice = syncTarget == PullSyncTarget.FirstDevice
    var showPullSyncDialog by remember { mutableStateOf(false) }
    var showVpnDialog by remember { mutableStateOf(false) }
    var showLanguageDialog by remember { mutableStateOf(false) }
    var showHistoryDaysDialog by remember { mutableStateOf(false) }
    var showHistoryCountDialog by remember { mutableStateOf(false) }
    var notificationsEnabled by remember {
        mutableStateOf(hasNotificationPermission(context))
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notificationsEnabled = hasNotificationPermission(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val fileDirPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) {
            onFileSaveTreeChanged(uri)
        }
    }

    val imageDirPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) {
            onImageSaveTreeChanged(uri)
        }
    }

    val fileSaveDisplay = remember(settings.fileSaveTreeUri) {
        DownloadStorageStore.formatSafTreeDisplayName(settings.fileSaveTreeUri)
    }
    val imageSaveDisplay = remember(settings.imageSaveTreeUri) {
        DownloadStorageStore.formatSafTreeDisplayName(settings.imageSaveTreeUri)
    }
    val customPickerPackage = (settings.filePickerPreference as? FilePickerPreference.CustomApp)?.packageName
    val customPickerLabel by produceState<String?>(
        initialValue = null,
        key1 = customPickerPackage,
        key2 = settings.appLanguage,
    ) {
        value = if (customPickerPackage == null) {
            null
        } else {
            withContext(Dispatchers.IO) {
                FilePickerAppDiscovery.resolveAppLabel(context, customPickerPackage)
            }
        }
    }

    fun launchDirectoryPicker(purpose: String, launch: () -> Unit) {
        val outcome = FilePickerLaunchCoordinator.launchGuarded(primary = launch)
        if (outcome is GuardedPickerAttemptOutcome.Failed) {
            val opId = nextDiagnosticOpId()
            onRecordPickerFailure(purpose, opId, outcome.error)
            onPostFeedback(
                ActionFeedback(
                    id = 0L,
                    message = resources.getString(R.string.err_folder_picker_unavailable),
                    isError = true,
                    diagnosticOpId = opId,
                ),
            )
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                colors = scaffoldTopBarColors(),
                title = { Text(stringResource(R.string.settings_title)) },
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
                SectionTitle(stringResource(R.string.settings_section_general))
                SettingsSectionCard {
                    ListItem(
                        modifier = Modifier.clickable { showDeviceNameDialog = true },
                        colors = listItemColorsForEnabled(true),
                        headlineContent = { Text(stringResource(R.string.settings_local_device_name)) },
                        supportingContent = { Text(settings.localDeviceName) },
                        leadingContent = {
                            Icon(painterResource(R.drawable.ic_smartphone), contentDescription = null)
                        },
                        trailingContent = {
                            Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null)
                        },
                    )
                    HorizontalDivider()
                    BackupSettingsRow(onOpenBackup)
                    HorizontalDivider()
                    ShortcutSettingsRow(shortcuts, devices)
                    HorizontalDivider()
                    ListItem(
                        modifier = Modifier.clickable {
                            launchDirectoryPicker(purpose = PURPOSE_SAVE_FILE_DIR) {
                                fileDirPicker.launch(null)
                            }
                        },
                        colors = listItemColorsForEnabled(true),
                        headlineContent = { Text(stringResource(R.string.settings_file_save_dir)) },
                        supportingContent = {
                            Text(
                                text = fileSaveDisplay ?: stringResource(R.string.settings_file_save_dir_default),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        leadingContent = {
                            Icon(painterResource(R.drawable.ic_folder), contentDescription = null)
                        },
                        trailingContent = {
                            if (settings.fileSaveTreeUri != null) {
                                TextButton(onClick = { onFileSaveTreeChanged(null) }) {
                                    Text(stringResource(R.string.settings_save_dir_reset))
                                }
                            } else {
                                Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null)
                            }
                        },
                    )
                    HorizontalDivider()
                    ListItem(
                        modifier = Modifier.clickable {
                            launchDirectoryPicker(purpose = PURPOSE_SAVE_IMAGE_DIR) {
                                imageDirPicker.launch(null)
                            }
                        },
                        colors = listItemColorsForEnabled(true),
                        headlineContent = { Text(stringResource(R.string.settings_image_save_dir)) },
                        supportingContent = {
                            Text(
                                text = imageSaveDisplay ?: stringResource(R.string.settings_image_save_dir_default),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        leadingContent = {
                            Icon(painterResource(R.drawable.ic_image), contentDescription = null)
                        },
                        trailingContent = {
                            if (settings.imageSaveTreeUri != null) {
                                TextButton(onClick = { onImageSaveTreeChanged(null) }) {
                                    Text(stringResource(R.string.settings_save_dir_reset))
                                }
                            } else {
                                Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null)
                            }
                        },
                    )
                    HorizontalDivider()
                    val filePickerSummary = when (val pref = settings.filePickerPreference) {
                        FilePickerPreference.SystemDocument -> {
                            stringResource(R.string.settings_file_picker_system_document)
                        }

                        FilePickerPreference.SystemContent -> {
                            stringResource(R.string.settings_file_picker_system_content)
                        }

                        is FilePickerPreference.CustomApp -> {
                            stringResource(
                                R.string.settings_file_picker_custom_summary,
                                customPickerLabel ?: pref.packageName,
                            )
                        }
                    }
                    ListItem(
                        modifier = Modifier.clickable { showFilePickerDialog = true },
                        colors = listItemColorsForEnabled(true),
                        headlineContent = { Text(stringResource(R.string.settings_file_picker)) },
                        supportingContent = {
                            Text(text = filePickerSummary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                        leadingContent = {
                            Icon(painterResource(R.drawable.ic_file_present), contentDescription = null)
                        },
                        trailingContent = {
                            Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null)
                        },
                    )
                    HorizontalDivider()
                    val pullSyncLabel = when {
                        followsFirstDevice -> stringResource(R.string.settings_pull_sync_first)
                        syncDevice != null -> syncDevice.name
                        else -> stringResource(R.string.settings_pull_sync_disabled)
                    }
                    ListItem(
                        modifier = Modifier.clickable { showPullSyncDialog = true },
                        colors = listItemColorsForEnabled(true),
                        headlineContent = { Text(stringResource(R.string.settings_pull_sync_device)) },
                        supportingContent = {
                            Text(text = pullSyncLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                        leadingContent = {
                            Icon(painterResource(R.drawable.ic_sync), contentDescription = null)
                        },
                        trailingContent = {
                            Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null)
                        },
                    )
                    HorizontalDivider()
                    ListItem(
                        modifier = Modifier.clickable { showVpnDialog = true },
                        colors = listItemColorsForEnabled(true),
                        headlineContent = { Text(stringResource(R.string.settings_vpn_routing)) },
                        supportingContent = { Text(stringResource(settings.vpnRouting.labelRes())) },
                        leadingContent = { Icon(painterResource(R.drawable.ic_security), contentDescription = null) },
                        trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null) },
                    )
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notificationsEnabled) {
                        HorizontalDivider()
                        ListItem(
                            modifier = Modifier.clickable(onClick = onEnableTransferNotifications),
                            colors = listItemColorsForEnabled(true),
                            headlineContent = { Text(stringResource(R.string.settings_transfer_notifications)) },
                            supportingContent = { Text(stringResource(R.string.settings_transfer_notifications_disabled)) },
                            leadingContent = {
                                Icon(painterResource(R.drawable.ic_devices), contentDescription = null)
                            },
                            trailingContent = {
                                Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null)
                            },
                        )
                    }
                }

                SectionTitle(stringResource(R.string.settings_section_appearance))
                SettingsSectionCard {
                    val languageLabel = when (settings.appLanguage) {
                        AppLanguage.FOLLOW_SYSTEM -> stringResource(R.string.settings_language_system)
                        AppLanguage.ENGLISH -> stringResource(R.string.settings_language_english)
                        AppLanguage.CHINESE -> stringResource(R.string.settings_language_chinese)
                    }
                    ListItem(
                        modifier = Modifier.clickable { showLanguageDialog = true },
                        colors = listItemColorsForEnabled(true),
                        headlineContent = { Text(stringResource(R.string.settings_language)) },
                        supportingContent = { Text(languageLabel) },
                        leadingContent = {
                            Icon(painterResource(R.drawable.ic_language), contentDescription = null)
                        },
                        trailingContent = {
                            Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null)
                        },
                    )
                    HorizontalDivider()
                    SwitchSettingRow(
                        headlineContent = { Text(stringResource(R.string.settings_follow_system_theme)) },
                        leadingContent = {
                            Icon(painterResource(R.drawable.ic_brightness_auto), contentDescription = null)
                        },
                        checked = settings.themePreference == ThemePreference.FOLLOW_SYSTEM,
                        onCheckedChange = onFollowSystemThemeChanged,
                    )
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        HorizontalDivider()
                        SwitchSettingRow(
                            headlineContent = { Text(stringResource(R.string.settings_dynamic_color)) },
                            supportingContent = { Text(stringResource(R.string.settings_dynamic_color_subtitle)) },
                            leadingContent = {
                                Icon(painterResource(R.drawable.ic_palette), contentDescription = null)
                            },
                            checked = settings.useDynamicColor,
                            onCheckedChange = onDynamicColorChanged,
                        )
                    }
                }

                SectionTitle(stringResource(R.string.settings_section_history))
                SettingsSectionCard {
                    ListItem(
                        modifier = Modifier.clickable(onClick = onOpenHistory),
                        colors = listItemColorsForEnabled(true),
                        headlineContent = { Text(stringResource(R.string.settings_history_open)) },
                        supportingContent = { Text(stringResource(R.string.settings_history_open_subtitle)) },
                        leadingContent = {
                            Icon(painterResource(R.drawable.ic_history), contentDescription = null)
                        },
                        trailingContent = {
                            Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null)
                        },
                    )
                    HorizontalDivider()
                    ListItem(
                        modifier = Modifier.clickable { showHistoryDaysDialog = true },
                        colors = listItemColorsForEnabled(true),
                        headlineContent = { Text(stringResource(R.string.settings_history_max_days)) },
                        supportingContent = { Text(formatRetentionDays(resources, settings.historyMaxDays)) },
                        leadingContent = {
                            Icon(painterResource(R.drawable.ic_calendar_today), contentDescription = null)
                        },
                        trailingContent = {
                            Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null)
                        },
                    )
                    HorizontalDivider()
                    ListItem(
                        modifier = Modifier.clickable { showHistoryCountDialog = true },
                        colors = listItemColorsForEnabled(true),
                        headlineContent = { Text(stringResource(R.string.settings_history_max_count)) },
                        supportingContent = { Text(formatRetentionCount(resources, settings.historyMaxCount)) },
                        leadingContent = {
                            Icon(painterResource(R.drawable.ic_storage), contentDescription = null)
                        },
                        trailingContent = {
                            Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null)
                        },
                    )
                }

                SectionTitle(stringResource(R.string.settings_section_diagnostics))
                SettingsSectionCard {
                    Box {
                        ListItem(
                            modifier = Modifier.clickable { showLevelMenu = true },
                            colors = listItemColorsForEnabled(true),
                            headlineContent = { Text(stringResource(R.string.settings_min_log_level)) },
                            supportingContent = { Text(settings.diagnosticMinLevel.name) },
                            leadingContent = {
                                Icon(painterResource(R.drawable.ic_tune), contentDescription = null)
                            },
                            trailingContent = {
                                Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null)
                            },
                        )
                        DropdownMenu(
                            expanded = showLevelMenu,
                            onDismissRequest = { showLevelMenu = false },
                        ) {
                            DiagnosticLevel.entries.forEach { level ->
                                DropdownMenuItem(
                                    text = { Text(level.name) },
                                    onClick = {
                                        showLevelMenu = false
                                        onDiagnosticLevelChanged(level)
                                    },
                                )
                            }
                        }
                    }
                    HorizontalDivider()
                    val startupSummary = startupMetrics.firstFrameMillis?.let {
                        stringResource(R.string.settings_first_frame_ms, it)
                    } ?: stringResource(R.string.settings_measuring_first_frame)
                    ListItem(
                        modifier = Modifier.clickable(onClick = onOpenDiagnostics),
                        colors = listItemColorsForEnabled(true),
                        headlineContent = { Text(stringResource(R.string.settings_diagnostics_entry)) },
                        supportingContent = {
                            Text(
                                pluralStringResource(
                                    R.plurals.settings_diagnostics_summary,
                                    recordedEventCount.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                                    recordedEventCount,
                                    startupSummary,
                                ),
                            )
                        },
                        leadingContent = {
                            Icon(painterResource(R.drawable.ic_bug_report), contentDescription = null)
                        },
                        trailingContent = {
                            Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null)
                        },
                    )
                }
            }
        }
    }

    if (showFilePickerDialog) {
        FilePickerSettingDialog(
            currentPreference = settings.filePickerPreference,
            onConfirm = { preference ->
                showFilePickerDialog = false
                onFilePickerPreferenceChanged(preference)
            },
            onDismiss = { showFilePickerDialog = false },
        )
    }

    if (showVpnDialog) {
        AlertDialog(
            onDismissRequest = { showVpnDialog = false },
            title = { Text(stringResource(R.string.settings_vpn_routing)) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
                    VpnRouting.entries.forEach { policy ->
                        SettingsRadioRow(
                            label = stringResource(policy.labelRes()),
                            selected = settings.vpnRouting == policy,
                            onSelect = {
                                onVpnRoutingChanged(policy)
                                showVpnDialog = false
                            },
                        )
                    }
                    Text(
                        text = stringResource(R.string.settings_vpn_routing_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showVpnDialog = false }) {
                    Text(stringResource(R.string.common_close))
                }
            },
        )
    }

    if (showLanguageDialog) {
        AlertDialog(
            onDismissRequest = { showLanguageDialog = false },
            title = { Text(stringResource(R.string.settings_language)) },
            text = {
                Column(modifier = Modifier.selectableGroup()) {
                    val options = listOf(
                        AppLanguage.FOLLOW_SYSTEM to R.string.settings_language_system,
                        AppLanguage.ENGLISH to R.string.settings_language_english,
                        AppLanguage.CHINESE to R.string.settings_language_chinese,
                    )
                    options.forEach { (option, labelRes) ->
                        SettingsRadioRow(
                            label = stringResource(labelRes),
                            selected = settings.appLanguage == option,
                            onSelect = {
                                showLanguageDialog = false
                                onLanguageChanged(option)
                            },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showLanguageDialog = false }) {
                    Text(stringResource(R.string.common_close))
                }
            },
        )
    }

    if (showPullSyncDialog) {
        AlertDialog(
            onDismissRequest = { showPullSyncDialog = false },
            title = { Text(stringResource(R.string.settings_pull_sync_device)) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
                    fun select(target: PullSyncTarget) {
                        onPullSyncTargetChanged(target)
                        showPullSyncDialog = false
                    }

                    SettingsRadioRow(
                        label = stringResource(R.string.settings_pull_sync_disabled),
                        selected = !followsFirstDevice && syncDevice == null,
                        onSelect = { select(PullSyncTarget.Disabled) },
                    )
                    SettingsRadioRow(
                        label = stringResource(R.string.settings_pull_sync_first),
                        selected = followsFirstDevice,
                        onSelect = { select(PullSyncTarget.FirstDevice) },
                    )
                    devices.forEach { device ->
                        SettingsRadioRow(
                            label = device.name,
                            selected = syncDevice?.id == device.id,
                            onSelect = { select(PullSyncTarget.Specific(device.id)) },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showPullSyncDialog = false }) {
                    Text(stringResource(R.string.common_close))
                }
            },
        )
    }

    if (showHistoryDaysDialog) {
        HistoryRetentionDaysDialog(
            currentDays = settings.historyMaxDays,
            onSelectDays = { days ->
                showHistoryDaysDialog = false
                onHistoryMaxDaysChanged(days)
            },
            onDismiss = { showHistoryDaysDialog = false },
        )
    }

    if (showHistoryCountDialog) {
        HistoryRetentionCountDialog(
            currentCount = settings.historyMaxCount,
            onSelectCount = { count ->
                showHistoryCountDialog = false
                onHistoryMaxCountChanged(count)
            },
            onDismiss = { showHistoryCountDialog = false },
        )
    }

    if (showDeviceNameDialog) {
        var draftName by remember(settings.localDeviceName) { mutableStateOf(settings.localDeviceName) }
        AlertDialog(
            onDismissRequest = { showDeviceNameDialog = false },
            title = { Text(stringResource(R.string.settings_local_device_name)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.settings_local_device_name_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = draftName,
                        onValueChange = { draftName = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeviceNameDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onLocalDeviceNameChanged(draftName)
                        showDeviceNameDialog = false
                    },
                    enabled = draftName.trim().isNotEmpty(),
                ) {
                    Text(stringResource(R.string.common_save))
                }
            },
        )
    }
}

internal fun VpnRouting.labelRes(): Int = when (this) {
    VpnRouting.SYSTEM -> R.string.settings_vpn_system
    VpnRouting.LAN_ONLY -> R.string.settings_vpn_lan
    VpnRouting.RELAY_ONLY -> R.string.settings_vpn_relay
    VpnRouting.LAN_AND_RELAY -> R.string.settings_vpn_lan_and_relay
}

@Composable
private fun SettingsRadioRow(
    label: String,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .heightIn(min = 48.dp)
            .padding(vertical = 8.dp, horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(start = 16.dp),
        )
    }
}

@Composable
private fun SectionTitle(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 4.dp),
    )
}

private const val PURPOSE_SAVE_FILE_DIR = "save_file_dir"
private const val PURPOSE_SAVE_IMAGE_DIR = "save_image_dir"
