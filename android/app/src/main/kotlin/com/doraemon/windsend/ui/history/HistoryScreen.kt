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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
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
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.runtime.AppUiSettings
import com.doraemon.windsend.ui.home.ActionFeedback
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth
import com.doraemon.windsend.ui.layout.withoutBottom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(
    repository: TransferHistoryRepository,
    incomingOpId: String?,
    onIncomingHandled: () -> Unit,
    settings: AppUiSettings,
    devices: List<DeviceProfile>,
    nextDiagnosticOpId: () -> String,
    onRecordActionFailure: (deviceId: String, opId: String, err: Throwable) -> Unit,
    onRecordLoadFailure: (err: Throwable) -> Unit,
    onCopyText: (String) -> Boolean,
    onCopyImage: suspend (uri: Uri, fileName: String, mimeType: String) -> Boolean,
    onSendTextToDevice: suspend (deviceId: String, text: String) -> Unit,
    onUploadFilesToDevice: (deviceId: String, uris: List<Uri>, uriAccess: HistoryUriAccess) -> Unit,
    onPostFeedback: (ActionFeedback) -> Unit,
    onOpenDiagnostics: (String) -> Unit,
    onBack: () -> Unit,
) {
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

    var showCleanupDialog by remember { mutableStateOf(false) }
    var showClearDialog by remember { mutableStateOf(false) }
    var detailEntry by remember { mutableStateOf<TransferHistoryEntry?>(null) }
    var previewImageItem by remember { mutableStateOf<HistoryFileItem?>(null) }
    var deletingEntry by remember { mutableStateOf<TransferHistoryEntry?>(null) }
    var resendingEntry by remember { mutableStateOf<TransferHistoryEntry?>(null) }

    var modalFeedbackSeq by remember { mutableLongStateOf(0L) }
    var detailModalFeedback by remember { mutableStateOf<InlineModalFeedback?>(null) }
    var previewModalFeedback by remember { mutableStateOf<InlineModalFeedback?>(null) }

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

    // A notification identifies a specific incoming record. Never substitute a
    // newer clipboard entry when retention or a manual deletion removed it.
    LaunchedEffect(incomingOpId) {
        val opId = incomingOpId ?: return@LaunchedEffect
        previewImageItem = null
        detailModalFeedback = null
        detailEntry = null
        try {
            detailEntry = repository.incomingResult(opId)
            if (detailEntry == null) postToastMessage(resources.getString(R.string.history_result_missing), true)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            onRecordLoadFailure(error)
            postToastMessage(resources.getString(R.string.history_load_failed_toast), true)
        }
        onIncomingHandled()
    }

    fun postDetailFeedback(message: String, isError: Boolean = false) {
        modalFeedbackSeq += 1L
        detailModalFeedback = InlineModalFeedback(id = modalFeedbackSeq, message = message, isError = isError)
    }

    fun postPreviewFeedback(message: String, isError: Boolean = false) {
        modalFeedbackSeq += 1L
        previewModalFeedback = InlineModalFeedback(id = modalFeedbackSeq, message = message, isError = isError)
    }

    val actions = HistoryActionCoordinator(
        context = context,
        resources = resources,
        scope = scope,
        repository = repository,
        settings = settings,
        nextDiagnosticOpId = nextDiagnosticOpId,
        onRecordActionFailure = onRecordActionFailure,
        onCopyText = onCopyText,
        onCopyImage = onCopyImage,
        onSendTextToDevice = onSendTextToDevice,
        onUploadFilesToDevice = onUploadFilesToDevice,
        onPostFeedback = onPostFeedback,
        onOpenImagePreview = { imageItem ->
            previewModalFeedback = null
            previewImageItem = imageItem
        },
        onOpenEntryDetail = { target ->
            detailModalFeedback = null
            detailEntry = target
        },
    )

    fun handleRequestResend(entry: TransferHistoryEntry) {
        if (devices.isEmpty()) {
            postToastMessage(resources.getString(R.string.history_resend_no_devices), isError = true)
            return
        }
        resendingEntry = entry
    }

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
            detailEntry?.let { open ->
                val updated = page.items.firstOrNull { it.id == open.id }
                    ?: repository.getEntryById(open.id)
                if (updated == null) detailModalFeedback = null
                detailEntry = updated
            }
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
                onRequestCleanup = { showCleanupDialog = true },
                onRequestClear = { showClearDialog = true },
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
                                        onOpenDetail = {
                                            detailModalFeedback = null
                                            detailEntry = it
                                        },
                                        onOpenSavedFolder = { actions.openSavedFolder(it, ::postToastMessage) },
                                        onOpenFileItem = { actions.openFileItem(it, ::postToastMessage) },
                                        onShare = { actions.shareEntry(it, ::postToastMessage) },
                                        onResend = ::handleRequestResend,
                                        onTogglePin = { item ->
                                            scope.launch { repository.setPinned(item.id, !item.isPinned) }
                                        },
                                        onRequestDelete = { deletingEntry = it },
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
                                    onOpenDetail = {
                                        detailModalFeedback = null
                                        detailEntry = it
                                    },
                                    onOpenSavedFolder = { actions.openSavedFolder(it, ::postToastMessage) },
                                    onOpenFileItem = { actions.openFileItem(it, ::postToastMessage) },
                                    onShare = { actions.shareEntry(it, ::postToastMessage) },
                                    onResend = ::handleRequestResend,
                                    onTogglePin = { item ->
                                        scope.launch { repository.setPinned(item.id, !item.isPinned) }
                                    },
                                    onRequestDelete = { deletingEntry = it },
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

    detailEntry?.let { entry ->
        HistoryDetailSheet(
            entry = entry,
            peerDisplayName = entry.resolvePeerDisplayName(devicesById),
            inlineFeedback = detailModalFeedback,
            onDismissInlineFeedback = { detailModalFeedback = null },
            onLoadTextContent = repository::loadTextContent,
            onCopyDisplayedText = { content ->
                actions.copyText(content) { message, isError ->
                    if (isError) {
                        postDetailFeedback(message, true)
                    } else {
                        detailModalFeedback = null
                        detailEntry = null
                        postToastMessage(message)
                    }
                }
            },
            onPrimaryAction = { target -> actions.performPrimaryAction(target, ::postDetailFeedback) },
            onOpenFileItem = { item -> actions.openFileItem(item, ::postDetailFeedback) },
            onShare = { target -> actions.shareEntry(target, ::postDetailFeedback) },
            onResend = ::handleRequestResend,
            onTogglePin = { target -> scope.launch { repository.setPinned(target.id, !target.isPinned) } },
            onDelete = { target -> deletingEntry = target },
            onOpenDiagnostics = onOpenDiagnostics,
            onDismiss = {
                detailModalFeedback = null
                detailEntry = null
            },
        )
    }

    previewImageItem?.let { imageFile ->
        HistoryImagePreviewDialog(
            file = imageFile,
            inlineFeedback = previewModalFeedback,
            onDismissInlineFeedback = { previewModalFeedback = null },
            onCopyImage = { actions.copyPreviewImage(imageFile, ::postPreviewFeedback) },
            onShare = { actions.sharePreviewImage(imageFile, ::postPreviewFeedback) },
            onOpenExternally = { actions.openExternalFile(imageFile, ::postPreviewFeedback) },
            onDismiss = {
                previewModalFeedback = null
                previewImageItem = null
            },
        )
    }

    deletingEntry?.let { target ->
        HistoryDeleteConfirmDialog(
            onConfirm = {
                deletingEntry = null
                if (detailEntry?.id == target.id) {
                    detailModalFeedback = null
                    detailEntry = null
                }
                scope.launch { repository.deleteEntry(target.id) }
            },
            onDismiss = { deletingEntry = null },
        )
    }

    resendingEntry?.let { target ->
        val summary = when (target.contentType) {
            HistoryContentType.TEXT -> target.textPreview.orEmpty().take(120)
            HistoryContentType.IMAGE, HistoryContentType.FILE -> target.filesPayload.firstItem?.name
                ?: resources.getString(R.string.history_type_file)
            HistoryContentType.BATCH -> formatBatchSummary(resources, target.filesPayload)
        }
        HistoryResendDeviceDialog(
            devices = devices,
            contentSummary = summary,
            onSelectDevice = { chosen ->
                resendingEntry = null
                actions.resendToDevice(target, chosen, ::postToastMessage)
            },
            onDismiss = { resendingEntry = null },
        )
    }

    if (showCleanupDialog) {
        HistoryCleanupConfirmDialog(
            maxDays = settings.historyMaxDays,
            maxCount = settings.historyMaxCount,
            onConfirm = {
                showCleanupDialog = false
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
            onDismiss = { showCleanupDialog = false },
        )
    }

    if (showClearDialog) {
        HistoryClearConfirmDialog(
            onConfirm = { includePinned ->
                showClearDialog = false
                scope.launch {
                    val cleared = repository.clearHistory(includePinned = includePinned)
                    postToastMessage(
                        resources.getQuantityString(R.plurals.history_clear_result, cleared, cleared),
                    )
                }
            },
            onDismiss = { showClearDialog = false },
        )
    }
}

@Composable
private fun CenteredHistoryItem(
    entry: TransferHistoryEntry,
    peerDisplayName: String,
    onPrimaryAction: (TransferHistoryEntry) -> Unit,
    onOpenDetail: (TransferHistoryEntry) -> Unit,
    onOpenSavedFolder: (TransferHistoryEntry) -> Unit,
    onOpenFileItem: (HistoryFileItem) -> Unit,
    onShare: (TransferHistoryEntry) -> Unit,
    onResend: (TransferHistoryEntry) -> Unit,
    onTogglePin: (TransferHistoryEntry) -> Unit,
    onRequestDelete: (TransferHistoryEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        HistoryItemCard(
            entry = entry,
            peerDisplayName = peerDisplayName,
            onPrimaryAction = onPrimaryAction,
            onOpenDetail = onOpenDetail,
            onOpenSavedFolder = onOpenSavedFolder,
            onOpenFileItem = onOpenFileItem,
            onShare = onShare,
            onResend = onResend,
            onTogglePin = onTogglePin,
            onRequestDelete = onRequestDelete,
            modifier = Modifier.centeredMaxContentWidth(),
        )
    }
}

private const val SEARCH_DEBOUNCE_MS: Long = 250L
private const val LOAD_MORE_PREFETCH_THRESHOLD: Int = 4
