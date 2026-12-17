package com.doraemon.windsend.platform

import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import com.doraemon.windsend.transfer.DownloadClipboardResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

class DownloadClipTest {
    private val sample = SavedDownloadItem(
        displayName = "sample.txt",
        relativePath = "sample.txt",
        sizeBytes = 25,
        bucket = DownloadTargetBucket.FILES,
        locationUri = "content://downloads/42",
        mimeType = "text/plain",
    )

    @Test
    fun publishesEntireUtf8BodyWithoutTrimmingOrLeakingBom() {
        for (text in listOf("audit-clipboard-file-828a", " 换行\r\n🌱 ", "<em>Hello</em>")) {
            val mime = if (text.startsWith('<')) "TEXT/HTML; charset=utf-8" else "text/plain"
            val bytes = ("\uFEFF" + text).encodeToByteArray()
            val item = sample.copy(sizeBytes = bytes.size.toLong(), mimeType = mime)
            assertEquals(RemoteClip.Text(text), prepareDownloadClip(item, bytes.inputStream()))
        }
    }

    @Test
    fun binaryEmptyOrUndecodableTextStaysAFile() {
        for (bytes in listOf(byteArrayOf(), byteArrayOf(0), byteArrayOf(0xC3.toByte(), 0x28))) {
            val item = sample.copy(sizeBytes = bytes.size.toLong())
            assertEquals(fileClip(item), prepareDownloadClip(item, bytes.inputStream()))
        }
    }

    @Test
    fun fileUriPreparationDoesNotReadFileBodies() {
        val unreadable = object : InputStream() {
            override fun read(): Int = error("unexpected read")
        }
        val items = listOf(
            sample.copy(sizeBytes = MAX_INLINE_TEXT_BYTES + 1L),
            sample.copy(mimeType = "application/pdf"),
            sample.copy(mimeType = "video/mp4", sizeBytes = Long.MAX_VALUE),
            sample.copy(mimeType = "image/jpeg", bucket = DownloadTargetBucket.IMAGES),
        )
        for (item in items) assertEquals(fileClip(item), prepareDownloadClip(item, unreadable))
    }

    @Test
    fun mismatchedProviderLengthsCannotPublishPartialText() {
        for (size in listOf(24, 26)) {
            assertThrows(IOException::class.java) {
                prepareDownloadClip(sample, ByteArray(size) { 'a'.code.toByte() }.inputStream())
            }
        }
    }

    @Test
    fun lostSourceIsReportedFromOneOpenWithoutTryingToWrite() {
        val missing = listOf<() -> InputStream?>(
            { null }, { throw FileNotFoundException() }, { throw SecurityException() },
        )
        for (provider in missing) {
            var opens = 0
            val result = readDownloadClip(sample) {
                opens++
                provider()
            } as DownloadClipRead.Failed
            assertEquals(DownloadClipboardResult.SOURCE_UNAVAILABLE, result.outcome)
            assertEquals(1, opens)
        }
    }

    @Test
    fun openedTextThatChangesOrFailsMidReadDoesNotReachTheClipboard() {
        val broken = object : InputStream() {
            override fun read(): Int = throw IOException("provider disconnected")
        }
        for (input in listOf(ByteArray(24).inputStream(), ByteArray(26).inputStream(), broken)) {
            val result = readDownloadClip(sample) { input } as DownloadClipRead.Failed
            assertEquals(DownloadClipboardResult.CONTENT_READ_FAILED, result.outcome)
        }
    }

    @Test
    fun successfulReadOpensTheProviderOnlyOnce() {
        val text = "a".repeat(sample.sizeBytes.toInt())
        var opens = 0
        val result = readDownloadClip(sample) {
            opens++
            text.byteInputStream()
        } as DownloadClipRead.Ready
        assertEquals(1, opens)
        assertEquals(RemoteClip.Text(text), result.clip)
    }

    @Test
    fun cancelledReadIsNeverTranslatedIntoAFileError() {
        val cancelled = object : InputStream() {
            override fun read(): Int = throw CancellationException()
        }
        for (open in listOf<() -> InputStream>({ throw CancellationException() }, { cancelled })) {
            assertThrows(CancellationException::class.java) {
                readDownloadClip(sample, open)
            }
        }
    }

    @Test
    fun onlyDeniedFileGrantsUseTheBoundedMirror() = runBlocking {
        val file = fileClip(sample.copy(mimeType = "application/pdf"))
        val attempts = mutableListOf<RemoteClip>()
        val result = file.publish(ClipboardBridge.DEFAULT_MAX_CLIPBOARD_MIRROR_BYTES, write = {
            attempts.add(it)
            if (it == file) ClipboardWriteResult.FAILED else ClipboardWriteResult.WRITTEN
        }) { "content://local/1" }
        assertEquals(ClipboardWriteResult.WRITTEN, result)
        assertEquals(listOf(file, file.copy(uri = "content://local/1")), attempts)

        val large = file.copy(sizeBytes = ClipboardBridge.DEFAULT_MAX_CLIPBOARD_MIRROR_BYTES + 1)
        for ((clip, outcome) in listOf(
            file to ClipboardWriteResult.WRITTEN,
            file to ClipboardWriteResult.NEWER_CLIP,
            file to ClipboardWriteResult.UNVERIFIED_CLIP,
            large to ClipboardWriteResult.FAILED,
            RemoteClip.Text("hello") to ClipboardWriteResult.FAILED,
        )) {
            val actual = clip.publish(ClipboardBridge.DEFAULT_MAX_CLIPBOARD_MIRROR_BYTES, write = { outcome }) {
                error("unexpected mirror")
            }
            assertEquals(outcome, actual)
        }
    }

    @Test
    fun switchingAppsDuringMirrorPreventsRetryFromOverwritingTheOtherApp() = runBlocking {
        val clip = fileClip(sample.copy(mimeType = "application/pdf"))
        var focused = true
        var writes = 0
        val result = clip.publish(ClipboardBridge.DEFAULT_MAX_CLIPBOARD_MIRROR_BYTES, write = {
            val metadata = readPrimaryClipMetadata(
                descriptionTimestamp = { null },
                focusAllowsRead = { focused },
                isDeviceLocked = { false },
                hasPrimaryClip = { false },
            )
            metadata.publishIfCurrent(requestedAtMillis = 1234L) {
                writes++
                false
            }
        }) {
            focused = false
            "content://local/1"
        }
        assertEquals(1, writes)
        assertEquals(ClipboardWriteResult.UNVERIFIED_CLIP, result)
    }

    @Test
    fun onlySuccessfulWritesClaimToHaveCopiedThePreparedType() {
        val file = fileClip(sample)
        val text = RemoteClip.Text("hello")
        assertEquals(DownloadClipboardResult.FILE, file.downloadResult(ClipboardWriteResult.WRITTEN))
        assertEquals(DownloadClipboardResult.TEXT, text.downloadResult(ClipboardWriteResult.WRITTEN))
        for (clip in listOf(file, text)) {
            assertEquals(DownloadClipboardResult.NEWER_CLIP, clip.downloadResult(ClipboardWriteResult.NEWER_CLIP))
            assertEquals(DownloadClipboardResult.UNVERIFIED_CLIP, clip.downloadResult(ClipboardWriteResult.UNVERIFIED_CLIP))
            assertEquals(DownloadClipboardResult.WRITE_FAILED, clip.downloadResult(ClipboardWriteResult.FAILED))
        }
    }

    private fun fileClip(item: SavedDownloadItem) =
        RemoteClip.File(item.locationUri, item.mimeType, item.displayName, item.sizeBytes)
}
