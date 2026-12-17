package com.doraemon.windsend.ui.backup

import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.backup.BackupContents
import com.doraemon.windsend.backup.ConflictPolicy
import com.doraemon.windsend.backup.RestorePlan
import com.doraemon.windsend.backup.RestoreSelection
import com.doraemon.windsend.backup.plan
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.history.HistoryRetentionPolicy
import com.doraemon.windsend.platform.FilePickerAppDiscovery
import com.doraemon.windsend.platform.FilePickerPreference
import com.doraemon.windsend.platform.InstalledFilePickerApp
import com.doraemon.windsend.runtime.AppUiSettings
import com.doraemon.windsend.runtime.PullSyncTarget
import com.doraemon.windsend.ui.device.DeviceAddress
import com.doraemon.windsend.ui.history.formatRetentionCount
import com.doraemon.windsend.ui.history.formatRetentionDays
import com.doraemon.windsend.ui.home.StatusBanner
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth
import com.doraemon.windsend.ui.settings.SettingsSectionCard
import com.doraemon.windsend.ui.settings.SwitchSettingRow
import com.doraemon.windsend.ui.settings.labelRes
import com.doraemon.windsend.ui.settings.listItemColorsForEnabled
import com.doraemon.windsend.ui.theme.ThemePreference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

@Composable
internal fun RestorePreview(
    review: BackupStep.Review,
    deviceStoreState: DeviceStoreState,
    settings: AppUiSettings,
    onConfirm: (RestorePlan) -> Unit,
) {
    if (deviceStoreState !is DeviceStoreState.Settled) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }
    val backup = review.contents
    val selection = review.selection
    val plan = remember(backup, deviceStoreState, selection) { backup.plan(deviceStoreState, selection) }
    val update = selection.conflicts == ConflictPolicy.UPDATE
    val locale = LocalResources.current.configuration.locales[0]
    val date = remember(backup, locale) {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale).format(Date(backup.createdAtMillis))
    }
    Column(Modifier.centeredMaxContentWidth()) {
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                Text(backup.source, style = MaterialTheme.typography.titleLarge)
                Text(
                    stringResource(R.string.backup_origin, date, backup.appVersion),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!review.encrypted) {
                    Text(
                        stringResource(R.string.backup_plain_import),
                        modifier = Modifier.padding(top = 8.dp),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            if (deviceStoreState is DeviceStoreState.Failed && plan.hasDeviceChanges) {
                item {
                    StatusBanner(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        text = stringResource(R.string.backup_replace_unreadable_warning),
                    )
                }
            }
            if (backup.settings != null) {
                item {
                    SettingsSectionCard {
                        SwitchSettingRow(
                            headlineContent = { Text(stringResource(R.string.backup_settings)) },
                            supportingContent = { Text(stringResource(R.string.backup_settings_hint)) },
                            checked = selection.includeSettings,
                            onCheckedChange = { review.selection = selection.copy(includeSettings = it) },
                        )
                        if (plan.settings != null) SettingsSummary(plan, settings)
                    }
                }
            }
            if (backup.devices.isNotEmpty()) {
                item {
                    val all = selection.ids.size == backup.devices.size
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            stringResource(R.string.backup_selected, selection.ids.size, backup.devices.size),
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = {
                            val ids = if (all) emptySet() else backup.devices.mapTo(mutableSetOf()) { it.id }
                            review.selection = selection.copy(ids = ids)
                        }) {
                            Text(stringResource(if (all) R.string.backup_none else R.string.backup_all))
                        }
                    }
                }
                if (plan.matches.isNotEmpty()) {
                    item {
                        SettingsSectionCard {
                            SwitchSettingRow(
                                headlineContent = { Text(stringResource(R.string.backup_overwrite)) },
                                supportingContent = {
                                    Text(stringResource(if (update) R.string.backup_overwrite_hint else R.string.backup_skip_hint))
                                },
                                checked = update,
                                onCheckedChange = {
                                    review.selection = selection.copy(conflicts = if (it) ConflictPolicy.UPDATE else ConflictPolicy.SKIP)
                                },
                            )
                        }
                    }
                }
                items(backup.devices, key = { it.id }) { device ->
                    val selected = device.id in selection.ids
                    val match = plan.matches[device.id]
                    val renamed = plan.renamed[device.id]
                    ListItem(
                        modifier = Modifier.toggleable(selected, role = Role.Checkbox) { checked ->
                            val ids = if (checked) selection.ids + device.id else selection.ids - device.id
                            review.selection = selection.copy(ids = ids)
                        },
                        colors = listItemColorsForEnabled(true),
                        headlineContent = { Text(device.name) },
                        supportingContent = {
                            Column {
                                DeviceAddress(device)
                                if (selected && match != null) {
                                    val label = if (update) R.string.backup_update_device else R.string.backup_skip_device
                                    val color = if (update) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                    Text(stringResource(label, match.name), color = color)
                                }
                                if (renamed != null) Text(stringResource(R.string.backup_rename, renamed))
                            }
                        },
                        trailingContent = { Checkbox(checked = selected, onCheckedChange = null) },
                    )
                    HorizontalDivider()
                }
            }
        }
        Column(
            modifier = Modifier
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (backup.devices.isNotEmpty()) {
                Text(stringResource(R.string.backup_counts, plan.added, plan.updated.size, plan.skipped))
            }
            restoreAllSkippedHintOrNull(backup, selection, plan)?.let { hintRes ->
                Text(
                    text = stringResource(hintRes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Button(
                onClick = { onConfirm(plan) },
                enabled = plan.canApply,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.backup_confirm))
            }
        }
    }
}

@Composable
private fun SettingsSummary(plan: RestorePlan, local: AppUiSettings) {
    val prefs = requireNotNull(plan.settings)
    val context = LocalContext.current
    val resources = LocalResources.current
    val target = when (val pull = prefs.pullTarget) {
        null -> stringResource(R.string.backup_pull_sync_keep_current)
        PullSyncTarget.Disabled -> stringResource(R.string.settings_pull_sync_disabled)
        PullSyncTarget.FirstDevice -> stringResource(R.string.settings_pull_sync_first)
        is PullSyncTarget.Specific -> pull.resolve(plan.devices)?.name.orEmpty()
    }
    val themeLabel = stringResource(
        when (prefs.theme) {
            ThemePreference.FOLLOW_SYSTEM -> R.string.backup_theme_system
            ThemePreference.LIGHT -> R.string.backup_theme_light
            ThemePreference.DARK -> R.string.backup_theme_dark
        },
    )
    val colorLabel = if (prefs.dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        stringResource(R.string.color_seed_dynamic)
    } else {
        stringResource(prefs.colorSeed.labelRes)
    }
    val customPickerPackage = (prefs.picker as? FilePickerPreference.CustomApp)?.packageName
    val locale = resources.configuration.locales[0]
    val pickerProbe by produceState<CustomPickerProbeState>(
        initialValue = CustomPickerProbeState.Pending,
        key1 = customPickerPackage,
        key2 = locale,
    ) {
        value = CustomPickerProbeState.Pending
        if (customPickerPackage != null) {
            value = withContext(Dispatchers.IO) {
                FilePickerAppDiscovery.resolveAvailableCustomPicker(context, customPickerPackage)
                    ?.let(CustomPickerProbeState::Available)
                    ?: CustomPickerProbeState.Missing(customPickerPackage)
            }
        }
    }
    val retention = HistoryRetentionPolicy(prefs.historyMaxDays, prefs.historyMaxCount)
    val tighter = retention.isStricterThan(HistoryRetentionPolicy(local.historyMaxDays, local.historyMaxCount))
    Column(
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        prefs.localDeviceName?.let { name ->
            Text(
                stringResource(R.string.backup_summary_device_name, name),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        Text(
            stringResource(R.string.backup_summary_appearance, themeLabel, colorLabel),
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            stringResource(R.string.backup_summary_language, stringResource(prefs.language.labelRes())),
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            stringResource(R.string.backup_routes, target, stringResource(prefs.vpnRouting.labelRes())),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (customPickerPackage != null || prefs.picker != local.filePickerPreference) {
            val customPreview = customPickerPackage?.let {
                resolveCustomPickerPreview(it, pickerProbe)
            }
            val pickerLabel = when (prefs.picker) {
                FilePickerPreference.SystemDocument -> stringResource(R.string.settings_file_picker_system_document)
                FilePickerPreference.SystemContent -> stringResource(R.string.settings_file_picker_system_content)
                is FilePickerPreference.CustomApp -> requireNotNull(customPreview).displayLabel
            }
            Text(stringResource(R.string.backup_picker_package, pickerLabel), style = MaterialTheme.typography.bodyMedium)
            if (customPreview?.showMissingWarning == true) {
                Text(
                    stringResource(R.string.backup_picker_missing),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        if (prefs.diagnosticLevel != local.diagnosticMinLevel) {
            Text(
                stringResource(R.string.backup_summary_log_level, prefs.diagnosticLevel.name),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (tighter) {
            Text(
                stringResource(
                    R.string.backup_retention,
                    formatRetentionDays(resources, prefs.historyMaxDays),
                    formatRetentionCount(resources, prefs.historyMaxCount),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

internal data class CustomPickerPreview(
    val displayLabel: String,
    val showMissingWarning: Boolean,
)

internal sealed interface CustomPickerProbeState {
    data object Pending : CustomPickerProbeState
    data class Available(val app: InstalledFilePickerApp) : CustomPickerProbeState
    data class Missing(val packageName: String) : CustomPickerProbeState
}

internal fun resolveCustomPickerPreview(
    packageName: String,
    probeState: CustomPickerProbeState,
): CustomPickerPreview = when (probeState) {
    CustomPickerProbeState.Pending -> CustomPickerPreview(
        displayLabel = packageName,
        showMissingWarning = false,
    )

    is CustomPickerProbeState.Available -> CustomPickerPreview(
        displayLabel = if (probeState.app.packageName == packageName) {
            probeState.app.label
        } else {
            packageName
        },
        showMissingWarning = false,
    )

    is CustomPickerProbeState.Missing -> CustomPickerPreview(
        displayLabel = packageName,
        showMissingWarning = probeState.packageName == packageName,
    )
}

@StringRes
internal fun restoreAllSkippedHintOrNull(
    backup: BackupContents,
    selection: RestoreSelection,
    plan: RestorePlan,
): Int? = when {
    plan.canApply || selection.ids.isEmpty() || plan.skipped <= 0 -> null
    backup.settings != null -> R.string.backup_all_skipped_hint
    else -> R.string.backup_all_skipped_devices_only_hint
}
