package com.doraemon.windsend.ui.diagnostics

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.doraemon.windsend.R
import com.doraemon.windsend.diagnostics.DiagnosticEvent
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.DiagnosticStats
import com.doraemon.windsend.diagnostics.PersistedEventHistory
import com.doraemon.windsend.platform.ProvideAppClipboard
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.runtime.StartupMetrics
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth
import com.doraemon.windsend.ui.layout.withoutBottom
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(
    recorder: DiagnosticRecorder,
    startupMetrics: StartupMetrics,
    devices: List<DeviceProfile> = emptyList(),
    pendingQuery: String?,
    onQueryConsumed: () -> Unit,
    onBack: () -> Unit,
    onCopyEvent: (String) -> Boolean,
    onExportBundle: suspend () -> Result<Unit>,
    onExportFilteredBundle: suspend (
        events: List<DiagnosticEvent>,
        filterSummary: String,
        deviceNamesById: Map<String, String>,
    ) -> Result<Unit>,
) = ProvideAppClipboard {
    val layoutDirection = LocalLayoutDirection.current
    val resources = LocalResources.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val deviceNamesById = remember(devices) {
        devices.associate { it.id to it.name }
    }

    var refreshTick by remember { mutableIntStateOf(0) }
    var liveTailEnabled by rememberSaveable { mutableStateOf(true) }
    var sourceMode by rememberSaveable { mutableStateOf(DiagnosticLogSource.CURRENT_SESSION) }
    var searchQuery by rememberSaveable { mutableStateOf(pendingQuery.orEmpty()) }
    var minLevelFilter by rememberSaveable { mutableStateOf(DiagnosticLevel.TRACE) }
    var stageFilter by rememberSaveable { mutableStateOf<DiagnosticStage?>(null) }
    var showClearDialog by remember { mutableStateOf(false) }
    var showExportMenu by remember { mutableStateOf(false) }

    // Returning from history restores the user's filters. Only a new request may reset them.
    LaunchedEffect(pendingQuery) {
        val query = pendingQuery ?: return@LaunchedEffect
        showClearDialog = false
        showExportMenu = false
        searchQuery = query
        minLevelFilter = DiagnosticLevel.TRACE
        stageFilter = null
        sourceMode = resolveInitialDiagnosticSource(
            initialQuery = query,
            currentSessionEvents = recorder.recentEvents(),
            deviceNameResolver = deviceNamesById::get,
        )
        refreshTick++
        onQueryConsumed()
    }

    // Event-driven Live Tail: zero wakeups when idle, <=4 refreshes/sec under transfer bursts,
    // and automatically detached while backgrounded or viewing Disk History.
    LaunchedEffect(recorder, lifecycleOwner, liveTailEnabled, sourceMode) {
        if (!liveTailEnabled || sourceMode != DiagnosticLogSource.CURRENT_SESSION) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val signals = Channel<Unit>(Channel.CONFLATED)
            val registration = recorder.addChangeListener { signals.trySend(Unit) }
            try {
                refreshTick++
                for (signal in signals) {
                    refreshTick++
                    delay(LIVE_TAIL_COALESCE_MS)
                }
            } finally {
                registration.close()
                signals.close()
            }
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
    val filteredChronological = remember(rawEvents, searchQuery, minLevelFilter, stageFilter, deviceNamesById) {
        DiagnosticRecorder.filterEvents(
            events = rawEvents,
            minLevel = minLevelFilter,
            stage = stageFilter,
            query = searchQuery,
            deviceNameResolver = deviceNamesById::get,
        )
    }
    val eventRows = remember(filteredChronological) {
        buildStableEventRowsReversed(filteredChronological)
    }
    val filtersActive = hasActiveDiagnosticFilters(searchQuery, minLevelFilter, stageFilter)

    fun showImmediateSnackbar(message: String) {
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(message)
        }
    }

    fun copyVisibleEvents() {
        val result = formatEventsForClipboard(
            chronologicalEvents = filteredChronological,
            deviceNamesById = deviceNamesById,
        )
        val message = when (result) {
            FormattedTraceClipboardResult.Empty -> null
            FormattedTraceClipboardResult.TooLarge -> resources.getString(R.string.diagnostics_copy_too_large)
            is FormattedTraceClipboardResult.Ready -> {
                if (onCopyEvent(result.text)) {
                    resources.getQuantityString(
                        R.plurals.diagnostics_filtered_copied,
                        result.eventCount,
                        result.eventCount,
                    )
                } else {
                    resources.getString(R.string.history_copy_text_failed)
                }
            }
        }
        if (message != null) {
            showImmediateSnackbar(message)
        }
    }

    fun exportFilteredEvents() {
        if (filteredChronological.isEmpty()) return
        val snapshot = filteredChronological.toList()
        val summary = buildFilterSummary(
            sourceMode = sourceMode,
            searchQuery = searchQuery,
            minLevel = minLevelFilter,
            stageFilter = stageFilter,
        )
        scope.launch {
            val result = onExportFilteredBundle(snapshot, summary, deviceNamesById)
            result.onFailure { err ->
                showImmediateSnackbar(
                    resources.getString(
                        R.string.diagnostics_export_failed,
                        UserErrorMessageMapper.formatThrowable(resources, err),
                    ),
                )
            }
        }
    }

    fun resetFilters() {
        searchQuery = ""
        minLevelFilter = DiagnosticLevel.TRACE
        stageFilter = null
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
                            showImmediateSnackbar(
                                resources.getString(R.string.diagnostics_self_check_recorded),
                            )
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
                    Box {
                        IconButton(onClick = { showExportMenu = true }) {
                            Icon(
                                Icons.Outlined.Share,
                                contentDescription = stringResource(R.string.diagnostics_export),
                            )
                        }
                        DropdownMenu(
                            expanded = showExportMenu,
                            onDismissRequest = { showExportMenu = false },
                        ) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        stringResource(
                                            R.string.diagnostics_menu_copy_visible,
                                            filteredChronological.size,
                                        ),
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_content_copy),
                                        contentDescription = null,
                                    )
                                },
                                enabled = filteredChronological.isNotEmpty(),
                                onClick = {
                                    showExportMenu = false
                                    copyVisibleEvents()
                                },
                            )
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        stringResource(
                                            if (filtersActive) {
                                                R.string.diagnostics_menu_export_filtered
                                            } else {
                                                R.string.diagnostics_menu_export_visible
                                            },
                                            filteredChronological.size,
                                        ),
                                    )
                                },
                                leadingIcon = {
                                    Icon(Icons.Outlined.Share, contentDescription = null)
                                },
                                enabled = filteredChronological.isNotEmpty(),
                                onClick = {
                                    showExportMenu = false
                                    exportFilteredEvents()
                                },
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.diagnostics_menu_export_full)) },
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_description),
                                        contentDescription = null,
                                    )
                                },
                                onClick = {
                                    showExportMenu = false
                                    scope.launch {
                                        val result = onExportBundle()
                                        result.onFailure { err ->
                                            showImmediateSnackbar(
                                                resources.getString(
                                                    R.string.diagnostics_export_failed,
                                                    UserErrorMessageMapper.formatThrowable(resources, err),
                                                ),
                                            )
                                        }
                                    }
                                },
                            )
                        }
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
                    showLiveTailToggle = sourceMode == DiagnosticLogSource.CURRENT_SESSION,
                    liveTailEnabled = liveTailEnabled,
                    onToggleLiveTail = { liveTailEnabled = !liveTailEnabled },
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
                    placeholder = {
                        Text(
                            text = stringResource(R.string.diagnostics_search_placeholder),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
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

                if (filtersActive) {
                    FilteredActionsStrip(
                        matchedCount = filteredChronological.size,
                        totalCount = rawEvents.size,
                        onCopyFiltered = ::copyVisibleEvents,
                        onExportFiltered = ::exportFilteredEvents,
                        onResetFilters = ::resetFilters,
                    )
                }

                if (eventRows.isEmpty() && !isLoadingDisk) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(
                                if (filtersActive) {
                                    R.string.diagnostics_filtered_empty_title
                                } else {
                                    R.string.diagnostics_empty_title
                                },
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(bottom = 16.dp + innerPadding.calculateBottomPadding()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(items = eventRows, key = { it.key }) { row ->
                            DiagnosticEventCard(
                                itemKey = row.key,
                                event = row.event,
                                includeDate = sourceMode == DiagnosticLogSource.DISK_HISTORY,
                                deviceNamesById = deviceNamesById,
                                activeSearchQuery = searchQuery,
                                onFilterByQuery = { query ->
                                    searchQuery = query
                                    minLevelFilter = DiagnosticLevel.TRACE
                                    stageFilter = null
                                },
                                onCopy = {
                                    val formatted = DiagnosticRecorder.formatEventForClipboard(
                                        event = row.event,
                                        deviceNameResolver = deviceNamesById::get,
                                    )
                                    val copied = onCopyEvent(formatted)
                                    showImmediateSnackbar(
                                        resources.getString(
                                            if (copied) {
                                                R.string.diagnostics_event_copied
                                            } else {
                                                R.string.history_copy_text_failed
                                            },
                                        ),
                                    )
                                },
                            )
                        }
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

private const val LIVE_TAIL_COALESCE_MS: Long = 250L
