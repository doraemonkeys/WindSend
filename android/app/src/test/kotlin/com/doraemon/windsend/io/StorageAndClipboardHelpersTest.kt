package com.doraemon.windsend.io

import android.content.Intent
import com.doraemon.windsend.platform.AndroidClipboardBridge
import com.doraemon.windsend.platform.FileActionLauncher
import com.doraemon.windsend.runtime.DiagnosticExportManager
import com.doraemon.windsend.share.ShareIntentParser
import com.doraemon.windsend.transfer.TransferForegroundService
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
    fun probesMimeOnlyForASingleLocalClipboardUri() {
        val image = "content://photos/1"
        val probes = mutableListOf<String>()
        fun classify(uris: List<String>, mime: String?) =
            AndroidClipboardBridge.singleImageMime(uris) { uri ->
                probes.add(uri)
                mime
            }

        assertNull(classify(emptyList(), "image/png"))
        assertNull(classify(listOf(image, image), "image/png"))
        assertNull(classify(List(32) { "content://photos/$it" }, "image/png"))
        assertTrue(probes.isEmpty())

        assertEquals("image/png", classify(listOf(image), "image/png"))
        assertEquals(listOf(image), probes)
        assertEquals("image/*", classify(listOf(image), "image/*"))
        assertNull(classify(listOf(image), "application/pdf"))
        assertNull(classify(listOf(image), null))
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
        assertEquals("text/plain", FileActionLauncher.mimeTypeForFileName("notes.txt"))
        assertEquals("text/markdown", FileActionLauncher.mimeTypeForFileName("README.md"))
        assertEquals("text/x-log", FileActionLauncher.mimeTypeForFileName("app.log"))

        // Storage MIME must never coerce .md/.log to text/plain (which makes Android append .txt).
        assertEquals("text/plain", FileActionLauncher.storageMimeTypeForFileName("notes.txt"))
        assertEquals("application/octet-stream", FileActionLauncher.storageMimeTypeForFileName("README.md"))
        assertEquals("application/octet-stream", FileActionLauncher.storageMimeTypeForFileName("app.log"))
        assertEquals(
            listOf("text/markdown", "text/plain", "*/*"),
            FileActionLauncher.buildOpenMimeCandidates("text/markdown"),
        )
        assertEquals(
            listOf("text/x-log", "text/plain", "*/*"),
            FileActionLauncher.buildOpenMimeCandidates("text/x-log"),
        )
        assertEquals(
            listOf("text/plain", "*/*"),
            FileActionLauncher.buildOpenMimeCandidates("text/plain"),
        )
    }

    @Test
    fun rejectsZeroCursorSizeForNonSeekableUploadsAndAppendsVirtualExportExtension() {
        assertNull(ContentUriUploadResolver.sequentialSizeHint(0L, isVirtualDocument = false))
        assertNull(ContentUriUploadResolver.sequentialSizeHint(-1L, isVirtualDocument = false))
        assertNull(ContentUriUploadResolver.sequentialSizeHint(null, isVirtualDocument = false))
        assertNull(ContentUriUploadResolver.sequentialSizeHint(1024L, isVirtualDocument = true))
        assertEquals(1024L, ContentUriUploadResolver.sequentialSizeHint(1024L, isVirtualDocument = false))

        assertEquals(
            "Quarterly Plan.pdf" to "Docs/Quarterly Plan.pdf",
            ContentUriUploadResolver.resolveVirtualExportName("Quarterly Plan", "Docs/Quarterly Plan", "pdf"),
        )
        assertEquals(
            "Quarterly Plan.pdf" to "Quarterly Plan.pdf",
            ContentUriUploadResolver.resolveVirtualExportName("Quarterly Plan", "Quarterly Plan", ".pdf"),
        )
        assertEquals(
            "already.txt" to "already.txt",
            ContentUriUploadResolver.resolveVirtualExportName("already.txt", "already.txt", "pdf"),
        )
    }

    @Test
    fun filtersOnlyGrantableContentUrisForForegroundServiceRetention() {
        val filtered = TransferForegroundService.filterGrantableContentUriStrings(
            listOf(
                "file:///sdcard/Download/photo.jpg",
                "content://media/external/images/media/1",
                "CONTENT://com.example.provider/doc/2",
                "content://media/external/images/media/1",
                "https://example.com/a",
            ),
        )
        assertEquals(
            listOf(
                "content://media/external/images/media/1",
                "CONTENT://com.example.provider/doc/2",
            ),
            filtered,
        )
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

    @Test
    fun prunesDiagnosticExportsToBoundedCountAndExpiryWhilePreservingKeepTarget() {
        val exportDir = tempFolder.newFolder("diagnostics-export")
        val nowMs = 10_000_000_000L
        val hourMs = 60L * 60L * 1000L

        val f1 = java.io.File(exportDir, "windsend-diagnostics-1001.txt").apply {
            writeText("1")
            setLastModified(nowMs - 40L * hourMs)
        }
        val f2 = java.io.File(exportDir, "windsend-diagnostics-1002.txt").apply {
            writeText("2")
            setLastModified(nowMs - 30L * hourMs)
        }
        val f3 = java.io.File(exportDir, "windsend-diagnostics-1003.txt").apply {
            writeText("3")
            setLastModified(nowMs - 5L * hourMs)
        }
        val f4 = java.io.File(exportDir, "windsend-diagnostics-1004.txt").apply {
            writeText("4")
            setLastModified(nowMs - 2L * hourMs)
        }
        val f5 = java.io.File(exportDir, "windsend-diagnostics-1005.txt").apply {
            writeText("5")
            setLastModified(nowMs - 1L * hourMs)
        }
        val unrelated = java.io.File(exportDir, "notes.txt").apply { writeText("keep") }

        // After exporting f5: retain newest 3 (f3, f4, f5) and prune f1, f2.
        val prunedOnExport = DiagnosticExportManager.pruneExports(
            exportDir = exportDir,
            keepFile = f5,
            maxRetainedFiles = 3,
        )
        assertEquals(2, prunedOnExport)
        assertFalse(f1.exists())
        assertFalse(f2.exists())
        assertTrue(f3.exists())
        assertTrue(f4.exists())
        assertTrue(f5.exists())
        assertTrue(unrelated.exists())

        // Startup cleanup with 3h maxAge drops f3 (5h old) while keeping f4, f5 and unrelated.
        val prunedOnStartup = DiagnosticExportManager.pruneExports(
            exportDir = exportDir,
            keepFile = null,
            maxRetainedFiles = 3,
            nowEpochMs = nowMs,
            maxAgeMs = 3L * hourMs,
        )
        assertEquals(1, prunedOnStartup)
        assertFalse(f3.exists())
        assertTrue(f4.exists())
        assertTrue(f5.exists())
        assertTrue(unrelated.exists())
    }
}
