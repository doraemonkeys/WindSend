package com.doraemon.windsend.ui.history

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.history.HistoryContentType
import com.doraemon.windsend.history.HistoryDateGrouper
import com.doraemon.windsend.history.HistoryDirectionFilter
import com.doraemon.windsend.history.HistoryFileItem
import com.doraemon.windsend.history.HistoryPeerOption
import com.doraemon.windsend.history.HistoryRetentionPolicy
import com.doraemon.windsend.history.HistoryTabFilter
import com.doraemon.windsend.history.HistoryUriAccess
import com.doraemon.windsend.history.TransferHistoryEntry
import com.doraemon.windsend.history.TransferHistoryRepository
import com.doraemon.windsend.platform.ProvideAppClipboard
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import com.doraemon.windsend.runtime.AppUiSettings
import com.doraemon.windsend.transfer.DownloadClipboardResult
import com.doraemon.windsend.ui.feedback.ActionFeedback
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth
import com.doraemon.windsend.ui.layout.withoutBottom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HistoryScreen(
    repository: TransferHistoryRepository,
    diagnostics: DiagnosticRecorder,
    isCurrentRoute: Boolean,
    incomingOpId: String?,
    onIncomingRequestConsumed: () -> Unit,
    settings: AppUiSettings,
    devices: List<DeviceProfile>,
    onRecordActionFailure: (deviceId: String, opId: String, err: Throwable) -> Unit,
    onRecordLoadFailure: (err: Throwable) -> Unit,
    onIncomingCopied: (String) -> Unit,
    onCopyDownload: suspend (String, SavedDownloadItem) -> DownloadClipboardResult?,
    onCopyText: (String) -> Boolean,
    onCopyImage: suspend (uri: Uri, fileName: String, mimeType: String) -> Boolean,
    onSendTextToDevice: suspend (deviceId: String, text: String) -> Unit,
    onUploadFilesToDevice: (deviceId: String, uris: List<Uri>, uriAccess: HistoryUriAccess) -> Unit,
    onPostFeedback: (ActionFeedback) -> Unit,
    onOpenDiagnostics: (String) -> Unit,
    onBack: () -> Unit,
) = ProvideAppClipboard {
    val context = LocalContext.current
    val layoutDirection = LocalLayoutDirection.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val searchFocusRequester = remember { FocusRequester() }

    val devicesById = remember(devices) { devices.associateBy { it.id } }
    val changeVersion by repository.changeVersion.collectAsState()

    // Persist active filters across configuration changes and Diagnostics round-trips.
    var selectedTab by rememberSaveable { mutableStateOf(HistoryTabFilter.ALL) }
    var directionFilter by rememberSaveable { mutableStateOf(HistoryDirectionFilter.ALL) }
    var peerFilterId by rememberSaveable { mutableStateOf<String?>(null) }
    var searchActive by rememberSaveable { mutableStateOf(false) }
    var rawSearchQuery by rememberSaveable { mutableStateOf("") }
    var debouncedSearchQuery by rememberSaveable { mutableStateOf("") }
    var pinnedExpanded by rememberSaveable { mutableStateOf(true) }

    var entries by remember { mutableStateOf<List<TransferHistoryEntry>>(emptyList()) }
    var distinctPeers by remember { mutableStateOf<List<HistoryPeerOption>>(emptyList()) }
    var hasMore by remember { mutableStateOf(false) }
    var isInitialLoading by remember { mutableStateOf(true) }
    var initialLoadCompleted by remember { mutableStateOf(false) }
    var loadFailed by remember { mutableStateOf(false) }
    var isRefreshing by remember { mutableStateOf(false) }
    var isLoadingMore by remember { mutableStateOf(false) }
    var manualRefreshTick by remember { mutableIntStateOf(0) }
    var retryTick by remember { mutableIntStateOf(0) }

    val interactions = rememberSaveable(saver = HistoryInteractions.saver(diagnostics)) {
        HistoryInteractions(diagnostics)
    }

    val currentFilter = HistoryFilterState(
        tab = selectedTab,
        direction = directionFilter,
        peerDeviceId = peerFilterId,
        searchQuery = debouncedSearchQuery,
    )
    var lastFilter by remember { mutableStateOf(currentFilter) }
    var lastManualRefreshTick by remember { mutableIntStateOf(0) }

    fun postToastMessage(message: String, isError: Boolean = false) {
        onPostFeedback(ActionFeedback(id = 0L, message = message, isError = isError))
    }

    val actions = HistoryActionCoordinator(
        context = context,
        resources = resources,
        scope = scope,
        repository = repository,
        settings = settings,
        nextDiagnosticOpId = diagnostics::nextOperationId,
        onRecordActionFailure = onRecordActionFailure,
        onIncomingCopied = onIncomingCopied,
        onCopyDownload = onCopyDownload,
        onCopyText = onCopyText,
        onCopyImage = onCopyImage,
        onSendTextToDevice = onSendTextToDevice,
        onUploadFilesToDevice = onUploadFilesToDevice,
        onPostFeedback = onPostFeedback,
        onOpenImagePreview = interactions::preview,
        onOpenEntryDetail = interactions::openFromList,
    )

    BackHandler(enabled = searchActive) {
        searchActive = false
        rawSearchQuery = ""
        debouncedSearchQuery = ""
    }

    LaunchedEffect(searchActive) {
        if (searchActive) {
            runCatching { searchFocusRequester.requestFocus() }
        }
    }

    LaunchedEffect(rawSearchQuery) {
        if (rawSearchQuery.isBlank()) {
            debouncedSearchQuery = ""
        } else {
            delay(SEARCH_DEBOUNCE_MS)
            debouncedSearchQuery = rawSearchQuery.trim()
        }
    }

    // Keep cold start strictly zero-SQLite while still expiring stale unpinned entries
    // when read-only users revisit History without writing new transfers.
    LaunchedEffect(repository) {
        repository.scheduleOpenCleanupAsync()
    }

    LaunchedEffect(currentFilter, changeVersion, manualRefreshTick, retryTick) {
        val trigger = HistoryReloadPlanner.classifyTrigger(
            isInitialLoad = !initialLoadCompleted,
            previousFilter = lastFilter,
            currentFilter = currentFilter,
            previousManualRefreshTick = lastManualRefreshTick,
            currentManualRefreshTick = manualRefreshTick,
        )
        lastManualRefreshTick = manualRefreshTick
        if (HistoryReloadPlanner.shouldShowPullSpinner(trigger)) {
            isRefreshing = true
        }
        val fetchLimit = HistoryReloadPlanner.computeFetchLimit(trigger, entries.size)
        val detailAtStart = interactions.detail
        try {
            val peers = repository.getDistinctPeers()
            distinctPeers = peers
            val reconciledPeerId = HistoryReloadPlanner.reconcilePeerFilter(currentFilter.peerDeviceId, peers)
            val effectiveFilter = if (reconciledPeerId != currentFilter.peerDeviceId) {
                peerFilterId = reconciledPeerId
                currentFilter.copy(peerDeviceId = reconciledPeerId)
            } else {
                currentFilter
            }
            lastFilter = effectiveFilter

            val page = repository.queryPage(effectiveFilter.toQuery(offset = 0, limit = fetchLimit))
            entries = page.items
            hasMore = page.hasMore
            loadFailed = false
            initialLoadCompleted = true
            if (trigger == HistoryLoadTrigger.FILTER_CHANGE && listState.firstVisibleItemIndex > 0) {
                listState.scrollToItem(0)
            }
            interactions.refreshDetail(detailAtStart, page.items, repository::getEntryById)
        } catch (err: CancellationException) {
            throw err
        } catch (err: Throwable) {
            onRecordLoadFailure(err)
            if (entries.isEmpty()) {
                loadFailed = true
            } else {
                postToastMessage(resources.getString(R.string.history_load_failed_toast), isError = true)
            }
        } finally {
            isInitialLoading = false
            isRefreshing = false
            isLoadingMore = false
        }
    }

    val shouldLoadMore by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val total = info.totalItemsCount
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            total > 0 && lastVisible >= total - LOAD_MORE_PREFETCH_THRESHOLD
        }
    }

    LaunchedEffect(shouldLoadMore, hasMore, isLoadingMore, isInitialLoading, entries.size) {
        if (!shouldLoadMore || !hasMore || isLoadingMore || isInitialLoading) return@LaunchedEffect
        isLoadingMore = true
        try {
            val nextPage = repository.queryPage(currentFilter.toQuery(offset = entries.size))
            val existingIds = entries.mapTo(HashSet(entries.size)) { it.id }
            val appended = nextPage.items.filterNot { it.id in existingIds }
            entries = entries + appended
            hasMore = nextPage.hasMore
        } catch (err: CancellationException) {
            throw err
        } catch (err: Throwable) {
            onRecordLoadFailure(err)
            postToastMessage(resources.getString(R.string.history_load_failed_toast), isError = true)
        } finally {
            isLoadingMore = false
        }
    }

    val pinnedEntries = remember(entries) { entries.filter { it.isPinned } }
    val unpinnedSections = remember(entries) {
        HistoryDateGrouper.group(entries.filterNot { it.isPinned })
    }

    Scaffold(
        topBar = {
            HistoryTopBar(
                interactions = interactions,
                searchActive = searchActive,
                rawSearchQuery = rawSearchQuery,
                searchFocusRequester = searchFocusRequester,
                onSearchQueryChange = { next ->
                    rawSearchQuery = next
                    if (next.isEmpty()) debouncedSearchQuery = ""
                },
                onEnterSearch = { searchActive = true },
                onExitSearch = {
                    searchActive = false
                    rawSearchQuery = ""
                    debouncedSearchQuery = ""
                },
                onBack = onBack,
                onRequestCleanup = { interactions.show(HistoryInteraction.Cleanup()) },
                onRequestClear = { interactions.show(HistoryInteraction.Clear()) },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding.withoutBottom(layoutDirection)),
        ) {
            PrimaryTabRow(selectedTabIndex = selectedTab.ordinal) {
                HistoryTabFilter.entries.forEach { tab ->
                    val labelRes = when (tab) {
                        HistoryTabFilter.ALL -> R.string.history_tab_all
                        HistoryTabFilter.TEXT -> R.string.history_tab_text
                        HistoryTabFilter.FILES -> R.string.history_tab_files
                    }
                    Tab(
                        selected = selectedTab == tab,
                        onClick = { selectedTab = tab },
                        text = { Text(stringResource(labelRes)) },
                    )
                }
            }

            HistoryFilterBar(
                interactions = interactions,
                directionFilter = directionFilter,
                peerFilterId = peerFilterId,
                distinctPeers = distinctPeers,
                devicesById = devicesById,
                onDirectionFilterChange = { directionFilter = it },
                onPeerFilterChange = { peerFilterId = it },
                onResetBarFilters = {
                    directionFilter = HistoryDirectionFilter.ALL
                    peerFilterId = null
                },
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

            when {
                isInitialLoading -> Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }

                loadFailed && entries.isEmpty() -> HistoryErrorCanvas(
                    onRetry = {
                        loadFailed = false
                        isInitialLoading = true
                        initialLoadCompleted = false
                        retryTick++
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(bottom = innerPadding.calculateBottomPadding()),
                )

                entries.isEmpty() -> HistoryEmptyCanvas(
                    filtered = currentFilter.hasActiveFilter,
                    onResetFilters = {
                        selectedTab = HistoryTabFilter.ALL
                        directionFilter = HistoryDirectionFilter.ALL
                        peerFilterId = null
                        rawSearchQuery = ""
                        debouncedSearchQuery = ""
                        searchActive = false
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(bottom = innerPadding.calculateBottomPadding()),
                )

                else -> PullToRefreshBox(
                    isRefreshing = isRefreshing,
                    onRefresh = { manualRefreshTick++ },
                    modifier = Modifier.weight(1f),
                ) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = 12.dp,
                            end = 12.dp,
                            top = 8.dp,
                            bottom = 24.dp + innerPadding.calculateBottomPadding(),
                        ),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (pinnedEntries.isNotEmpty()) {
                            item(key = "section_pinned_header") {
                                PinnedSectionHeader(
                                    count = pinnedEntries.size,
                                    expanded = pinnedExpanded,
                                    onToggle = { pinnedExpanded = !pinnedExpanded },
                                    modifier = Modifier.animateItem(),
                                )
                            }
                            if (pinnedExpanded) {
                                // Share a single key namespace across pinned and unpinned sections
                                // so Compose animates cards smoothly across sections on pin/unpin.
                                items(items = pinnedEntries, key = { "entry_${it.id}" }) { entry ->
                                    CenteredHistoryItem(
                                        entry = entry,
                                        peerDisplayName = entry.resolvePeerDisplayName(devicesById),
                                        onPrimaryAction = { actions.performPrimaryAction(it, ::postToastMessage) },
                                        interactions = interactions,
                                        onOpenSavedFolder = { actions.openSavedFolder(it, ::postToastMessage) },
                                        onOpenFileItem = { actions.openFileItem(it, ::postToastMessage) },
                                        onShare = { actions.shareEntry(it, ::postToastMessage) },
                                        onTogglePin = { item ->
                                            scope.launch { repository.setPinned(item.id, !item.isPinned) }
                                        },
                                        modifier = Modifier.animateItem(),
                                    )
                                }
                            }
                        }

                        unpinnedSections.forEach { section ->
                            item(key = "date_${section.bucket}") {
                                DateSectionHeader(
                                    title = formatHistoryDateBucket(resources, section.bucket),
                                    modifier = Modifier.animateItem(),
                                )
                            }
                            items(items = section.items, key = { "entry_${it.id}" }) { entry ->
                                CenteredHistoryItem(
                                    entry = entry,
                                    peerDisplayName = entry.resolvePeerDisplayName(devicesById),
                                    onPrimaryAction = { actions.performPrimaryAction(it, ::postToastMessage) },
                                    interactions = interactions,
                                    onOpenSavedFolder = { actions.openSavedFolder(it, ::postToastMessage) },
                                    onOpenFileItem = { actions.openFileItem(it, ::postToastMessage) },
                                    onShare = { actions.shareEntry(it, ::postToastMessage) },
                                    onTogglePin = { item ->
                                        scope.launch { repository.setPinned(item.id, !item.isPinned) }
                                    },
                                    modifier = Modifier.animateItem(),
                                )
                            }
                        }

                        if (isLoadingMore) {
                            item(key = "loading_more") {
                                Box(
                                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.5.dp)
                                }
                            }
                        } else if (!hasMore && entries.isNotEmpty()) {
                            item(key = "end_of_list") {
                                Box(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = stringResource(R.string.history_end_of_list),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // AnimatedContent retains outgoing screens. Transfer the intent to the page before any
    // suspension, so a late SQLite result never needs to write to navigation state.
    if (!isCurrentRoute) {
        SideEffect { interactions.show(HistoryInteraction.Browsing) }
        return@ProvideAppClipboard
    }
    if (incomingOpId != null) {
        SideEffect {
            interactions.show(HistoryInteraction.Lookup.Incoming(incomingOpId))
            onIncomingRequestConsumed()
        }
        return@ProvideAppClipboard
    }

    // The same sheet owns the loaded body, scroll position and selection beneath any child window.
    val detail = interactions.detail
    val detailFeedback = remember(detail) { HistoryModalFeedback() }
    if (detail != null) {
        key(detail) {
            val entry = detail.entry

            fun withActiveDetail(action: (TransferHistoryEntry) -> Unit) {
                if (interactions.current === detail) action(detail.entry)
            }

            val detailScope = rememberCoroutineScope()
            HistoryDetailSheet(
                entry = entry,
                onCopyDownload = { target ->
                    withActiveDetail {
                        detailScope.launch {
                            actions.copyDownload(target) { message, error ->
                                if (interactions.current === detail) detailFeedback.post(message, error)
                            }
                        }
                    }
                },
                peerDisplayName = entry.resolvePeerDisplayName(devicesById),
                inlineFeedback = detailFeedback.current,
                onDismissInlineFeedback = detailFeedback::dismiss,
                onLoadTextContent = repository::loadTextContent,
                onCopyDisplayedText = { content ->
                    if (interactions.current !== detail) return@HistoryDetailSheet
                    actions.copyText(entry, content) { message, isError ->
                        if (isError) {
                            detailFeedback.post(message, true)
                        } else if (interactions.dismiss(detail)) {
                            postToastMessage(message)
                        }
                    }
                },
                onPrimaryAction = { withActiveDetail { actions.performPrimaryAction(it, detailFeedback::post) } },
                onOpenFileItem = { item -> withActiveDetail { actions.openFileItem(item, detailFeedback::post) } },
                onShare = { withActiveDetail { actions.shareEntry(it, detailFeedback::post) } },
                onResend = { interactions.show(HistoryInteraction.Resend(detail)) },
                onTogglePin = {
                    withActiveDetail { target -> scope.launch { repository.setPinned(target.id, !target.isPinned) } }
                },
                onDelete = { interactions.show(HistoryInteraction.Delete(detail)) },
                onOpenDiagnostics = { opId ->
                    if (interactions.dismiss(detail)) onOpenDiagnostics(opId)
                },
                onDismiss = { interactions.dismiss(detail) },
            )
        }
    }

    when (val modal = interactions.current) {
        HistoryInteraction.Browsing, is HistoryInteraction.Detail, is HistoryInteraction.Menu -> Unit
        is HistoryInteraction.Lookup -> LaunchedEffect(modal) {
            interactions.resolve(
                request = modal,
                incoming = repository::incomingResult,
                byId = repository::getEntryById,
                onMissing = { postToastMessage(resources.getString(R.string.history_result_missing), true) },
                onFailure = { error ->
                    onRecordLoadFailure(error)
                    postToastMessage(resources.getString(R.string.history_load_failed_toast), true)
                },
            )
        }

        is HistoryInteraction.Preview -> key(modal) {
            val feedback = remember { HistoryModalFeedback() }
            HistoryImagePreviewDialog(
                file = modal.file,
                inlineFeedback = feedback.current,
                onDismissInlineFeedback = feedback::dismiss,
                onCopyImage = { actions.copyPreviewImage(modal, feedback::post) },
                onShare = { actions.sharePreviewImage(modal.file, feedback::post) },
                onOpenExternally = { actions.openExternalFile(modal.file, feedback::post) },
                onDismiss = { interactions.dismiss(modal) },
            )
        }

        is HistoryInteraction.Delete -> key(modal) {
            HistoryDeleteConfirmDialog(
                onConfirm = {
                    interactions.confirm(modal) { entry -> scope.launch { repository.deleteEntry(entry.id) } }
                },
                onDismiss = { interactions.dismiss(modal) },
            )
        }

        // Devices can also disappear while the picker is already open.
        is HistoryInteraction.Resend -> if (devices.isEmpty()) {
            SideEffect {
                if (interactions.dismiss(modal)) {
                    val message = resources.getString(R.string.history_resend_no_devices)
                    if (modal.parent != null) detailFeedback.post(message, true) else postToastMessage(message, true)
                }
            }
        } else key(modal) {
            val summary = when (modal.entry.contentType) {
                HistoryContentType.TEXT -> modal.entry.textPreview.orEmpty().take(RESEND_SUMMARY_LENGTH)
                HistoryContentType.IMAGE, HistoryContentType.FILE -> modal.entry.filesPayload.firstItem?.name
                    ?: resources.getString(R.string.history_type_file)
                HistoryContentType.BATCH -> formatBatchSummary(resources, modal.entry.filesPayload)
            }
            HistoryResendDeviceDialog(
                devices = devices,
                contentSummary = summary,
                onSelectDevice = { chosen ->
                    interactions.confirm(modal) { entry -> actions.resendToDevice(entry, chosen, ::postToastMessage) }
                },
                onDismiss = { interactions.dismiss(modal) },
            )
        }

        is HistoryInteraction.Cleanup -> {
            HistoryCleanupConfirmDialog(
                maxDays = settings.historyMaxDays,
                maxCount = settings.historyMaxCount,
                onConfirm = {
                    if (!interactions.dismiss(modal)) return@HistoryCleanupConfirmDialog
                    scope.launch {
                        val summary = repository.runCleanup(
                            policy = HistoryRetentionPolicy(
                                maxDays = settings.historyMaxDays,
                                maxCount = settings.historyMaxCount,
                            ),
                            sweepOrphans = true,
                        )
                        val msg = if (summary.totalDeletedRecords > 0) {
                            resources.getQuantityString(
                                R.plurals.history_cleanup_result,
                                summary.totalDeletedRecords,
                                summary.totalDeletedRecords,
                            )
                        } else {
                            resources.getString(R.string.history_cleanup_nothing)
                        }
                        postToastMessage(msg)
                    }
                },
                onDismiss = { interactions.dismiss(modal) },
            )
        }

        is HistoryInteraction.Clear -> {
            HistoryClearConfirmDialog(
                onConfirm = { includePinned ->
                    if (!interactions.dismiss(modal)) return@HistoryClearConfirmDialog
                    scope.launch {
                        val cleared = repository.clearHistory(includePinned = includePinned)
                        postToastMessage(
                            resources.getQuantityString(R.plurals.history_clear_result, cleared, cleared),
                        )
                    }
                },
                onDismiss = { interactions.dismiss(modal) },
            )
        }
    }
}

// Async file actions may finish after the modal closes. Their feedback stays with that window.
private class HistoryModalFeedback {
    private var sequence = 0L
    var current by mutableStateOf<InlineModalFeedback?>(null)
        private set

    fun post(message: String, isError: Boolean) {
        current = InlineModalFeedback(++sequence, message, isError)
    }

    fun dismiss() {
        current = null
    }
}

@Composable
private fun CenteredHistoryItem(
    entry: TransferHistoryEntry,
    peerDisplayName: String,
    onPrimaryAction: (TransferHistoryEntry) -> Unit,
    interactions: HistoryInteractions,
    onOpenSavedFolder: (TransferHistoryEntry) -> Unit,
    onOpenFileItem: (HistoryFileItem) -> Unit,
    onShare: (TransferHistoryEntry) -> Unit,
    onTogglePin: (TransferHistoryEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        HistoryItemCard(
            entry = entry,
            peerDisplayName = peerDisplayName,
            onPrimaryAction = onPrimaryAction,
            onOpenDetail = interactions::openFromList,
            onOpenFileItem = onOpenFileItem,
            trailingControls = {
                CardTrailingControls(
                    entry = entry,
                    interactions = interactions,
                    onOpenDetail = { interactions.openFromList(entry) },
                    onPrimaryAction = { onPrimaryAction(entry) },
                    onOpenSavedFolder = { onOpenSavedFolder(entry) },
                    onShare = { onShare(entry) },
                    onResend = { interactions.show(HistoryInteraction.Resend(HistoryEntrySource.Row(entry))) },
                    onTogglePin = { onTogglePin(entry) },
                    onRequestDelete = { interactions.show(HistoryInteraction.Delete(HistoryEntrySource.Row(entry))) },
                )
            },
            modifier = Modifier.centeredMaxContentWidth(),
        )
    }
}

private const val SEARCH_DEBOUNCE_MS: Long = 250L
private const val LOAD_MORE_PREFETCH_THRESHOLD: Int = 4
private const val RESEND_SUMMARY_LENGTH = 120
