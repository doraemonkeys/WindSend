package com.doraemon.windsend.io

import com.doraemon.windsend.platform.AndroidClipboardBridge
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
}
