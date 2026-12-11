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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.doraemon.windsend.R
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.history.HistoryContentType
import com.doraemon.windsend.history.HistoryDateGrouper
import com.doraemon.windsend.history.HistoryDirectionFilter
import com.doraemon.windsend.history.HistoryFileItem
import com.doraemon.windsend.history.HistoryPeerOption
import com.doraemon.windsend.history.HistoryQuery
import com.doraemon.windsend.history.HistoryRetentionPolicy
import com.doraemon.windsend.history.HistoryTabFilter
import com.doraemon.windsend.history.HistoryUriAccess
import com.doraemon.windsend.history.TransferHistoryEntry
import com.doraemon.windsend.history.TransferHistoryRepository
import com.doraemon.windsend.platform.FileActionLauncher
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.runtime.AppUiSettings
import com.doraemon.windsend.ui.home.ActionFeedback
import com.doraemon.windsend.ui.home.HomeFeedbackMapper
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth
import com.doraemon.windsend.ui.layout.withoutBottom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(
    repository: TransferHistoryRepository,
    settings: AppUiSettings,
    devices: List<DeviceProfile>,
    nextDiagnosticOpId: () -> String,
    onRecordActionFailure: (deviceId: String, opId: String, err: Throwable) -> Unit,
    onCopyText: (String) -> Unit,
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

    var selectedTab by remember { mutableStateOf(HistoryTabFilter.ALL) }
    var directionFilter by remember { mutableStateOf(HistoryDirectionFilter.ALL) }
    var peerFilterId by remember { mutableStateOf<String?>(null) }
    var searchActive by remember { mutableStateOf(false) }
    var rawSearchQuery by remember { mutableStateOf("") }
    var debouncedSearchQuery by remember { mutableStateOf("") }

    var entries by remember { mutableStateOf<List<TransferHistoryEntry>>(emptyList()) }
    var distinctPeers by remember { mutableStateOf<List<HistoryPeerOption>>(emptyList()) }
    var hasMore by remember { mutableStateOf(false) }
    var isInitialLoading by remember { mutableStateOf(true) }
    var isRefreshing by remember { mutableStateOf(false) }
    var isLoadingMore by remember { mutableStateOf(false) }
    var pinnedExpanded by remember { mutableStateOf(true) }
    var manualRefreshTick by remember { mutableIntStateOf(0) }

    var showCleanupDialog by remember { mutableStateOf(false) }
    var showClearDialog by remember { mutableStateOf(false) }
    var detailEntry by remember { mutableStateOf<TransferHistoryEntry?>(null) }
    var previewImageItem by remember { mutableStateOf<HistoryFileItem?>(null) }
    var deletingEntry by remember { mutableStateOf<TransferHistoryEntry?>(null) }
    var resendingEntry by remember { mutableStateOf<TransferHistoryEntry?>(null) }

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

    fun currentQuery(offset: Int): HistoryQuery = HistoryQuery(
        tab = selectedTab,
        direction = directionFilter,
        peerDeviceId = peerFilterId,
        searchQuery = debouncedSearchQuery,
        limit = HistoryQuery.DEFAULT_PAGE_SIZE,
        offset = offset,
    )

    var lastFilterKey by remember {
        mutableStateOf(listOf<Any?>(selectedTab, directionFilter, peerFilterId, debouncedSearchQuery))
    }

    LaunchedEffect(selectedTab, directionFilter, peerFilterId, debouncedSearchQuery, changeVersion, manualRefreshTick) {
        val currentFilterKey = listOf<Any?>(selectedTab, directionFilter, peerFilterId, debouncedSearchQuery)
        val filterChanged = currentFilterKey != lastFilterKey
        lastFilterKey = currentFilterKey
        val showPullSpinner = manualRefreshTick > 0 && !isInitialLoading && !filterChanged
        if (showPullSpinner) isRefreshing = true
        val fetchLimit = if (filterChanged) {
            HistoryQuery.DEFAULT_PAGE_SIZE
        } else {
            entries.size.coerceAtLeast(HistoryQuery.DEFAULT_PAGE_SIZE)
        }
        try {
            val page = repository.queryPage(currentQuery(offset = 0).copy(limit = fetchLimit))
            val peers = repository.getDistinctPeers()
            entries = page.items
            hasMore = page.hasMore
            distinctPeers = peers
            if (filterChanged && listState.firstVisibleItemIndex > 0) {
                listState.scrollToItem(0)
            }
            detailEntry?.let { open ->
                detailEntry = page.items.firstOrNull { it.id == open.id } ?: detailEntry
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
            val nextPage = repository.queryPage(currentQuery(offset = entries.size))
            val existingIds = entries.mapTo(HashSet(entries.size)) { it.id }
            val appended = nextPage.items.filterNot { it.id in existingIds }
            entries = entries + appended
            hasMore = nextPage.hasMore
        } finally {
            isLoadingMore = false
        }
    }

    fun postToastMessage(message: String, isError: Boolean = false, opId: String? = null) {
        onPostFeedback(ActionFeedback(id = 0L, message = message, isError = isError, diagnosticOpId = opId))
    }

    fun openFileItem(item: HistoryFileItem) {
        if (item.isDirectory) return
        if (item.isImage) {
            previewImageItem = item
            return
        }
        scope.launch {
            val uriString = item.locationUri
            if (!HistoryThumbnailLoader.isUriReadable(context, uriString) || uriString == null) {
                postToastMessage(resources.getString(R.string.history_file_unavailable), isError = true)
                return@launch
            }
            val mime = item.mimeType ?: FileActionLauncher.mimeTypeForFileName(item.name)
            if (!FileActionLauncher.openFile(context, uriString.toUri(), mime)) {
                postToastMessage(resources.getString(R.string.feedback_open_failed), isError = true)
            }
        }
    }

    fun handlePrimaryAction(entry: TransferHistoryEntry) {
        when (entry.contentType) {
            HistoryContentType.TEXT -> scope.launch {
                val text = repository.loadFullText(entry)
                if (text.isNullOrEmpty()) {
                    postToastMessage(resources.getString(R.string.history_text_unavailable), isError = true)
                } else {
                    onCopyText(text)
                    postToastMessage(resources.getString(R.string.history_copied_text))
                }
            }

            HistoryContentType.IMAGE -> {
                val imageItem = entry.filesPayload.firstItem
                if (imageItem != null && imageItem.hasUsableUri) {
                    previewImageItem = imageItem
                } else {
                    postToastMessage(resources.getString(R.string.history_file_unavailable), isError = true)
                }
            }

            HistoryContentType.FILE -> {
                val fileItem = entry.filesPayload.firstItem
                if (fileItem != null) {
                    openFileItem(fileItem)
                } else {
                    postToastMessage(resources.getString(R.string.history_file_unavailable), isError = true)
                }
            }

            HistoryContentType.BATCH -> {
                val isImages = entry.filesPayload.imagesOnly
                val customTree = if (isImages) settings.imageSaveTreeUri else settings.fileSaveTreeUri
                if (!FileActionLauncher.openSavedDirectory(context, customTree, isImages)) {
                    postToastMessage(resources.getString(R.string.feedback_open_failed), isError = true)
                }
            }
        }
    }

    fun handleShare(entry: TransferHistoryEntry) {
        val chooserTitle = resources.getString(R.string.feedback_share_chooser)
        if (entry.contentType == HistoryContentType.TEXT) {
            scope.launch {
                val text = repository.loadFullText(entry)
                if (text.isNullOrEmpty()) {
                    postToastMessage(resources.getString(R.string.history_text_unavailable), isError = true)
                } else if (!FileActionLauncher.shareText(context, text, chooserTitle)) {
                    postToastMessage(resources.getString(R.string.feedback_share_failed), isError = true)
                }
            }
            return
        }
        scope.launch {
            val accessible = entry.filesPayload.items.filter { item ->
                !item.isDirectory && HistoryThumbnailLoader.isUriReadable(context, item.locationUri)
            }
            if (accessible.isEmpty()) {
                postToastMessage(resources.getString(R.string.history_share_no_files), isError = true)
                return@launch
            }
            val uris = accessible.mapNotNull { it.locationUri?.toUri() }
            val mime = when {
                accessible.size == 1 -> accessible.first().mimeType
                    ?: FileActionLauncher.mimeTypeForFileName(accessible.first().name)
                accessible.all { it.isImage } -> "image/*"
                else -> "*/*"
            }
            if (!FileActionLauncher.shareFiles(context, uris, mime, chooserTitle)) {
                postToastMessage(resources.getString(R.string.feedback_share_failed), isError = true)
            }
        }
    }

    fun handleRequestResend(entry: TransferHistoryEntry) {
        if (devices.isEmpty()) {
            postToastMessage(resources.getString(R.string.history_resend_no_devices), isError = true)
            return
        }
        resendingEntry = entry
    }

    fun executeResend(entry: TransferHistoryEntry, targetDevice: DeviceProfile) {
        if (entry.contentType == HistoryContentType.TEXT) {
            val opId = nextDiagnosticOpId()
            scope.launch(DiagnosticOperationContext(opId)) {
                val text = repository.loadFullText(entry)
                if (text.isNullOrEmpty()) {
                    postToastMessage(resources.getString(R.string.history_text_unavailable), isError = true)
                    return@launch
                }
                try {
                    onSendTextToDevice(targetDevice.id, text)
                    postToastMessage(resources.getString(R.string.history_resend_sent, targetDevice.name))
                } catch (err: CancellationException) {
                    throw err
                } catch (err: Throwable) {
                    if (err !is ProtocolException) {
                        onRecordActionFailure(targetDevice.id, opId, err)
                    }
                    onPostFeedback(HomeFeedbackMapper.fromError(resources, err, diagnosticOpId = opId))
                }
            }
            return
        }
        scope.launch {
            val accessible = entry.filesPayload.items.filter { item ->
                !item.isDirectory && HistoryThumbnailLoader.isUriReadable(context, item.locationUri)
            }
            if (accessible.isEmpty()) {
                postToastMessage(resources.getString(R.string.history_resend_files_unavailable), isError = true)
                return@launch
            }
            val uris = accessible.mapNotNull { it.locationUri?.toUri() }
            val access = if (accessible.all { it.uriAccess == HistoryUriAccess.PERSISTENT }) {
                HistoryUriAccess.PERSISTENT
            } else {
                HistoryUriAccess.TEMPORARY
            }
            onUploadFilesToDevice(targetDevice.id, uris, access)
            postToastMessage(resources.getString(R.string.history_resend_upload_started, targetDevice.name))
        }
    }

    val pinnedEntries = remember(entries) { entries.filter { it.isPinned } }
    val unpinnedSections = remember(entries) {
        HistoryDateGrouper.group(entries.filterNot { it.isPinned })
    }
    val hasActiveFilter = selectedTab != HistoryTabFilter.ALL ||
        directionFilter != HistoryDirectionFilter.ALL ||
        peerFilterId != null ||
        debouncedSearchQuery.isNotEmpty()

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

                entries.isEmpty() -> HistoryEmptyCanvas(
                    filtered = hasActiveFilter,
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
                                )
                            }
                            if (pinnedExpanded) {
                                items(items = pinnedEntries, key = { "pinned_${it.id}" }) { entry ->
                                    CenteredHistoryItem(
                                        entry = entry,
                                        peerDisplayName = entry.resolvePeerDisplayName(devicesById),
                                        onPrimaryAction = ::handlePrimaryAction,
                                        onOpenDetail = { detailEntry = it },
                                        onOpenFileItem = ::openFileItem,
                                        onShare = ::handleShare,
                                        onResend = ::handleRequestResend,
                                        onTogglePin = { item ->
                                            scope.launch { repository.setPinned(item.id, !item.isPinned) }
                                        },
                                        onRequestDelete = { deletingEntry = it },
                                    )
                                }
                            }
                        }

                        unpinnedSections.forEach { section ->
                            item(key = "date_${section.bucket}") {
                                DateSectionHeader(title = formatHistoryDateBucket(resources, section.bucket))
                            }
                            items(items = section.items, key = { "item_${it.id}" }) { entry ->
                                CenteredHistoryItem(
                                    entry = entry,
                                    peerDisplayName = entry.resolvePeerDisplayName(devicesById),
                                    onPrimaryAction = ::handlePrimaryAction,
                                    onOpenDetail = { detailEntry = it },
                                    onOpenFileItem = ::openFileItem,
                                    onShare = ::handleShare,
                                    onResend = ::handleRequestResend,
                                    onTogglePin = { item ->
                                        scope.launch { repository.setPinned(item.id, !item.isPinned) }
                                    },
                                    onRequestDelete = { deletingEntry = it },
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
            onLoadFullText = repository::loadFullText,
            onPrimaryAction = { target ->
                handlePrimaryAction(target)
                if (target.contentType == HistoryContentType.TEXT) detailEntry = null
            },
            onOpenFileItem = ::openFileItem,
            onShare = ::handleShare,
            onResend = ::handleRequestResend,
            onTogglePin = { target -> scope.launch { repository.setPinned(target.id, !target.isPinned) } },
            onDelete = { target -> deletingEntry = target },
            onOpenDiagnostics = onOpenDiagnostics,
            onDismiss = { detailEntry = null },
        )
    }

    previewImageItem?.let { imageFile ->
        HistoryImagePreviewDialog(
            file = imageFile,
            onCopyImage = {
                scope.launch {
                    val uriString = imageFile.locationUri
                    if (!HistoryThumbnailLoader.isUriReadable(context, uriString) || uriString == null) {
                        postToastMessage(resources.getString(R.string.history_file_unavailable), isError = true)
                        return@launch
                    }
                    val mime = imageFile.mimeType ?: FileActionLauncher.mimeTypeForFileName(imageFile.name)
                    val copied = withContext(Dispatchers.IO) {
                        onCopyImage(uriString.toUri(), imageFile.name, mime)
                    }
                    postToastMessage(
                        message = resources.getString(
                            if (copied) R.string.history_copied_image else R.string.history_copy_image_failed,
                        ),
                        isError = !copied,
                    )
                }
            },
            onShare = {
                scope.launch {
                    val uriString = imageFile.locationUri
                    if (!HistoryThumbnailLoader.isUriReadable(context, uriString) || uriString == null) {
                        postToastMessage(resources.getString(R.string.history_file_unavailable), isError = true)
                        return@launch
                    }
                    val mime = imageFile.mimeType ?: FileActionLauncher.mimeTypeForFileName(imageFile.name)
                    val chooserTitle = resources.getString(R.string.feedback_share_chooser)
                    if (!FileActionLauncher.shareFiles(context, listOf(uriString.toUri()), mime, chooserTitle)) {
                        postToastMessage(resources.getString(R.string.feedback_share_failed), isError = true)
                    }
                }
            },
            onOpenExternally = {
                scope.launch {
                    val uriString = imageFile.locationUri
                    if (!HistoryThumbnailLoader.isUriReadable(context, uriString) || uriString == null) {
                        postToastMessage(resources.getString(R.string.history_file_unavailable), isError = true)
                        return@launch
                    }
                    val mime = imageFile.mimeType ?: FileActionLauncher.mimeTypeForFileName(imageFile.name)
                    if (!FileActionLauncher.openFile(context, uriString.toUri(), mime)) {
                        postToastMessage(resources.getString(R.string.feedback_open_failed), isError = true)
                    }
                }
            },
            onDismiss = { previewImageItem = null },
        )
    }

    deletingEntry?.let { target ->
        HistoryDeleteConfirmDialog(
            onConfirm = {
                deletingEntry = null
                if (detailEntry?.id == target.id) detailEntry = null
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
                executeResend(target, chosen)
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
    onOpenFileItem: (HistoryFileItem) -> Unit,
    onShare: (TransferHistoryEntry) -> Unit,
    onResend: (TransferHistoryEntry) -> Unit,
    onTogglePin: (TransferHistoryEntry) -> Unit,
    onRequestDelete: (TransferHistoryEntry) -> Unit,
) {
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        HistoryItemCard(
            entry = entry,
            peerDisplayName = peerDisplayName,
            onPrimaryAction = onPrimaryAction,
            onOpenDetail = onOpenDetail,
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
