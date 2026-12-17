package com.doraemon.windsend.history

import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import com.doraemon.windsend.protocol.transfer.TransferPathSanitizer

enum class HistoryDirection(val dbValue: Int) {
    INCOMING(0),
    OUTGOING(1);

    companion object {
        fun fromDbValue(value: Int): HistoryDirection {
            return if (value == OUTGOING.dbValue) OUTGOING else INCOMING
        }
    }
}

enum class HistoryContentType(val dbValue: Int) {
    TEXT(0),
    FILE(1),
    IMAGE(2),
    BATCH(3);

    companion object {
        fun fromDbValue(value: Int): HistoryContentType {
            return entries.firstOrNull { it.dbValue == value } ?: TEXT
        }
    }
}

/**
 * Distinguishes app-owned persistent received URIs (MediaStore / persisted SAF / FileProvider)
 * from temporary outbound `content://` read grants that Android may revoke once the sending
 * Activity or Foreground Service exits.
 */
enum class HistoryUriAccess(val wireValue: String) {
    PERSISTENT("persistent"),
    TEMPORARY("temporary"),
    UNAVAILABLE("unavailable");

    companion object {
        fun fromWireValue(value: String?): HistoryUriAccess {
            return entries.firstOrNull { it.wireValue == value } ?: UNAVAILABLE
        }
    }
}

sealed interface HistoryFileOrigin {
    data object Unspecified : HistoryFileOrigin
    data class StandaloneDownload(val bucket: DownloadTargetBucket) : HistoryFileOrigin
}

data class HistoryFileItem(
    val name: String,
    val relativePath: String = name,
    val sizeBytes: Long = 0L,
    val isDirectory: Boolean = false,
    val mimeType: String? = null,
    val locationUri: String? = null,
    val uriAccess: HistoryUriAccess = HistoryUriAccess.UNAVAILABLE,
    val origin: HistoryFileOrigin = HistoryFileOrigin.Unspecified,
) {
    val extension: String
        get() {
            val dotIdx = name.lastIndexOf('.')
            if (dotIdx <= 0 || dotIdx == name.lastIndex) return ""
            return name.substring(dotIdx + 1).lowercase()
        }

    val isImage: Boolean
        get() {
            if (isDirectory) return false
            if (mimeType?.startsWith("image/", ignoreCase = true) == true) return true
            return TransferPathSanitizer.isImageFileName(name)
        }

    val hasUsableUri: Boolean
        get() = !locationUri.isNullOrBlank() && uriAccess != HistoryUriAccess.UNAVAILABLE
}

data class HistoryFilesPayload(
    val items: List<HistoryFileItem> = emptyList(),
    val totalBytes: Long = 0L,
    val totalFileCount: Int = items.count { !it.isDirectory },
    val totalDirectoryCount: Int = items.count { it.isDirectory },
) {
    val isEmpty: Boolean
        get() = items.isEmpty() && totalFileCount == 0 && totalDirectoryCount == 0

    val firstItem: HistoryFileItem?
        get() = items.firstOrNull()

    val imagesOnly: Boolean
        get() = items.isNotEmpty() && totalDirectoryCount == 0 && items.all { it.isImage }

    val omittedItemCount: Int
        get() = ((totalFileCount + totalDirectoryCount) - items.size).coerceAtLeast(0)

    val persistentFileUris: List<HistoryFileItem>
        get() = items.filter { !it.isDirectory && it.hasUsableUri && it.uriAccess == HistoryUriAccess.PERSISTENT }

    companion object {
        val EMPTY: HistoryFilesPayload = HistoryFilesPayload()
    }
}

data class TransferHistoryEntry(
    val id: Long,
    val createdAtEpochMs: Long,
    val direction: HistoryDirection,
    val contentType: HistoryContentType,
    val peerDeviceId: String,
    val peerDeviceName: String,
    val dataSizeBytes: Long,
    val isPinned: Boolean,
    val pinOrder: Double? = null,
    val textPreview: String? = null,
    val inlineText: String? = null,
    val textCharCount: Int? = null,
    val payloadFileName: String? = null,
    val filesPayload: HistoryFilesPayload = HistoryFilesPayload.EMPTY,
    val diagnosticOpId: String? = null,
) {
    /**
     * Resolves the live paired device name when still configured, falling back gracefully to the
     * name captured at transfer time if the peer was later removed.
     */
    fun resolvePeerDisplayName(devicesById: Map<String, DeviceProfile>): String {
        return devicesById[peerDeviceId]?.name?.takeIf { it.isNotBlank() }
            ?: peerDeviceName.ifBlank { peerDeviceId }
    }

    internal val standaloneDownload: SavedDownloadItem?
        get() {
            if (direction != HistoryDirection.INCOMING) return null
            if (contentType != HistoryContentType.FILE && contentType != HistoryContentType.IMAGE) return null
            if (filesPayload.totalFileCount != 1 || filesPayload.totalDirectoryCount != 0) return null
            val item = filesPayload.items.singleOrNull() ?: return null
            val origin = item.origin as? HistoryFileOrigin.StandaloneDownload ?: return null
            if (item.isDirectory || item.uriAccess != HistoryUriAccess.PERSISTENT) return null
            return SavedDownloadItem(
                item.name, item.relativePath, item.sizeBytes, origin.bucket,
                item.locationUri?.takeIf(String::isNotBlank) ?: return null,
                item.mimeType?.takeIf(String::isNotBlank) ?: return null,
            )
        }

    // List rows omit inlineText. A complete preview still allows one-tap copy without opening SQLite.
    internal val cachedFullText: HistoryTextContent.Complete?
        get() = verifyFullText(inlineText ?: textPreview?.takeIf { payloadFileName == null })

    internal fun verifyFullText(candidate: String?): HistoryTextContent.Complete? {
        if (contentType != HistoryContentType.TEXT || candidate.isNullOrEmpty()) return null
        // The writer records the original UTF-16 length before applying the UTF-8 storage cap.
        return if (candidate.length == textCharCount) HistoryTextContent.Complete(candidate) else null
    }
}

internal sealed interface HistoryTextContent {
    sealed interface Readable : HistoryTextContent {
        val text: String
    }

    data class Complete(override val text: String) : Readable
    data class Partial(override val text: String) : Readable
    data object Unavailable : HistoryTextContent
}

data class NewHistoryRecord(
    val createdAtEpochMs: Long,
    val direction: HistoryDirection,
    val contentType: HistoryContentType,
    val peerDeviceId: String,
    val peerDeviceName: String,
    val dataSizeBytes: Long,
    val textPreview: String? = null,
    val inlineText: String? = null,
    val textCharCount: Int? = null,
    val payloadFileName: String? = null,
    val filesJson: String? = null,
    val searchText: String = "",
    val diagnosticOpId: String? = null,
)

enum class HistoryTabFilter {
    ALL,
    TEXT,
    FILES,
}

enum class HistoryDirectionFilter {
    ALL,
    OUTGOING,
    INCOMING;

    fun toDirectionOrNull(): HistoryDirection? = when (this) {
        ALL -> null
        OUTGOING -> HistoryDirection.OUTGOING
        INCOMING -> HistoryDirection.INCOMING
    }
}

data class HistoryQuery(
    val tab: HistoryTabFilter = HistoryTabFilter.ALL,
    val direction: HistoryDirectionFilter = HistoryDirectionFilter.ALL,
    val peerDeviceId: String? = null,
    val searchQuery: String = "",
    val limit: Int = DEFAULT_PAGE_SIZE,
    val offset: Int = 0,
) {
    companion object {
        const val DEFAULT_PAGE_SIZE: Int = 30
    }
}

data class HistoryPageResult(
    val items: List<TransferHistoryEntry>,
    val hasMore: Boolean,
)

data class HistoryPeerOption(
    val deviceId: String,
    val snapshotName: String,
) {
    fun resolveDisplayName(devicesById: Map<String, DeviceProfile>): String {
        return devicesById[deviceId]?.name?.takeIf { it.isNotBlank() }
            ?: snapshotName.ifBlank { deviceId }
    }
}

data class HistoryRetentionPolicy(
    val maxDays: Int = DEFAULT_MAX_DAYS,
    val maxCount: Int = DEFAULT_MAX_COUNT,
) {
    val sanitizedMaxDays: Int
        get() = maxDays.coerceAtLeast(0)

    val sanitizedMaxCount: Int
        get() = maxCount.coerceAtLeast(0)

    /**
     * True only when at least one retention bound tightened relative to [previous] (including
     * moving from unlimited `0` to a finite cap). Relaxing limits or re-selecting the active value
     * returns false so Settings never wakes SQLite unnecessarily.
     */
    fun isStricterThan(previous: HistoryRetentionPolicy): Boolean {
        val tighterDays = sanitizedMaxDays > 0 &&
            (previous.sanitizedMaxDays == 0 || sanitizedMaxDays < previous.sanitizedMaxDays)
        val tighterCount = sanitizedMaxCount > 0 &&
            (previous.sanitizedMaxCount == 0 || sanitizedMaxCount < previous.sanitizedMaxCount)
        return tighterDays || tighterCount
    }

    companion object {
        const val DEFAULT_MAX_DAYS: Int = 30
        const val DEFAULT_MAX_COUNT: Int = 1_000
        val PRESET_DAYS: List<Int> = listOf(0, 7, 30, 90, 180, 365)
        val PRESET_COUNTS: List<Int> = listOf(0, 100, 500, 1_000, 5_000)
    }
}

data class HistoryCleanupSummary(
    val deletedByAge: Int = 0,
    val deletedByCount: Int = 0,
    val deletedOrphanFiles: Int = 0,
) {
    val totalDeletedRecords: Int
        get() = deletedByAge + deletedByCount
}
