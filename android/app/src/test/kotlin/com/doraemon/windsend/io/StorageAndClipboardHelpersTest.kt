package com.doraemon.windsend.io

import android.content.Intent
import com.doraemon.windsend.platform.AndroidClipboardBridge
import com.doraemon.windsend.platform.FileActionLauncher
import com.doraemon.windsend.share.ShareIntentParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StorageAndClipboardHelpersTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun formatsSafTreeUrisIntoHumanReadableLabels() {
        assertNull(DownloadStorageStore.formatSafTreeDisplayName(null))
        assertNull(DownloadStorageStore.formatSafTreeDisplayName("   "))
        assertEquals(
            "Download/WindSendCustom",
            DownloadStorageStore.formatSafTreeDisplayName(
                "content://com.android.externalstorage.documents/tree/primary%3ADownload%2FWindSendCustom",
            ),
        )
        assertEquals(
            "DCIM/Screenshots",
            DownloadStorageStore.formatSafTreeDisplayName(
                "content://com.android.externalstorage.documents/tree/1A2B-3C4D%3ADCIM%2FScreenshots",
            ),
        )
    }

    @Test
    fun generatesUniqueFilesWithoutOverwritingExistingFiles() {
        val dir = tempFolder.newFolder("unique")
        val first = DownloadStorageStore.generateUniqueFile(dir, "report.pdf")
        assertEquals("report.pdf", first.name)
        first.writeText("v1")

        val second = DownloadStorageStore.generateUniqueFile(dir, "report.pdf")
        assertEquals("report(1).pdf", second.name)
        second.writeText("v2")

        val third = DownloadStorageStore.generateUniqueFile(dir, "report.pdf")
        assertEquals("report(2).pdf", third.name)
    }

    @Test
    fun classifiesServerSupportedClipboardImageMimesAccurately() {
        assertTrue(AndroidClipboardBridge.isServerSupportedImageMime("image/png"))
        assertTrue(AndroidClipboardBridge.isServerSupportedImageMime("IMAGE/JPEG; charset=utf-8"))
        assertTrue(AndroidClipboardBridge.isServerSupportedImageMime("image/webp"))
        assertFalse(AndroidClipboardBridge.isServerSupportedImageMime("image/heic"))
        assertFalse(AndroidClipboardBridge.isServerSupportedImageMime("image/avif"))

        assertEquals("jpg", AndroidClipboardBridge.extensionForImageMime("image/jpeg"))
        assertEquals("webp", AndroidClipboardBridge.extensionForImageMime("image/webp"))
        assertEquals("png", AndroidClipboardBridge.extensionForImageMime("image/heic"))

        assertTrue(AndroidClipboardBridge.isLocalStorageUriScheme("content"))
        assertTrue(AndroidClipboardBridge.isLocalStorageUriScheme("file"))
        assertFalse(AndroidClipboardBridge.isLocalStorageUriScheme("https"))
        assertFalse(AndroidClipboardBridge.isLocalStorageUriScheme("http"))
        assertFalse(AndroidClipboardBridge.isLocalStorageUriScheme(null))
    }

    @Test
    fun sniffsMagicBytesAndEnforcesTranscodeDimensionBounds() {
        assertFalse(AndroidClipboardBridge.isConcreteImageMime("image/*"))
        assertFalse(AndroidClipboardBridge.isConcreteImageMime("IMAGE/*; charset=utf-8"))
        assertTrue(AndroidClipboardBridge.isConcreteImageMime("image/png"))

        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val jpegHeader = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        val gifHeader = "GIF89a".toByteArray()
        val webpHeader = "RIFF\u0000\u0000\u0000\u0000WEBP".toByteArray()
        val bmpHeader = "BM\u0000\u0000".toByteArray()
        val icoHeader = byteArrayOf(0x00, 0x00, 0x01, 0x00)
        val heicHeader = byteArrayOf(0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70)

        assertEquals("image/png", AndroidClipboardBridge.sniffImageMimeType(pngHeader))
        assertEquals("image/jpeg", AndroidClipboardBridge.sniffImageMimeType(jpegHeader))
        assertEquals("image/gif", AndroidClipboardBridge.sniffImageMimeType(gifHeader))
        assertEquals("image/webp", AndroidClipboardBridge.sniffImageMimeType(webpHeader))
        assertEquals("image/bmp", AndroidClipboardBridge.sniffImageMimeType(bmpHeader))
        assertEquals("image/x-icon", AndroidClipboardBridge.sniffImageMimeType(icoHeader))
        assertNull(AndroidClipboardBridge.sniffImageMimeType(heicHeader))

        // Standard 12MP camera photo remains full-resolution.
        assertEquals(4000 to 3000, AndroidClipboardBridge.computeConstrainedTargetSize(4000, 3000))
        // Oversized 108MP photo scales down proportionally inside pixel & dimension caps.
        val (scaledW, scaledH) = AndroidClipboardBridge.computeConstrainedTargetSize(12_000, 9_000)
        assertTrue(scaledW <= AndroidClipboardBridge.MAX_TRANSCODE_DIMENSION)
        assertTrue(scaledH <= AndroidClipboardBridge.MAX_TRANSCODE_DIMENSION)
        assertTrue(scaledW.toLong() * scaledH.toLong() <= AndroidClipboardBridge.MAX_TRANSCODE_PIXELS)
        assertTrue(AndroidClipboardBridge.computeInSampleSize(12_000, 9_000) >= 4)
        assertEquals(1, AndroidClipboardBridge.computeInSampleSize(4000, 3000))
    }

    @Test
    fun resolvesImageMimesForExoticExtensionsAndDotfilesSafely() {
        assertEquals("image/avif", FileActionLauncher.mimeTypeForFileName("photo.avif"))
        assertEquals("image/x-icon", FileActionLauncher.mimeTypeForFileName("favicon.ico"))
        assertEquals("image/svg+xml", FileActionLauncher.mimeTypeForFileName("diagram.svg"))
        assertEquals("image/tiff", FileActionLauncher.mimeTypeForFileName("scan.tiff"))
        assertEquals("application/octet-stream", FileActionLauncher.mimeTypeForFileName(".gitignore"))
    }

    @Test
    fun extractsMultiSegmentSharedTextFromSendMultipleAndClipData() {
        val multi = ShareIntentParser.extractSharedText(
            action = Intent.ACTION_SEND_MULTIPLE,
            extraText = null,
            extraTextList = listOf("First paragraph", "   ", "Second paragraph"),
            clipTexts = emptyList(),
            hasUris = false,
        )
        assertEquals("First paragraph\nSecond paragraph", multi)

        val clipFallback = ShareIntentParser.extractSharedText(
            action = Intent.ACTION_SEND_MULTIPLE,
            extraText = null,
            extraTextList = null,
            clipTexts = listOf("Clip 1", "", "Clip 2"),
            hasUris = false,
        )
        assertEquals("Clip 1\nClip 2", clipFallback)

        val single = ShareIntentParser.extractSharedText(
            action = Intent.ACTION_SEND,
            extraText = "Hello single",
            extraTextList = listOf("Ignored on ACTION_SEND"),
            clipTexts = listOf("Clip ignored"),
            hasUris = false,
        )
        assertEquals("Hello single", single)

        val clipIgnoredWhenFilesPresent = ShareIntentParser.extractSharedText(
            action = Intent.ACTION_SEND_MULTIPLE,
            extraText = null,
            extraTextList = null,
            clipTexts = listOf("Filename caption"),
            hasUris = true,
        )
        assertNull(clipIgnoredWhenFilesPresent)
    }

    @Test
    fun cleansOrphanedSpoolFilesWhilePreservingActiveAndUnrelatedFiles() {
        val spoolDir = tempFolder.newFolder("transfer-spool")
        val orphan1 = java.io.File(spoolDir, "spool-orphan-1.tmp").apply { writeText("old1") }
        val orphan2 = java.io.File(spoolDir, "spool-orphan-2.tmp").apply { writeText("old2") }
        val active = java.io.File(spoolDir, "spool-active.tmp").apply { writeText("live") }
        val unrelated = java.io.File(spoolDir, "keep.txt").apply { writeText("keep") }

        val removed = ContentUriUploadResolver.cleanupOrphanedSpoolFiles(
            spoolRootDir = spoolDir,
            liveSpoolFiles = setOf(active),
        )

        assertEquals(2, removed)
        assertFalse(orphan1.exists())
        assertFalse(orphan2.exists())
        assertTrue(active.exists())
        assertTrue(unrelated.exists())
    }
}
