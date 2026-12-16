package com.doraemon.windsend.protocol.transfer

import com.doraemon.windsend.protocol.PathType
import com.doraemon.windsend.protocol.RouteTransferInfo
import com.doraemon.windsend.protocol.io.PositionedByteSink

enum class DownloadTargetBucket {
    FILES,
    IMAGES,
}

/**
 * Planned remote file to fetch from a desktop peer.
 *
 * [remotePath] is preserved verbatim for `RouteAction.DOWNLOAD` (Windows servers pass `head.path`
 * directly to `tokio::fs::File::open`), while [relativeParentDir] and [fileName] are normalized and
 * sanitized for safe local storage on Android/JVM.
 */
data class DownloadFileEntry(
    val remotePath: String,
    val fileName: String,
    val relativeParentDir: String,
    val sizeBytes: Long,
    val bucket: DownloadTargetBucket,
) {
    init {
        require(remotePath.isNotBlank()) { "remotePath must not be blank" }
        require(fileName.isNotBlank()) { "fileName must not be blank" }
        require(sizeBytes >= 0L) { "sizeBytes must be non-negative, got $sizeBytes" }
    }

    val relativePath: String
        get() = if (relativeParentDir.isEmpty()) fileName else "$relativeParentDir/$fileName"
}

data class DownloadPlan(
    val files: List<DownloadFileEntry>,
    val directories: List<String> = emptyList(),
) {
    val totalBytes: Long = files.sumOf { it.sizeBytes }
    val totalFiles: Int = files.size
    val isEmpty: Boolean = files.isEmpty() && directories.isEmpty()

    /**
     * Directories that contain at least one planned descendant file and are therefore materialized
     * implicitly when those files are written (including via MediaStore `RELATIVE_PATH`).
     */
    val populatedDirectories: List<String>

    /**
     * Standalone directories with no planned descendant files; only these require explicit
     * `createDirectory()` materialization (or count as skipped under MediaStore).
     */
    val emptyDirectories: List<String>

    init {
        if (directories.isEmpty()) {
            populatedDirectories = emptyList()
            emptyDirectories = emptyList()
        } else if (files.isEmpty()) {
            populatedDirectories = emptyList()
            emptyDirectories = directories
        } else {
            val populatedAncestors = HashSet<String>(directories.size)
            for (file in files) {
                var current = file.relativeParentDir
                while (current.isNotEmpty() && populatedAncestors.add(current)) {
                    current = current.substringBeforeLast('/', missingDelimiterValue = "")
                }
            }
            val populated = ArrayList<String>(directories.size)
            val empty = ArrayList<String>()
            for (dir in directories) {
                if (dir in populatedAncestors) {
                    populated.add(dir)
                } else {
                    empty.add(dir)
                }
            }
            populatedDirectories = populated
            emptyDirectories = empty
        }
    }

    companion object {
        /**
         * Translates `windSend-rs/src/route/copy.rs::send_files` metadata into a safe local plan.
         *
         * Server wire contract nuances handled here:
         * - Standalone files arrive with `savePath == ""`; standalone images route to [DownloadTargetBucket.IMAGES].
         * - Root directories arrive with `savePath == ""` and directory name in `remotePath`.
         * - Nested directories arrive with `savePath` ALREADY including the directory's own name
         *   (e.g. `MyProj\sub\empty`), whereas nested files arrive with `savePath` set to their
         *   parent directory (`MyProj\sub`).
         * - All files inside a folder (`savePath.isNotEmpty()`) stay under [DownloadTargetBucket.FILES]
         *   so copied directory trees are never fractured.
         */
        fun fromServerItems(items: List<RouteTransferInfo>): DownloadPlan {
            val files = ArrayList<DownloadFileEntry>(items.size)
            val directories = LinkedHashSet<String>()

            items.forEachIndexed { index, item ->
                if (item.remotePath.isBlank()) return@forEachIndexed
                val baseName = TransferPathSanitizer.extractRemoteBaseName(
                    rawRemotePath = item.remotePath,
                    fallback = "item_${index + 1}",
                )
                val normalizedSavePath = TransferPathSanitizer.joinRelativePath(item.savePath)

                when (item.type) {
                    PathType.DIR -> {
                        val dirRelativePath = normalizedSavePath.ifEmpty { baseName }
                        if (dirRelativePath.isNotEmpty()) {
                            directories.add(dirRelativePath)
                        }
                    }

                    PathType.FILE -> {
                        val safeSize = item.size.coerceAtLeast(0L)
                        val bucket = if (
                            normalizedSavePath.isEmpty() &&
                            TransferPathSanitizer.isImageFileName(baseName)
                        ) {
                            DownloadTargetBucket.IMAGES
                        } else {
                            DownloadTargetBucket.FILES
                        }
                        files.add(
                            DownloadFileEntry(
                                remotePath = item.remotePath,
                                fileName = baseName,
                                relativeParentDir = normalizedSavePath,
                                sizeBytes = safeSize,
                                bucket = bucket,
                            ),
                        )
                    }

                    PathType.UNKNOWN -> Unit
                }
            }

            return DownloadPlan(
                files = files,
                directories = directories.toList(),
            )
        }
    }
}

/**
 * Storage-neutral description of a committed downloaded file returned to the app layer for quick
 * Open / Share / Clipboard actions without leaking Android `Uri` types into `:core:protocol`.
 */
data class SavedDownloadItem(
    val displayName: String,
    val relativePath: String,
    val sizeBytes: Long,
    val bucket: DownloadTargetBucket,
    val locationUri: String,
    val mimeType: String,
)

data class OpenedDownloadTarget(
    val sink: PositionedByteSink,
    val descriptor: SavedDownloadItem,
)

interface DownloadDestinationFactory {
    /**
     * Ensures [relativePath] exists in the destination storage backend.
     *
     * Returns `true` when the directory was actually created or verified on storage, or `false`
     * when the storage backend (e.g. Android 10+ MediaStore) cannot materialize standalone empty
     * directories and skipped the request.
     */
    suspend fun createDirectory(relativePath: String): Boolean

    suspend fun openFileSink(entry: DownloadFileEntry): OpenedDownloadTarget
}

data class DownloadResult(
    val fileCount: Int,
    val createdDirectoryCount: Int,
    val createdEmptyDirectoryCount: Int = createdDirectoryCount,
    val skippedEmptyDirectoryCount: Int = 0,
    val totalBytes: Long,
    val elapsedMs: Long,
    val averageBytesPerSecond: Long,
    val peakConnections: Int,
    val reusedSessions: Int,
    val connectionMode: ConnectionMode,
    val savedItems: List<SavedDownloadItem>,
) {
    val onlySkippedEmptyDirs: Boolean
        get() = fileCount == 0 && createdDirectoryCount == 0 && skippedEmptyDirectoryCount > 0

    val totalRequestedDirectoryCount: Int
        get() = createdDirectoryCount + skippedEmptyDirectoryCount
}
