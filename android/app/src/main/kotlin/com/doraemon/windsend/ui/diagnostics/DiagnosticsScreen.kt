package com.doraemon.windsend.ui.diagnostics

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.diagnostics.DiagnosticEvent
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.DiagnosticStats
import com.doraemon.windsend.diagnostics.PersistedEventHistory
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.runtime.StartupMetrics
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth
import com.doraemon.windsend.ui.layout.withoutBottom
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class DiagnosticLogSource {
    CURRENT_SESSION,
    DISK_HISTORY,
}

/**
 * Selects the initial diagnostics source for a deep-linked [initialQuery]:
 * stays on the zero-I/O in-memory buffer when the current process still holds matching events, and
 * automatically falls back to rotated disk JSONL history when a failure notification is tapped
 * after process death.
 */
internal fun resolveInitialDiagnosticSource(
    initialQuery: String,
    currentSessionEvents: List<DiagnosticEvent>,
): DiagnosticLogSource {
    if (initialQuery.isBlank()) return DiagnosticLogSource.CURRENT_SESSION
    val hasInMemoryMatch = DiagnosticRecorder.filterEvents(
        events = currentSessionEvents,
        minLevel = DiagnosticLevel.TRACE,
        stage = null,
        query = initialQuery,
    ).isNotEmpty()
    return if (hasInMemoryMatch) {
        DiagnosticLogSource.CURRENT_SESSION
    } else {
        DiagnosticLogSource.DISK_HISTORY
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(
    recorder: DiagnosticRecorder,
    startupMetrics: StartupMetrics,
    initialQuery: String = "",
    deepLinkToken: Long = 0L,
    onBack: () -> Unit,
    onCopyEvent: (String) -> Boolean,
    onExportBundle: suspend () -> Result<Unit>,
) {
    val layoutDirection = LocalLayoutDirection.current
    val resources = LocalResources.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    var refreshTick by remember { mutableIntStateOf(0) }
    var sourceMode by remember {
        mutableStateOf(
            resolveInitialDiagnosticSource(
                initialQuery = initialQuery,
                currentSessionEvents = recorder.recentEvents(),
            ),
        )
    }
    var searchQuery by remember { mutableStateOf(initialQuery) }
    var minLevelFilter by remember { mutableStateOf(DiagnosticLevel.TRACE) }
    var stageFilter by remember { mutableStateOf<DiagnosticStage?>(null) }
    var showClearDialog by remember { mutableStateOf(false) }

    LaunchedEffect(initialQuery, deepLinkToken) {
        if (initialQuery.isNotBlank()) {
            searchQuery = initialQuery
            minLevelFilter = DiagnosticLevel.TRACE
            stageFilter = null
            sourceMode = resolveInitialDiagnosticSource(
                initialQuery = initialQuery,
                currentSessionEvents = recorder.recentEvents(),
            )
            refreshTick++
        }
    }

    var stats by remember {
        mutableStateOf(
            DiagnosticStats(
                totalRecorded = recorder.recordedCount(),
                droppedCount = 0L,
                inMemoryCount = 0,
                diskFileCount = 0,
                diskTotalBytes = 0L,
            ),
        )
    }
    var persistedHistory by remember { mutableStateOf<PersistedEventHistory?>(null) }
    var isLoadingDisk by remember { mutableStateOf(false) }

    // Keep disk stat() and JSONL parsing strictly off the UI thread so search & scrolling stay 60-120fps.
    LaunchedEffect(refreshTick, sourceMode) {
        if (sourceMode == DiagnosticLogSource.DISK_HISTORY) {
            isLoadingDisk = true
        }
        val (loadedStats, loadedHistory) = withContext(Dispatchers.IO) {
            val nextStats = recorder.stats()
            val nextHistory = if (sourceMode == DiagnosticLogSource.DISK_HISTORY) {
                recorder.readPersistedHistory()
            } else {
                null
            }
            nextStats to nextHistory
        }
        stats = loadedStats
        if (loadedHistory != null) {
            persistedHistory = loadedHistory
        }
        isLoadingDisk = false
    }

    val rawEvents = remember(refreshTick, sourceMode, persistedHistory) {
        when (sourceMode) {
            DiagnosticLogSource.CURRENT_SESSION -> recorder.recentEvents()
            DiagnosticLogSource.DISK_HISTORY -> persistedHistory?.events.orEmpty()
        }
    }
    val events = remember(rawEvents, searchQuery, minLevelFilter, stageFilter) {
        DiagnosticRecorder.filterEvents(
            events = rawEvents,
            minLevel = minLevelFilter,
            stage = stageFilter,
            query = searchQuery,
        ).asReversed()
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.diagnostics_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = stringResource(R.string.common_back),
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = {
                            emitSelfCheckTrace(recorder)
                            refreshTick++
                            scope.launch {
                                snackbarHostState.showSnackbar(
                                    resources.getString(R.string.diagnostics_self_check_recorded),
                                )
                            }
                        },
                    ) {
                        Icon(
                            Icons.Outlined.PlayArrow,
                            contentDescription = stringResource(R.string.diagnostics_self_check),
                        )
                    }
                    IconButton(onClick = { refreshTick++ }) {
                        Icon(
                            Icons.Outlined.Refresh,
                            contentDescription = stringResource(R.string.diagnostics_refresh),
                        )
                    }
                    IconButton(onClick = { showClearDialog = true }) {
                        Icon(
                            Icons.Outlined.Delete,
                            contentDescription = stringResource(R.string.diagnostics_clear_logs),
                        )
                    }
                    IconButton(
                        onClick = {
                            scope.launch {
                                val result = onExportBundle()
                                result.onFailure { err ->
                                    snackbarHostState.showSnackbar(
                                        resources.getString(
                                            R.string.diagnostics_export_failed,
                                            UserErrorMessageMapper.formatThrowable(resources, err),
                                        ),
                                    )
                                }
                            }
                        },
                    ) {
                        Icon(
                            Icons.Outlined.Share,
                            contentDescription = stringResource(R.string.diagnostics_export),
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding.withoutBottom(layoutDirection)),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .centeredMaxContentWidth()
                    .fillMaxSize()
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                StatsSummaryCard(
                    stats = stats,
                    startupMetrics = startupMetrics,
                    diskHistory = persistedHistory.takeIf { sourceMode == DiagnosticLogSource.DISK_HISTORY },
                )

                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    val options = DiagnosticLogSource.entries
                    options.forEachIndexed { index, option ->
                        SegmentedButton(
                            selected = sourceMode == option,
                            onClick = { sourceMode = option },
                            shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                        ) {
                            Text(
                                stringResource(
                                    when (option) {
                                        DiagnosticLogSource.CURRENT_SESSION -> R.string.diagnostics_source_current
                                        DiagnosticLogSource.DISK_HISTORY -> R.string.diagnostics_source_disk
                                    },
                                ),
                            )
                        }
                    }
                }

                if (isLoadingDisk) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }

                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.diagnostics_search_placeholder)) },
                    leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                    trailingIcon = if (searchQuery.isNotEmpty()) {
                        {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(
                                    imageVector = Icons.Outlined.Close,
                                    contentDescription = stringResource(R.string.diagnostics_search_clear),
                                )
                            }
                        }
                    } else {
                        null
                    },
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DiagnosticLevel.entries.forEach { level ->
                        FilterChip(
                            selected = minLevelFilter == level,
                            onClick = { minLevelFilter = level },
                            label = { Text("${level.name}+") },
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = stageFilter == null,
                        onClick = { stageFilter = null },
                        label = { Text(stringResource(R.string.diagnostics_all_stages)) },
                    )
                    DiagnosticStage.entries.forEach { stage ->
                        FilterChip(
                            selected = stageFilter == stage,
                            onClick = { stageFilter = if (stageFilter == stage) null else stage },
                            label = { Text(stage.name) },
                        )
                    }
                }

                LazyColumn(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(bottom = 16.dp + innerPadding.calculateBottomPadding()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    itemsIndexed(events) { index, event ->
                        DiagnosticEventCard(
                            event = event,
                            keySeed = index,
                            includeDate = sourceMode == DiagnosticLogSource.DISK_HISTORY,
                            activeSearchQuery = searchQuery,
                            onFilterByOpId = { opId ->
                                searchQuery = opId
                                minLevelFilter = DiagnosticLevel.TRACE
                                stageFilter = null
                            },
                            onCopy = {
                                val copied = onCopyEvent(DiagnosticRecorder.formatEventForClipboard(event))
                                scope.launch {
                                    snackbarHostState.showSnackbar(
                                        resources.getString(
                                            if (copied) {
                                                R.string.diagnostics_event_copied
                                            } else {
                                                R.string.history_copy_text_failed
                                            },
                                        ),
                                    )
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { Text(stringResource(R.string.diagnostics_clear_title)) },
            text = { Text(stringResource(R.string.diagnostics_clear_message)) },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearDialog = false
                        scope.launch {
                            withContext(Dispatchers.IO) { recorder.clear() }
                            persistedHistory = null
                            refreshTick++
                        }
                    },
                ) {
                    Text(stringResource(R.string.common_clear))
                }
            },
        )
    }
}

@Composable
private fun StatsSummaryCard(
    stats: DiagnosticStats,
    startupMetrics: StartupMetrics,
    diskHistory: PersistedEventHistory?,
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
            Text(
                text = stringResource(R.string.diagnostics_cold_start_label, firstFrame),
                style = MaterialTheme.typography.titleSmall,
            )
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
                    diskHistory.events.count { it.stage == DiagnosticStage.CRASH }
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
private fun DiagnosticEventCard(
    event: DiagnosticEvent,
    keySeed: Int,
    includeDate: Boolean,
    activeSearchQuery: String,
    onFilterByOpId: (String) -> Unit,
    onCopy: () -> Unit,
) {
    var expanded by remember(event.tsEpochMs, event.event, keySeed) { mutableStateOf(false) }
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
                event.deviceId?.let { add("dev=$it") }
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
                if (event.fields.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(4.dp))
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
                            onClick = { onFilterByOpId(eventSessionId) },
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
                            onClick = { onFilterByOpId(eventOpId) },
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

private fun emitSelfCheckTrace(recorder: DiagnosticRecorder) {
    val trace = recorder.startOperation(
        stage = DiagnosticStage.PROTOCOL,
        event = "self_check.start",
        fields = mapOf(
            "secretKeyHex" to "00112233445566778899aabbccddeeff",
            "mode" to "diagnostics_probe",
        ),
    )
    trace.complete(
        event = "self_check.complete",
        fields = mapOf("result" to "ok"),
    )
}

private val TIME_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault())

private val DATE_TIME_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS").withZone(ZoneId.systemDefault())

private fun formatTimestamp(epochMs: Long, includeDate: Boolean): String =
    (if (includeDate) DATE_TIME_FORMATTER else TIME_FORMATTER).format(Instant.ofEpochMilli(epochMs))

private fun formatByteCount(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> "${bytes / 1024L} KB"
    else -> String.format(Locale.US, "%.2f MB", bytes.toDouble() / (1024.0 * 1024.0))
}
