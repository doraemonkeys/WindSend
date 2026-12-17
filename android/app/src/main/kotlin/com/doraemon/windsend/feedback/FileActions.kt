package com.doraemon.windsend.feedback

import com.doraemon.windsend.io.SaveDirectoryConfig
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.protocol.transfer.DownloadResult
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem

internal sealed interface FileOpenTarget {
    data class SingleFile(val uri: String, val mimeType: String) : FileOpenTarget
    data class SavedDirectory(val treeUri: String?, val bucket: DownloadTargetBucket) : FileOpenTarget
}

internal data class FileShareTarget(val uris: List<String>, val mimeType: String)

// A notification needs the same destination as the foreground buttons, without building a share payload.
internal fun DownloadResult.openTarget(directories: SaveDirectoryConfig): FileOpenTarget? {
    if (onlySkippedEmptyDirs) return null
    if (fileCount == 1 && savedItems.size == 1) {
        val file = savedItems.single()
        return FileOpenTarget.SingleFile(file.locationUri, file.mimeType)
    }
    return if (savedItems.isNotEmpty() && savedItems.all { it.bucket == DownloadTargetBucket.IMAGES }) {
        FileOpenTarget.SavedDirectory(directories.imageTreeUri, DownloadTargetBucket.IMAGES)
    } else {
        FileOpenTarget.SavedDirectory(directories.fileTreeUri, DownloadTargetBucket.FILES)
    }
}

internal class FileActions private constructor(val open: FileOpenTarget, val share: FileShareTarget?) {
    companion object {
        private const val MAX_QUICK_SHARE_URIS = 50

        fun forImage(image: RemoteClip.File): FileActions = single(FileOpenTarget.SingleFile(image.uri, image.mimeType))

        fun forSavedItem(item: SavedDownloadItem) = single(FileOpenTarget.SingleFile(item.locationUri, item.mimeType))

        fun forDownload(result: DownloadResult, directories: SaveDirectoryConfig): FileActions? {
            return when (val target = result.openTarget(directories)) {
                null -> null
                is FileOpenTarget.SingleFile -> single(target)
                is FileOpenTarget.SavedDirectory -> {
                    // Never share a partial batch or send an unbounded URI list through Binder.
                    val share = if (
                        result.fileCount in 1..MAX_QUICK_SHARE_URIS && result.savedItems.size == result.fileCount
                    ) {
                        val mime = if (target.bucket == DownloadTargetBucket.IMAGES) "image/*" else "*/*"
                        FileShareTarget(result.savedItems.map { it.locationUri }, mime)
                    } else null
                    FileActions(target, share)
                }
            }
        }

        private fun single(file: FileOpenTarget.SingleFile) =
            FileActions(file, FileShareTarget(listOf(file.uri), file.mimeType))
    }
}
