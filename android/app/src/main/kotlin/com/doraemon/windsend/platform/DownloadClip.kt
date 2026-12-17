package com.doraemon.windsend.platform

import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import com.doraemon.windsend.transfer.DownloadClipboardResult
import kotlinx.coroutines.CancellationException
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.CharacterCodingException

// Binder also carries metadata and encodes strings as UTF-16. Leave headroom even for ASCII.
internal const val MAX_INLINE_TEXT_BYTES = 256 * 1024

internal sealed interface DownloadClipRead {
    class Ready(val clip: RemoteClip) : DownloadClipRead
    class Failed(val outcome: DownloadClipboardResult, val error: Exception?) : DownloadClipRead
}

// Opening a descriptor doesn't guarantee a complete read. A denied clipboard grant belongs
// to a later stage and can still be recovered by mirroring the file.
internal inline fun readDownloadClip(item: SavedDownloadItem, open: () -> InputStream?): DownloadClipRead {
    val input = try {
        open()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        return DownloadClipRead.Failed(DownloadClipboardResult.SOURCE_UNAVAILABLE, error)
    } ?: return DownloadClipRead.Failed(DownloadClipboardResult.SOURCE_UNAVAILABLE, null)
    return try {
        DownloadClipRead.Ready(input.use { prepareDownloadClip(item, it) })
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: SecurityException) {
        DownloadClipRead.Failed(DownloadClipboardResult.SOURCE_UNAVAILABLE, error)
    } catch (error: Exception) {
        DownloadClipRead.Failed(DownloadClipboardResult.CONTENT_READ_FAILED, error)
    }
}

internal fun prepareDownloadClip(item: SavedDownloadItem, input: InputStream): RemoteClip {
    val file = RemoteClip.File(item.locationUri, item.mimeType, item.displayName, item.sizeBytes)
    val mime = item.mimeType.substringBefore(';').trim().lowercase()
    if (mime != "text/plain" && mime != "text/html") return file
    if (item.sizeBytes !in 1L..MAX_INLINE_TEXT_BYTES.toLong()) return file

    // Never publish a truncated prefix or substitute replacement characters for binary data.
    val bytes = ByteArray(item.sizeBytes.toInt())
    DataInputStream(input).readFully(bytes)
    if (input.read() != -1) throw IOException("Saved text length changed")
    val text = try {
        bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
    } catch (_: CharacterCodingException) {
        return file
    }
    if (text.isEmpty() || '\u0000' in text) return file
    return RemoteClip.Text(text)
}

internal fun RemoteClip.downloadResult(write: ClipboardWriteResult): DownloadClipboardResult = when (write) {
    ClipboardWriteResult.WRITTEN -> when (this) {
        is RemoteClip.Text -> DownloadClipboardResult.TEXT
        is RemoteClip.File -> DownloadClipboardResult.FILE
    }
    ClipboardWriteResult.NEWER_CLIP -> DownloadClipboardResult.NEWER_CLIP
    ClipboardWriteResult.UNVERIFIED_CLIP -> DownloadClipboardResult.UNVERIFIED_CLIP
    ClipboardWriteResult.FAILED -> DownloadClipboardResult.WRITE_FAILED
}
