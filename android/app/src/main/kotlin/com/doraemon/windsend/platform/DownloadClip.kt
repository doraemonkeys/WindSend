package com.doraemon.windsend.platform

import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import com.doraemon.windsend.transfer.DownloadClipboardResult
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.CharacterCodingException

internal sealed interface DownloadClip {
    data class Text(val value: String) : DownloadClip
    data class File(val uri: String, val mimeType: String, val sizeBytes: Long) : DownloadClip
}

// Binder also carries metadata and encodes strings as UTF-16. Leave headroom even for ASCII.
internal const val MAX_INLINE_TEXT_BYTES = 256 * 1024

internal fun prepareDownloadClip(item: SavedDownloadItem, input: InputStream): DownloadClip {
    val file = DownloadClip.File(item.locationUri, item.mimeType, item.sizeBytes)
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
    return DownloadClip.Text(text)
}

internal inline fun PrimaryClipMetadata.publishIfCurrent(
    requestedAtMillis: Long,
    write: () -> DownloadClipboardResult,
): DownloadClipboardResult = when (this) {
    PrimaryClipMetadata.Empty -> write()
    is PrimaryClipMetadata.Unavailable -> DownloadClipboardResult.UNVERIFIED_CLIP
    is PrimaryClipMetadata.Timestamped ->
        if (timestampMillis > requestedAtMillis) DownloadClipboardResult.NEWER_CLIP else write()
}

internal suspend fun DownloadClip.publish(
    write: suspend (DownloadClip) -> DownloadClipboardResult,
    mirror: suspend () -> String?,
): DownloadClipboardResult {
    val direct = write(this)
    if (this !is DownloadClip.File || direct != DownloadClipboardResult.FAILED ||
        sizeBytes > ClipboardBridge.DEFAULT_MAX_CLIPBOARD_MIRROR_BYTES
    ) return direct

    // Providers may allow the app to read a document but deny the clipboard a delegated grant.
    val localUri = mirror() ?: return DownloadClipboardResult.FAILED
    return write(copy(uri = localUri))
}
