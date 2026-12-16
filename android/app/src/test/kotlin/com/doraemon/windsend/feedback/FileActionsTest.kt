package com.doraemon.windsend.feedback

import com.doraemon.windsend.io.SaveDirectoryConfig
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transfer.DownloadResult
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FileActionsTest {
    private val directories = SaveDirectoryConfig(fileTreeUri = "content://files", imageTreeUri = "content://images")
    private val document = SavedDownloadItem(
        "readme.md", "readme.md", 1, DownloadTargetBucket.FILES, "content://saved/readme", "text/markdown",
    )
    private val image = SavedDownloadItem(
        "photo.jpg", "photo.jpg", 1, DownloadTargetBucket.IMAGES, "content://saved/photo", "image/jpeg",
    )

    private fun download(items: List<SavedDownloadItem>) = DownloadResult(
        fileCount = items.size, createdDirectoryCount = 0, totalBytes = items.sumOf { it.sizeBytes },
        elapsedMs = 1, averageBytesPerSecond = 1, peakConnections = 1, reusedSessions = 0,
        connectionMode = ConnectionMode.DIRECT, savedItems = items,
    )

    @Test
    fun singleDownloadsAndClipboardImagesOpenAndShareTheOriginalMimeType() {
        for (item in listOf(document, image)) {
            val result = download(listOf(item))
            val actions = checkNotNull(FileActions.forDownload(result, directories))
            assertEquals(FileOpenTarget.SingleFile(item.locationUri, item.mimeType), actions.open)
            assertEquals(result.openTarget(directories), actions.open)
            assertEquals(FileShareTarget(listOf(item.locationUri), item.mimeType), actions.share)
        }

        val clip = RemoteClip.File(image.locationUri, image.mimeType, image.displayName, image.sizeBytes)
        val received = FileActions.forImage(clip)
        val downloaded = checkNotNull(FileActions.forDownload(download(listOf(image)), directories))
        assertEquals(downloaded.open, received.open)
        assertEquals(downloaded.share, received.share)
    }

    @Test
    fun onlyAnAllImageBatchUsesTheImageDirectoryAndImageMime() {
        val png = image.copy(locationUri = "content://saved/screenshot", mimeType = "image/png")
        val photos = checkNotNull(FileActions.forDownload(download(listOf(image, png)), directories))
        assertEquals(FileOpenTarget.SavedDirectory(directories.imageTreeUri, DownloadTargetBucket.IMAGES), photos.open)
        assertEquals(FileShareTarget(listOf(image.locationUri, png.locationUri), "image/*"), photos.share)

        val mixed = checkNotNull(FileActions.forDownload(download(listOf(image, document)), directories))
        assertEquals(FileOpenTarget.SavedDirectory(directories.fileTreeUri, DownloadTargetBucket.FILES), mixed.open)
        assertEquals(FileShareTarget(listOf(image.locationUri, document.locationUri), "*/*"), mixed.share)
    }

    @Test
    fun quickShareRequiresTheEntireBatchToFitWhileOpenFolderRemainsAvailable() {
        val items = List(51) { document.copy(locationUri = "content://saved/$it") }
        val limit = download(items.take(50))
        val allowed = checkNotNull(FileActions.forDownload(limit, directories))
        assertEquals(items.take(50).map { it.locationUri }, allowed.share?.uris)
        val folder = FileOpenTarget.SavedDirectory(directories.fileTreeUri, DownloadTargetBucket.FILES)
        val partial = limit.copy(savedItems = listOf(document))
        val missing = limit.copy(savedItems = emptyList())
        for (result in listOf(download(items), partial, missing)) {
            val actions = checkNotNull(FileActions.forDownload(result, directories))
            assertEquals(folder, actions.open)
            assertEquals(folder, result.openTarget(directories))
            assertNull(actions.share)
        }
    }

    @Test
    fun skippedEmptyFoldersOfferNothingButCreatedFoldersRemainOpenable() {
        val skipped = download(emptyList()).copy(skippedEmptyDirectoryCount = 2)
        assertNull(skipped.openTarget(directories))
        assertNull(FileActions.forDownload(skipped, directories))

        val created = skipped.copy(createdDirectoryCount = 1, createdEmptyDirectoryCount = 1)
        val actions = checkNotNull(FileActions.forDownload(created, SaveDirectoryConfig()))
        assertEquals(FileOpenTarget.SavedDirectory(null, DownloadTargetBucket.FILES), actions.open)
        assertNull(actions.share)
    }
}
