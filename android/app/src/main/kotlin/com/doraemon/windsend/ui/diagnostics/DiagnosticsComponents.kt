package com.doraemon.windsend.ui.diagnostics

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.diagnostics.DiagnosticEvent
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.DiagnosticStats
import com.doraemon.windsend.diagnostics.PersistedEventHistory
import com.doraemon.windsend.runtime.StartupMetrics

@Composable
internal fun StatsSummaryCard(
    stats: DiagnosticStats,
    startupMetrics: StartupMetrics,
    diskHistory: PersistedEventHistory?,
    showLiveTailToggle: Boolean,
    liveTailEnabled: Boolean,
    onToggleLiveTail: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val firstFrame = startupMetrics.firstFrameMillis?.let { "${it} ms" } ?: "—"
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.diagnostics_main_frame_label, firstFrame),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (showLiveTailToggle) {
                    Spacer(modifier = Modifier.width(8.dp))
                    LiveTailStatusPill(
                        enabled = liveTailEnabled,
                        onClick = onToggleLiveTail,
                    )
                }
            }
            startupMetrics.homeReadyMillis?.let { elapsed ->
                Text(
                    text = stringResource(R.string.diagnostics_home_ready, elapsed),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Text(
                text = stringResource(
                    R.string.diagnostics_stats_counts,
                    stats.totalRecorded,
                    stats.inMemoryCount,
                    stats.droppedCount,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = pluralStringResource(
                    R.plurals.diagnostics_stats_disk,
                    stats.diskFileCount,
                    stats.diskFileCount,
                    formatByteCount(stats.diskTotalBytes),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (diskHistory != null) {
                val crashCount = remember(diskHistory) {
                    countRecordedCrashes(diskHistory.events)
                }
                Text(
                    text = pluralStringResource(
                        R.plurals.diagnostics_disk_history_summary,
                        diskHistory.totalLinesRead,
                        diskHistory.events.size,
                        diskHistory.totalLinesRead,
                        crashCount,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (crashCount > 0) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
    }
}

@Composable
private fun LiveTailStatusPill(
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val toggleDesc = stringResource(R.string.diagnostics_live_tail_toggle_desc)
    val containerColor = if (enabled) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val contentColor = if (enabled) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val dotColor = if (enabled) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outline
    }

    Surface(
        shape = RoundedCornerShape(999.dp),
        color = containerColor,
        contentColor = contentColor,
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .semantics { contentDescription = toggleDesc }
            .clickable(role = Role.Switch, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .background(color = dotColor, shape = CircleShape),
            )
            Text(
                text = stringResource(
                    if (enabled) R.string.diagnostics_live_tail_on else R.string.diagnostics_live_tail_paused,
                ),
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

@Composable
internal fun FilteredActionsStrip(
    matchedCount: Int,
    totalCount: Int,
    onCopyFiltered: () -> Unit,
    onExportFiltered: () -> Unit,
    onResetFilters: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = pluralStringResource(
                    R.plurals.diagnostics_filtered_match_count,
                    matchedCount,
                    matchedCount,
                    totalCount,
                ),
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (matchedCount > 0) {
                TextButton(
                    onClick = onCopyFiltered,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_content_copy),
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(stringResource(R.string.diagnostics_copy_filtered))
                }
                TextButton(
                    onClick = onExportFiltered,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Share,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(stringResource(R.string.diagnostics_export_filtered))
                }
            } else {
                TextButton(
                    onClick = onResetFilters,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(stringResource(R.string.diagnostics_reset_filters))
                }
            }
        }
    }
}

@Composable
internal fun DiagnosticEventCard(
    itemKey: String,
    event: DiagnosticEvent,
    includeDate: Boolean,
    deviceNamesById: Map<String, String>,
    activeSearchQuery: String,
    onFilterByQuery: (String) -> Unit,
    onCopy: () -> Unit,
) {
    var expanded by remember(itemKey) { mutableStateOf(false) }
    val levelColor = when (event.level) {
        DiagnosticLevel.ERROR -> MaterialTheme.colorScheme.error
        DiagnosticLevel.WARN -> MaterialTheme.colorScheme.tertiary
        DiagnosticLevel.INFO -> MaterialTheme.colorScheme.primary
        DiagnosticLevel.DEBUG, DiagnosticLevel.TRACE -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded },
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "${event.level.name} · ${event.stage.name}",
                    style = MaterialTheme.typography.labelMedium,
                    color = levelColor,
                )
                Text(
                    text = formatTimestamp(event.tsEpochMs, includeDate = includeDate),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = event.event,
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
            )
            val metaLine = buildList {
                event.opId?.let { add("op=$it") }
                event.sessionId?.let { add("session=$it") }
                event.deviceId?.let { add(formatDeviceLabel(it, deviceNamesById)) }
                event.durationMs?.let { add("${it}ms") }
                event.errorKind?.let { add("err=${it.name}") }
            }.joinToString(" · ")
            if (metaLine.isNotEmpty()) {
                Text(
                    text = metaLine,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (expanded) {
                val hasExpandedMeta = !event.deviceId.isNullOrBlank() || event.fields.isNotEmpty()
                if (hasExpandedMeta) {
                    Spacer(modifier = Modifier.height(4.dp))
                    event.deviceId?.takeIf { it.isNotBlank() }?.let { rawDeviceId ->
                        Text(
                            text = "deviceId = $rawDeviceId",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    event.fields.forEach { (k, v) ->
                        Text(
                            text = "$k = $v",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val eventSessionId = event.sessionId
                    if (!eventSessionId.isNullOrBlank() &&
                        !activeSearchQuery.trim().equals(eventSessionId, ignoreCase = true)
                    ) {
                        TextButton(
                            onClick = { onFilterByQuery(eventSessionId) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Search,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(stringResource(R.string.diagnostics_filter_session_id))
                        }
                    }
                    val eventOpId = event.opId
                    if (!eventOpId.isNullOrBlank() &&
                        !activeSearchQuery.trim().equals(eventOpId, ignoreCase = true)
                    ) {
                        TextButton(
                            onClick = { onFilterByQuery(eventOpId) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Search,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(stringResource(R.string.diagnostics_filter_op_id))
                        }
                    }
                    TextButton(
                        onClick = onCopy,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_content_copy),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(stringResource(R.string.diagnostics_copy_event))
                    }
                }
            }
        }
    }
}
