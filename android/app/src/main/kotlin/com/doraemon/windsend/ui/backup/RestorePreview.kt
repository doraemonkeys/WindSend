package com.doraemon.windsend.ui.backup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.backup.ConflictPolicy
import com.doraemon.windsend.backup.RestorePlan
import com.doraemon.windsend.backup.plan
import com.doraemon.windsend.history.HistoryRetentionPolicy
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.runtime.AppUiSettings
import com.doraemon.windsend.runtime.PullSyncTarget
import com.doraemon.windsend.ui.device.DeviceAddress
import com.doraemon.windsend.ui.history.formatRetentionCount
import com.doraemon.windsend.ui.history.formatRetentionDays
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth
import com.doraemon.windsend.ui.settings.SettingsSectionCard
import com.doraemon.windsend.ui.settings.SwitchSettingRow
import com.doraemon.windsend.ui.settings.labelRes
import com.doraemon.windsend.ui.settings.listItemColorsForEnabled
import java.text.DateFormat
import java.util.Date

@Composable
internal fun RestorePreview(
    review: BackupStep.Review,
    local: List<DeviceProfile>,
    settings: AppUiSettings,
    onConfirm: (RestorePlan) -> Unit,
) {
    val backup = review.contents
    val selection = review.selection
    val plan = remember(backup, local, selection) { backup.plan(local, selection) }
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
                                    Text(stringResource(label, match.name), color = MaterialTheme.colorScheme.primary)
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
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (backup.devices.isNotEmpty()) {
                Text(stringResource(R.string.backup_counts, plan.added, plan.updated.size, plan.skipped))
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
    val resources = LocalResources.current
    val target = when (val pull = prefs.pullTarget) {
        PullSyncTarget.Disabled -> stringResource(R.string.settings_pull_sync_disabled)
        PullSyncTarget.FirstDevice -> stringResource(R.string.settings_pull_sync_first)
        is PullSyncTarget.Specific -> pull.resolve(plan.devices)?.name.orEmpty()
    }
    val retention = HistoryRetentionPolicy(prefs.historyMaxDays, prefs.historyMaxCount)
    val tighter = retention.isStricterThan(HistoryRetentionPolicy(local.historyMaxDays, local.historyMaxCount))
    Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
        Text(
            stringResource(R.string.backup_routes, target, stringResource(prefs.vpnRouting.labelRes())),
            style = MaterialTheme.typography.bodyMedium,
        )
        prefs.pickerPackage?.let { Text(stringResource(R.string.backup_picker_package, it)) }
        if (tighter) {
            Text(
                stringResource(
                    R.string.backup_retention,
                    formatRetentionDays(resources, prefs.historyMaxDays),
                    formatRetentionCount(resources, prefs.historyMaxCount),
                ),
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}
