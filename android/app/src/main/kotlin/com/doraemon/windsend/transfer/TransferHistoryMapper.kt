package com.doraemon.windsend.transfer

import com.doraemon.windsend.history.HistoryFileItem
import com.doraemon.windsend.history.HistoryUriAccess
import com.doraemon.windsend.io.ResolvedUploadBatch
import com.doraemon.windsend.protocol.transfer.DownloadPlan
import com.doraemon.windsend.protocol.transfer.DownloadResult

/**
 * Pure mappers turning completed upload/download batches into persisted [HistoryFileItem] rows.
 */
internal object TransferHistoryMapper {
    fun fromUploadBatch(batch: ResolvedUploadBatch): List<HistoryFileItem> {
        if (batch.historyItems.isNotEmpty()) return batch.historyItems
        return buildList {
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

    fun fromDownloadResult(
        plan: DownloadPlan,
        result: DownloadResult,
    ): List<HistoryFileItem> = buildList {
        result.savedItems.forEach { saved ->
            add(
                HistoryFileItem(
                    name = saved.displayName,
                    relativePath = saved.relativePath,
                    sizeBytes = saved.sizeBytes,
                    isDirectory = false,
                    mimeType = saved.mimeType,
                    locationUri = saved.locationUri,
                    uriAccess = HistoryUriAccess.PERSISTENT,
                ),
            )
        }
        if (result.createdDirectoryCount > 0) {
            val fileParents = result.savedItems.mapNotNullTo(HashSet()) { item ->
                item.relativePath.substringBeforeLast('/', missingDelimiterValue = "")
                    .takeIf { it.isNotEmpty() }
            }
            plan.directories.forEach { dir ->
                val hasChildFile = fileParents.any { parent ->
                    parent == dir || parent.startsWith("$dir/")
                }
                if (!hasChildFile) {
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
    }
}
