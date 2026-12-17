package com.doraemon.windsend.transfer

import com.doraemon.windsend.history.HistoryFileItem
import com.doraemon.windsend.history.HistoryFileOrigin
import com.doraemon.windsend.history.HistoryFilesCodec
import com.doraemon.windsend.history.HistoryUriAccess
import com.doraemon.windsend.io.ResolvedUploadBatch
import com.doraemon.windsend.protocol.transfer.DownloadPlan
import com.doraemon.windsend.protocol.transfer.DownloadResult

internal data class MappedHistoryTransfer(
    val items: List<HistoryFileItem>,
    val totalFileCount: Int,
    val totalDirectoryCount: Int,
)

/**
 * Pure mappers turning completed upload/download batches into bounded [HistoryFileItem] rows with
 * exact total counts so large transfers (>200 items) never under-report totals or `omittedItemCount`.
 */
internal object TransferHistoryMapper {
    fun fromUploadBatch(batch: ResolvedUploadBatch): MappedHistoryTransfer {
        val rawItems = if (batch.historyItems.isNotEmpty()) {
            batch.historyItems
        } else {
            buildList {
                batch.plan.files.forEach { file ->
                    add(
                        HistoryFileItem(
                            name = file.displayName,
                            relativePath = file.relativePath,
                            sizeBytes = file.sizeBytes,
                            isDirectory = false,
                            uriAccess = HistoryUriAccess.UNAVAILABLE,
                        ),
                    )
                }
                batch.plan.emptyDirs.forEach { dir ->
                    add(
                        HistoryFileItem(
                            name = dir.substringAfterLast('/'),
                            relativePath = dir,
                            sizeBytes = 0L,
                            isDirectory = true,
                            uriAccess = HistoryUriAccess.UNAVAILABLE,
                        ),
                    )
                }
            }
        }
        return MappedHistoryTransfer(
            items = rawItems.take(HistoryFilesCodec.MAX_STORED_ITEMS),
            totalFileCount = maxOf(batch.plan.totalFiles, rawItems.count { !it.isDirectory }),
            totalDirectoryCount = maxOf(batch.plan.emptyDirs.size, rawItems.count { it.isDirectory }),
        )
    }

    fun fromDownloadResult(
        plan: DownloadPlan,
        result: DownloadResult,
    ): MappedHistoryTransfer {
        val maxItems = HistoryFilesCodec.MAX_STORED_ITEMS
        val items = ArrayList<HistoryFileItem>(minOf(result.fileCount + plan.emptyDirectories.size, maxItems))

        // A one-file folder can lose every directory when it is saved to MediaStore.
        val standalone = plan.isStandaloneFile && result.fileCount == 1
        for (saved in result.savedItems) {
            if (items.size >= maxItems) break
            items.add(
                HistoryFileItem(
                    name = saved.displayName,
                    relativePath = saved.relativePath,
                    sizeBytes = saved.sizeBytes,
                    isDirectory = false,
                    mimeType = saved.mimeType,
                    locationUri = saved.locationUri,
                    uriAccess = HistoryUriAccess.PERSISTENT,
                    origin = if (standalone) {
                        HistoryFileOrigin.StandaloneDownload(saved.bucket)
                    } else {
                        HistoryFileOrigin.Unspecified
                    },
                ),
            )
        }

        // If FileDownloader tracked fewer saved items than the history display cap, backfill
        // remaining file names/sizes from the full DownloadPlan without allocating past maxItems.
        if (items.size < maxItems && plan.files.size > result.savedItems.size) {
            val savedPaths = result.savedItems.mapTo(HashSet(result.savedItems.size)) { it.relativePath }
            for (entry in plan.files) {
                if (items.size >= maxItems) break
                if (entry.relativePath !in savedPaths) {
                    items.add(
                        HistoryFileItem(
                            name = entry.fileName,
                            relativePath = entry.relativePath,
                            sizeBytes = entry.sizeBytes,
                            isDirectory = false,
                            uriAccess = HistoryUriAccess.UNAVAILABLE,
                        ),
                    )
                }
            }
        }

        val recordedEmptyDirs = if (result.createdEmptyDirectoryCount > 0) {
            plan.emptyDirectories
        } else {
            emptyList()
        }
        for (dir in recordedEmptyDirs) {
            if (items.size >= maxItems) break
            items.add(
                HistoryFileItem(
                    name = dir.substringAfterLast('/'),
                    relativePath = dir,
                    sizeBytes = 0L,
                    isDirectory = true,
                    uriAccess = HistoryUriAccess.UNAVAILABLE,
                ),
            )
        }

        return MappedHistoryTransfer(
            items = items,
            totalFileCount = maxOf(result.fileCount, result.savedItems.size),
            totalDirectoryCount = recordedEmptyDirs.size,
        )
    }
}
