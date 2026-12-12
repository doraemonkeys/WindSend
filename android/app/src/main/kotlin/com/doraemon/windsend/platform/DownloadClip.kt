package com.doraemon.windsend.platform

import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import com.doraemon.windsend.transfer.DownloadClipboardResult
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.CharacterCodingException

// Binder also carries metadata and encodes strings as UTF-16. Leave headroom even for ASCII.
internal const val MAX_INLINE_TEXT_BYTES = 256 * 1024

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
    ClipboardWriteResult.FAILED -> DownloadClipboardResult.FAILED
}
