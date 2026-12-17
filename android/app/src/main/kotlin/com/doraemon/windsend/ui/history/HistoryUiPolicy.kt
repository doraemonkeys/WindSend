package com.doraemon.windsend.ui.history

import com.doraemon.windsend.history.HistoryContentType
import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.history.HistoryDirectionFilter
import com.doraemon.windsend.history.HistoryPeerOption
import com.doraemon.windsend.history.HistoryQuery
import com.doraemon.windsend.history.HistoryTabFilter
import com.doraemon.windsend.history.HistoryTextContent
import com.doraemon.windsend.history.TransferHistoryEntry
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem

/**
 * Semantic primary action presented in [HistoryDetailSheet] for a history entry.
 *
 * Outgoing batches have no local download folder. Promoting resend avoids sending
 * users to an unrelated directory or offering the same action twice.
 */
internal sealed interface HistoryDetailPrimaryAction {
    data class CopyText(val content: HistoryTextContent.Readable) : HistoryDetailPrimaryAction
    data object PreviewImage : HistoryDetailPrimaryAction
    data object OpenFile : HistoryDetailPrimaryAction
    data object OpenSavedFolder : HistoryDetailPrimaryAction
    data object ResendToDevice : HistoryDetailPrimaryAction
}

internal data class HistoryDownloadCopy(val item: SavedDownloadItem, val incomingOpId: String?)

internal data class HistoryDetailActionPlan(
    val primaryAction: HistoryDetailPrimaryAction?,
    val showSeparateResendButton: Boolean,
    val supportsShare: Boolean,
    val downloadCopy: HistoryDownloadCopy? = null,
)

/**
 * Single source of truth for direction-aware action eligibility across list cards, overflow menus,
 * and the detail sheet.
 */
internal object HistoryActionPolicy {
    fun detailActionPlan(
        entry: TransferHistoryEntry,
        textContent: HistoryTextContent? = entry.cachedFullText,
    ): HistoryDetailActionPlan {
        val supportsShare = supportsSystemShare(entry)
        return when (entry.contentType) {
            HistoryContentType.TEXT -> HistoryDetailActionPlan(
                primaryAction = (textContent as? HistoryTextContent.Readable)?.let {
                    HistoryDetailPrimaryAction.CopyText(it)
                },
                showSeparateResendButton = textContent is HistoryTextContent.Complete,
                supportsShare = textContent is HistoryTextContent.Complete,
            )

            HistoryContentType.IMAGE, HistoryContentType.FILE -> HistoryDetailActionPlan(
                primaryAction = if (entry.contentType == HistoryContentType.IMAGE) {
                    HistoryDetailPrimaryAction.PreviewImage
                } else {
                    HistoryDetailPrimaryAction.OpenFile
                },
                showSeparateResendButton = true,
                supportsShare = supportsShare,
                downloadCopy = entry.standaloneDownload?.let { HistoryDownloadCopy(it, entry.diagnosticOpId) },
            )

            HistoryContentType.BATCH -> if (entry.direction == HistoryDirection.INCOMING) {
                HistoryDetailActionPlan(
                    primaryAction = HistoryDetailPrimaryAction.OpenSavedFolder,
                    showSeparateResendButton = true,
                    supportsShare = supportsShare,
                )
            } else {
                HistoryDetailActionPlan(
                    primaryAction = HistoryDetailPrimaryAction.ResendToDevice,
                    showSeparateResendButton = false,
                    supportsShare = supportsShare,
                )
            }
        }
    }

    /**
     * Android's system share sheet cannot share empty directory entries; only entries containing
     * text or at least one file item expose the Share action.
     */
    fun supportsSystemShare(entry: TransferHistoryEntry): Boolean {
        return when (entry.contentType) {
            HistoryContentType.TEXT -> true
            HistoryContentType.IMAGE,
            HistoryContentType.FILE,
            HistoryContentType.BATCH,
            -> entry.filesPayload.totalFileCount > 0
        }
    }

    fun supportsOpenSavedFolder(entry: TransferHistoryEntry): Boolean {
        return entry.contentType == HistoryContentType.BATCH && entry.direction == HistoryDirection.INCOMING
    }
}

/**
 * Explicit reason why [HistoryScreen] reloads page 0 so UI chrome (such as pull-to-refresh
 * spinner visibility and pagination depth preservation) never relies on fragile boolean heuristics.
 */
internal enum class HistoryLoadTrigger {
    INITIAL,
    FILTER_CHANGE,
    MANUAL_REFRESH,
    REPOSITORY_CHANGE,
}

internal data class HistoryFilterState(
    val tab: HistoryTabFilter = HistoryTabFilter.ALL,
    val direction: HistoryDirectionFilter = HistoryDirectionFilter.ALL,
    val peerDeviceId: String? = null,
    val searchQuery: String = "",
) {
    val hasActiveFilter: Boolean
        get() = tab != HistoryTabFilter.ALL ||
            direction != HistoryDirectionFilter.ALL ||
            peerDeviceId != null ||
            searchQuery.isNotEmpty()

    fun toQuery(offset: Int, limit: Int = HistoryQuery.DEFAULT_PAGE_SIZE): HistoryQuery {
        return HistoryQuery(
            tab = tab,
            direction = direction,
            peerDeviceId = peerDeviceId,
            searchQuery = searchQuery,
            limit = limit,
            offset = offset,
        )
    }
}

internal object HistoryReloadPlanner {
    fun classifyTrigger(
        isInitialLoad: Boolean,
        previousFilter: HistoryFilterState,
        currentFilter: HistoryFilterState,
        previousManualRefreshTick: Int,
        currentManualRefreshTick: Int,
    ): HistoryLoadTrigger {
        if (isInitialLoad) return HistoryLoadTrigger.INITIAL
        if (currentManualRefreshTick != previousManualRefreshTick) return HistoryLoadTrigger.MANUAL_REFRESH
        if (currentFilter != previousFilter) return HistoryLoadTrigger.FILTER_CHANGE
        return HistoryLoadTrigger.REPOSITORY_CHANGE
    }

    fun shouldShowPullSpinner(trigger: HistoryLoadTrigger): Boolean {
        return trigger == HistoryLoadTrigger.MANUAL_REFRESH
    }

    fun computeFetchLimit(trigger: HistoryLoadTrigger, loadedEntryCount: Int): Int {
        return when (trigger) {
            HistoryLoadTrigger.INITIAL,
            HistoryLoadTrigger.FILTER_CHANGE,
            HistoryLoadTrigger.MANUAL_REFRESH,
            -> HistoryQuery.DEFAULT_PAGE_SIZE

            HistoryLoadTrigger.REPOSITORY_CHANGE -> loadedEntryCount.coerceAtLeast(HistoryQuery.DEFAULT_PAGE_SIZE)
        }
    }

    /**
     * Drops a stale device filter once every record for that peer has been deleted or cleared so
     * the user never gets trapped in a ghost filtered-empty canvas whose chip is hidden.
     */
    fun reconcilePeerFilter(
        currentPeerFilterId: String?,
        availablePeers: List<HistoryPeerOption>,
    ): String? {
        if (currentPeerFilterId == null) return null
        return currentPeerFilterId.takeIf { selectedId ->
            availablePeers.any { it.deviceId == selectedId }
        }
    }
}

/**
 * Feedback message rendered inside modal windows (`ModalBottomSheet` / fullscreen `Dialog`) that
 * sit in separate Android windows above [com.doraemon.windsend.ui.home.ActionFeedbackBar].
 */
internal data class InlineModalFeedback(
    val id: Long,
    val message: String,
    val isError: Boolean = false,
)
