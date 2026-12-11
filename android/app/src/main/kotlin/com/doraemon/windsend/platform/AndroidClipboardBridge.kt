package com.doraemon.windsend.platform

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.doraemon.windsend.protocol.WireFrameCodec
import com.doraemon.windsend.protocol.transfer.TransferPathSanitizer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

sealed interface LocalClipboardContent {
    data object Empty : LocalClipboardContent

    data class Text(val text: String) : LocalClipboardContent

    data class Image(
        val uri: Uri,
        val mimeType: String,
    ) : LocalClipboardContent

    data class Files(
        val uris: List<Uri>,
    ) : LocalClipboardContent
}

class ClipboardImageTooLargeException(
    val actualBytes: Long,
    val maxBytes: Int,
) : IOException("Clipboard image exceeds ${maxBytes / (1024 * 1024)} MiB protocol limit ($actualBytes bytes)")

data class EncodedClipboardImage(
    val bytes: ByteArray,
    val mimeType: String,
    val fileExtension: String,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EncodedClipboardImage) return false
        return mimeType == other.mimeType &&
            fileExtension == other.fileExtension &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + fileExtension.hashCode()
        return result
    }
}

interface ClipboardBridge {
    fun readContent(): LocalClipboardContent

    fun readText(): String?

    suspend fun readImagePayload(uri: Uri, mimeType: String): EncodedClipboardImage

    fun writeText(label: String, text: String)

    suspend fun writeImageBytes(
        fileName: String,
        bytes: ByteArray,
        mimeType: String = "image/png",
    ): Uri?

    suspend fun writeImageFromUri(
        sourceUri: Uri,
        fileName: String,
        mimeType: String,
        maxBytes: Long = DEFAULT_MAX_CLIPBOARD_MIRROR_BYTES,
    ): Uri?

    companion object {
        const val DEFAULT_MAX_CLIPBOARD_MIRROR_BYTES: Long = 20L * 1024L * 1024L
    }
}

/**
 * Native Android clipboard adapter supporting text, image URIs, and file URIs without corrupting
 * image URIs via `coerceToText()`.
 *
 * Clipboard image writes intentionally publish a `FileProvider` URI from a small bounded cache
 * directory (`cacheDir/clipboard-share/`, capped at 3 files) rather than raw `MediaStore` or SAF
 * URIs: `MediaStore` does not allow third-party apps to grant temporary URI read permissions via
 * `ClipboardService`, whereas `FileProvider` grants reliably across Android 8–16 IMEs & chat apps.
 */
class AndroidClipboardBridge(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : ClipboardBridge {
    private val clipboardManager: ClipboardManager?
        get() = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager

    private val clipboardShareDir: File
        get() = File(context.cacheDir, CLIPBOARD_SHARE_DIR)

    override fun readContent(): LocalClipboardContent {
        val manager = clipboardManager ?: return LocalClipboardContent.Empty
        val clip = manager.primaryClip ?: return LocalClipboardContent.Empty
        if (clip.itemCount <= 0) return LocalClipboardContent.Empty

        val description = clip.description
        val uriItems = ArrayList<Pair<Uri, String?>>(clip.itemCount)
        for (index in 0 until clip.itemCount) {
            val uri = clip.getItemAt(index)?.uri ?: continue
            if (!isLocalStorageUriScheme(uri.scheme)) continue
            val resolvedMime = resolveUriMimeType(uri, description)
            uriItems.add(uri to resolvedMime)
        }
        if (uriItems.isNotEmpty()) {
            if (uriItems.size == 1) {
                val (uri, mime) = uriItems.first()
                if (mime != null && mime.startsWith("image/", ignoreCase = true)) {
                    return LocalClipboardContent.Image(uri = uri, mimeType = mime)
                }
            }
            return LocalClipboardContent.Files(uris = uriItems.map { it.first })
        }

        val firstItem = clip.getItemAt(0) ?: return LocalClipboardContent.Empty
        // Avoid coerceToText when an item carries a URI (already handled above) so content:// URIs
        // are never pushed as literal URI strings.
        val directText = firstItem.text?.toString()
        if (!directText.isNullOrEmpty()) {
            return LocalClipboardContent.Text(directText)
        }
        val coerced = runCatching { firstItem.coerceToText(context)?.toString() }.getOrNull()
        return if (!coerced.isNullOrEmpty()) {
            LocalClipboardContent.Text(coerced)
        } else {
            LocalClipboardContent.Empty
        }
    }

    override fun readText(): String? {
        return (readContent() as? LocalClipboardContent.Text)?.text
    }

    override suspend fun readImagePayload(uri: Uri, mimeType: String): EncodedClipboardImage =
        withContext(ioDispatcher) {
            val normalizedMime = mimeType.lowercase().substringBefore(';').trim()
            if (isServerSupportedImageMime(normalizedMime)) {
                val raw = readBoundedStream(uri, WireFrameCodec.DEFAULT_MAX_BODY_BYTES)
                return@withContext EncodedClipboardImage(
                    bytes = raw,
                    mimeType = normalizedMime,
                    fileExtension = extensionForImageMime(normalizedMime),
                )
            }

            // Modern Android devices may place HEIC/HEIF/AVIF images on the clipboard; transcode
            // to PNG so windSend-rs's `image::load_from_memory` always decodes them cleanly.
            val pngBytes = transcodeUriToPng(uri)
            if (pngBytes.size > WireFrameCodec.DEFAULT_MAX_BODY_BYTES) {
                throw ClipboardImageTooLargeException(
                    actualBytes = pngBytes.size.toLong(),
                    maxBytes = WireFrameCodec.DEFAULT_MAX_BODY_BYTES,
                )
            }
            EncodedClipboardImage(
                bytes = pngBytes,
                mimeType = MIME_PNG,
                fileExtension = "png",
            )
        }

    override fun writeText(label: String, text: String) {
        val manager = clipboardManager ?: return
        manager.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    override suspend fun writeImageBytes(
        fileName: String,
        bytes: ByteArray,
        mimeType: String,
    ): Uri? {
        if (bytes.isEmpty()) return null
        val contentUri = withContext(ioDispatcher) {
            val target = prepareClipboardCacheFile(fileName, mimeType)
            FileOutputStream(target).use { out ->
                out.write(bytes)
                out.flush()
            }
            pruneOldCacheFiles(keepFile = target)
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target)
        }
        return setClipboardUri(contentUri, mimeType)
    }

    override suspend fun writeImageFromUri(
        sourceUri: Uri,
        fileName: String,
        mimeType: String,
        maxBytes: Long,
    ): Uri? {
        val contentUri = withContext(ioDispatcher) {
            val resolver = context.contentResolver
            val input = resolver.openInputStream(sourceUri) ?: return@withContext null
            val target = prepareClipboardCacheFile(fileName, mimeType)
            var copied = 0L
            try {
                input.use { stream ->
                    FileOutputStream(target).use { out ->
                        val buffer = ByteArray(COPY_BUFFER_BYTES)
                        while (true) {
                            val read = stream.read(buffer)
                            if (read < 0) break
                            if (read == 0) continue
                            copied += read
                            if (copied > maxBytes) {
                                runCatching { target.delete() }
                                return@withContext null
                            }
                            out.write(buffer, 0, read)
                        }
                        out.flush()
                    }
                }
            } catch (err: Throwable) {
                runCatching { target.delete() }
                return@withContext null
            }
            if (copied == 0L) {
                runCatching { target.delete() }
                return@withContext null
            }
            pruneOldCacheFiles(keepFile = target)
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target)
        } ?: return null

        return setClipboardUri(contentUri, mimeType)
    }

    private suspend fun setClipboardUri(contentUri: Uri, mimeType: String): Uri? {
        val effectiveMime = mimeType.ifBlank { MIME_PNG }
        return withContext(mainDispatcher) {
            val manager = clipboardManager ?: return@withContext null
            val description = ClipDescription(CLIP_LABEL, arrayOf(effectiveMime))
            val clipData = ClipData(description, ClipData.Item(contentUri))
            manager.setPrimaryClip(clipData)
            contentUri
        }
    }

    private fun prepareClipboardCacheFile(rawFileName: String, mimeType: String): File {
        val dir = clipboardShareDir
        if (!dir.exists()) {
            dir.mkdirs()
        }
        val cleanBase = TransferPathSanitizer.sanitizeFileName(rawFileName, fallback = "clipboard")
        val withExt = if (cleanBase.contains('.')) {
            cleanBase
        } else {
            "$cleanBase.${extensionForImageMime(mimeType)}"
        }
        return File(dir, "${System.currentTimeMillis()}_$withExt")
    }

    private fun pruneOldCacheFiles(keepFile: File) {
        val files = clipboardShareDir.listFiles() ?: return
        if (files.size <= MAX_CLIPBOARD_CACHE_FILES) return
        files.sortedByDescending { it.lastModified() }
            .drop(MAX_CLIPBOARD_CACHE_FILES)
            .filter { it.absolutePath != keepFile.absolutePath }
            .forEach { runCatching { it.delete() } }
    }

    private fun readBoundedStream(uri: Uri, maxBytes: Int): ByteArray {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Unable to open clipboard image URI: $uri")
        return input.use { stream ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(COPY_BUFFER_BYTES)
            var total = 0
            while (true) {
                val read = stream.read(buf)
                if (read < 0) break
                if (read == 0) continue
                total += read
                if (total > maxBytes) {
                    throw ClipboardImageTooLargeException(
                        actualBytes = total.toLong(),
                        maxBytes = maxBytes,
                    )
                }
                out.write(buf, 0, read)
            }
            out.toByteArray()
        }
    }

    private fun transcodeUriToPng(uri: Uri): ByteArray {
        val bitmap: Bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } else {
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                ?: throw IOException("Unable to decode clipboard image from $uri")
        }
        return try {
            ByteArrayOutputStream().use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    throw IOException("Failed to encode clipboard image as PNG")
                }
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun resolveUriMimeType(uri: Uri, description: ClipDescription): String? {
        val fromResolver = runCatching { context.contentResolver.getType(uri) }.getOrNull()
            ?.takeIf { it.isNotBlank() && it != "*/*" }
        if (fromResolver != null) return fromResolver

        for (index in 0 until description.mimeTypeCount) {
            val candidate = description.getMimeType(index)
            if (candidate.startsWith("image/", ignoreCase = true)) {
                return candidate
            }
        }
        val ext = uri.lastPathSegment?.substringAfterLast('.', "")?.lowercase().orEmpty()
        if (ext.isNotEmpty()) {
            val fromExt = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            if (!fromExt.isNullOrBlank()) return fromExt
        }
        if (uri.scheme == ContentResolver.SCHEME_FILE && TransferPathSanitizer.isImageFileName(uri.path.orEmpty())) {
            return MIME_PNG
        }
        return null
    }

    companion object {
        private const val CLIP_LABEL: String = "WindSend"
        private const val CLIPBOARD_SHARE_DIR: String = "clipboard-share"
        private const val MAX_CLIPBOARD_CACHE_FILES: Int = 3
        private const val COPY_BUFFER_BYTES: Int = 64 * 1024
        private const val MIME_PNG: String = "image/png"

        private val SERVER_SUPPORTED_IMAGE_MIMES: Set<String> = setOf(
            "image/png",
            "image/jpeg",
            "image/jpg",
            "image/webp",
            "image/gif",
            "image/bmp",
            "image/x-ms-bmp",
            "image/x-icon",
            "image/vnd.microsoft.icon",
        )

        fun isLocalStorageUriScheme(scheme: String?): Boolean {
            return scheme.equals(ContentResolver.SCHEME_CONTENT, ignoreCase = true) ||
                scheme.equals(ContentResolver.SCHEME_FILE, ignoreCase = true)
        }

        fun isServerSupportedImageMime(mimeType: String): Boolean {
            return mimeType.lowercase().substringBefore(';').trim() in SERVER_SUPPORTED_IMAGE_MIMES
        }

        fun extensionForImageMime(mimeType: String): String {
            return when (mimeType.lowercase().substringBefore(';').trim()) {
                "image/jpeg", "image/jpg" -> "jpg"
                "image/webp" -> "webp"
                "image/gif" -> "gif"
                "image/bmp", "image/x-ms-bmp" -> "bmp"
                "image/x-icon", "image/vnd.microsoft.icon" -> "ico"
                else -> "png"
            }
        }
    }
}
