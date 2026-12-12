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
import androidx.core.net.toUri
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.protocol.WireFrameCodec
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import com.doraemon.windsend.protocol.transfer.TransferPathSanitizer
import com.doraemon.windsend.transfer.DownloadClipboard
import com.doraemon.windsend.transfer.DownloadClipboardResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlin.math.floor
import kotlin.math.sqrt

sealed interface LocalClipboardContent {
    data object Empty : LocalClipboardContent

    data class Text(
        val text: String,
        val html: String? = null,
    ) : LocalClipboardContent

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
    /** Takes one snapshot and resolves it without blocking the caller on content providers. */
    suspend fun readContent(): LocalClipboardContent

    suspend fun readImagePayload(uri: Uri, mimeType: String): EncodedClipboardImage

    suspend fun readImagePng(
        uri: Uri,
        mimeType: String,
        maxBytes: Int = WireFrameCodec.DEFAULT_MAX_BODY_BYTES,
    ): ByteArray = readImagePayload(uri, mimeType).bytes

    fun writeText(label: String, text: String, opId: String? = null): Boolean

    fun writeTextWithHtml(label: String, text: String, html: String?): Boolean {
        return writeText(label, text)
    }

    fun addPrimaryClipChangedListener(listener: () -> Unit): () -> Unit = {}

    /**
     * Reads `ClipDescription.getTimestamp()` without accessing clip payload data, avoiding
     * Android 12+'s "pasted from your clipboard" toast when nothing has changed. Returns `null`
     * when unavailable or unsupported (`<= 0`).
     */
    fun readPrimaryClipTimestamp(): Long? = null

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
 * Committed downloads already have a durable URI. Providers that cannot delegate read access
 * through ClipboardService need a bounded FileProvider fallback.
 */
class AndroidClipboardBridge(
    private val context: Context,
    private val diagnostics: DiagnosticRecorder? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : ClipboardBridge, RemoteClipboard, DownloadClipboard {
    private val clipboardManager: ClipboardManager?
        get() = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager

    private val clipboardShareDir: File
        get() = File(context.cacheDir, CLIPBOARD_SHARE_DIR)

    override suspend fun readContent(): LocalClipboardContent {
        val clip = withContext(mainDispatcher) { clipboardManager?.primaryClip }
            ?: return LocalClipboardContent.Empty
        if (clip.itemCount == 0) return LocalClipboardContent.Empty

        // A ready-made string needs no provider access, conversion or worker round trip.
        // With multiple items a later URI must still take precedence over the first text.
        if (clip.itemCount == 1) {
            val item = clip.getItemAt(0)
            val text = item.text
            if (item.uri == null && text is String && text.isNotEmpty() && item.htmlText.isNullOrEmpty()) {
                return LocalClipboardContent.Text(text)
            }
        }
        return withContext(ioDispatcher) { resolveContent(clip) }
    }

    private suspend fun resolveContent(clip: ClipData): LocalClipboardContent {
        val uris = ArrayList<Uri>(clip.itemCount)
        for (index in 0 until clip.itemCount) {
            val uri = clip.getItemAt(index)?.uri ?: continue
            if (isLocalStorageUriScheme(uri.scheme)) uris.add(uri)
        }
        if (uris.isEmpty()) return resolveText(clip.getItemAt(0))

        val imageMime = singleImageMime(uris) { resolveUriMimeType(it, clip.description) }
        val content = if (imageMime != null) {
            LocalClipboardContent.Image(uris.single(), imageMime)
        } else {
            LocalClipboardContent.Files(uris)
        }
        diagnostics?.record(
            level = DiagnosticLevel.DEBUG,
            stage = DiagnosticStage.CLIPBOARD,
            event = "clipboard.read.uris",
            opId = currentDiagnosticOpId(),
            fields = mapOf(
                "uriCount" to uris.size.toString(),
                "kind" to if (content is LocalClipboardContent.Image) "image" else "files",
                "mimeLookup" to (uris.size == 1).toString(),
            ),
        )
        return content
    }

    private fun resolveText(firstItem: ClipData.Item): LocalClipboardContent {
        val text = firstItem.text?.toString()?.takeIf { it.isNotEmpty() }
            ?: runCatching { firstItem.coerceToText(context)?.toString() }.getOrNull()
        if (text.isNullOrEmpty()) return LocalClipboardContent.Empty
        return LocalClipboardContent.Text(text, firstItem.htmlText?.takeIf { it.isNotBlank() })
    }

    override suspend fun readImagePayload(uri: Uri, mimeType: String): EncodedClipboardImage =
        withContext(ioDispatcher) {
            val normalizedMime = normalizeMime(mimeType)
            // Sniff magic bytes when caller only knows wildcard `image/*` or an unrecognized MIME
            // so standard PNG/JPEG/WEBP clipboard images avoid unnecessary software bitmap decoding.
            val effectiveMime = if (isServerSupportedImageMime(normalizedMime)) {
                normalizedMime
            } else {
                sniffUriImageMime(uri)?.takeIf(::isServerSupportedImageMime) ?: normalizedMime
            }
            if (isServerSupportedImageMime(effectiveMime)) {
                val raw = readBoundedStream(uri, WireFrameCodec.DEFAULT_MAX_BODY_BYTES)
                return@withContext EncodedClipboardImage(
                    bytes = raw,
                    mimeType = effectiveMime,
                    fileExtension = extensionForImageMime(effectiveMime),
                )
            }

            // Modern Android devices may place HEIC/HEIF/AVIF images on the clipboard; transcode
            // to PNG with bounded pixel dimensions so windSend-rs always decodes cleanly without OOM.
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

    override suspend fun readImagePng(uri: Uri, mimeType: String, maxBytes: Int): ByteArray =
        withContext(ioDispatcher) {
            val normalizedMime = normalizeMime(mimeType)
            val effectiveMime = if (normalizedMime == MIME_PNG) {
                MIME_PNG
            } else {
                sniffUriImageMime(uri) ?: normalizedMime
            }
            if (effectiveMime == MIME_PNG) {
                return@withContext readBoundedStream(uri, maxBytes)
            }
            val pngBytes = transcodeUriToPng(uri)
            if (pngBytes.size > maxBytes) {
                throw ClipboardImageTooLargeException(
                    actualBytes = pngBytes.size.toLong(),
                    maxBytes = maxBytes,
                )
            }
            pngBytes
        }

    override fun writeText(label: String, text: String, opId: String?): Boolean =
        clipboardManager?.setTextClip(label, text, opId) ?: false

    private fun ClipboardManager.setTextClip(label: String, text: String, opId: String?): Boolean {
        return setPrimaryClipSafely(
            manager = this,
            clip = ClipData.newPlainText(label, text),
            kind = "text",
            charLength = text.length,
            opId = opId,
        )
    }

    override fun writeTextWithHtml(label: String, text: String, html: String?): Boolean {
        val manager = clipboardManager ?: return false
        if (!html.isNullOrBlank()) {
            val wroteHtml = setPrimaryClipSafely(
                manager = manager,
                clip = ClipData.newHtmlText(label, text, html),
                kind = "html_text",
                charLength = text.length + html.length,
            )
            if (wroteHtml) return true
            // Fall back to plain text when rich HTML pushes the Binder parcel over Android's ~1 MiB limit.
        }
        return manager.setTextClip(label, text, opId = null)
    }

    override fun addPrimaryClipChangedListener(listener: () -> Unit): () -> Unit {
        val manager = clipboardManager ?: return {}
        val platformListener = ClipboardManager.OnPrimaryClipChangedListener { listener() }
        manager.addPrimaryClipChangedListener(platformListener)
        var removed = false
        return {
            if (!removed) {
                removed = true
                runCatching { manager.removePrimaryClipChangedListener(platformListener) }
            }
        }
    }

    override fun readPrimaryClipTimestamp(): Long? {
        val manager = clipboardManager ?: return null
        val ts = runCatching { manager.primaryClipDescription?.timestamp }.getOrNull() ?: return null
        return ts.takeIf { it > 0L }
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

    override suspend fun publish(item: SavedDownloadItem, requestedAtMillis: Long): DownloadClipboardResult {
        val uri = item.locationUri.toUri()
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return DownloadClipboardResult.FAILED
        val clip = withContext(ioDispatcher) {
            context.contentResolver.openInputStream(uri)?.use { prepareDownloadClip(item, it) }
        } ?: return DownloadClipboardResult.FAILED

        val result = publishWithMirror(clip, requestedAtMillis, ClipboardBridge.DEFAULT_MAX_CLIPBOARD_MIRROR_BYTES)
        return clip.downloadResult(result)
    }

    override suspend fun publish(clip: RemoteClip, requestedAtMillis: Long): ClipboardWriteResult {
        // Received images already have a durable URI. Only a denied grant warrants a second
        // disk copy, bounded by the same limit as the original in-memory protocol response.
        return publishWithMirror(clip, requestedAtMillis, WireFrameCodec.DEFAULT_MAX_BODY_BYTES.toLong())
    }

    private suspend fun publishWithMirror(
        clip: RemoteClip,
        requestedAtMillis: Long,
        mirrorLimit: Long,
    ): ClipboardWriteResult {
        val opId = currentDiagnosticOpId()
        val kind = if (clip is RemoteClip.Text) "text" else "file_uri"
        var failure: Exception? = null
        var fallback = false
        val result = try {
            clip.publish(mirrorLimit, write = { writeRemoteClip(it, requestedAtMillis, opId) }) { file ->
                fallback = true
                mirrorFile(file.uri.toUri(), file.displayName, file.mimeType, mirrorLimit)?.toString()
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            // Storage and the peer exchange have committed. Never repeat them for a clipboard error.
            failure = err
            ClipboardWriteResult.FAILED
        }
        diagnostics?.record(
            level = if (result == ClipboardWriteResult.FAILED) DiagnosticLevel.WARN else DiagnosticLevel.INFO,
            stage = DiagnosticStage.CLIPBOARD,
            event = "clipboard.remote.publish",
            opId = opId,
            fields = buildMap {
                put("kind", kind)
                put("outcome", result.name)
                put("mirror", fallback.toString())
                failure?.let { put("errorType", it.javaClass.simpleName) }
            },
        )
        return result
    }

    private suspend fun writeRemoteClip(
        clip: RemoteClip,
        requestedAtMillis: Long,
        opId: String?,
    ): ClipboardWriteResult = withContext(mainDispatcher) {
        val manager = clipboardManager ?: return@withContext ClipboardWriteResult.UNVERIFIED_CLIP
        val metadata = context.readPrimaryClipMetadata(manager)
        if (metadata is PrimaryClipMetadata.Unavailable) {
            diagnostics?.record(
                level = DiagnosticLevel.DEBUG,
                stage = DiagnosticStage.CLIPBOARD,
                event = "clipboard.remote.unverified",
                opId = opId,
                fields = mapOf("reason" to metadata.name),
            )
        }
        metadata.publishIfCurrent(requestedAtMillis) {
            when (clip) {
                is RemoteClip.Text -> manager.setTextClip(CLIP_LABEL, clip.value, opId)
                is RemoteClip.File -> manager.setUriClip(clip.uri.toUri(), clip.mimeType, opId)
            }
        }
    }

    override suspend fun writeImageFromUri(
        sourceUri: Uri,
        fileName: String,
        mimeType: String,
        maxBytes: Long,
    ): Uri? {
        val mirror = try {
            mirrorFile(sourceUri, fileName, mimeType, maxBytes)
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            diagnostics?.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.CLIPBOARD,
                event = "clipboard.image.mirror_failed",
                opId = currentDiagnosticOpId(),
                fields = mapOf("errorType" to err.javaClass.simpleName),
            )
            null
        } ?: return null
        return setClipboardUri(mirror, mimeType)
    }

    private suspend fun mirrorFile(sourceUri: Uri, fileName: String, mimeType: String, maxBytes: Long): Uri? =
        withContext(ioDispatcher) {
            val resolver = context.contentResolver
            val target = prepareClipboardCacheFile(fileName, mimeType)
            val input = resolver.openInputStream(sourceUri) ?: return@withContext null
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
                throw err
            }
            if (copied == 0L) {
                runCatching { target.delete() }
                return@withContext null
            }
            pruneOldCacheFiles(keepFile = target)
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target, fileName)
        }

    private suspend fun setClipboardUri(contentUri: Uri, mimeType: String): Uri? =
        withContext(mainDispatcher) {
            val manager = clipboardManager ?: return@withContext null
            if (manager.setUriClip(contentUri, mimeType, currentDiagnosticOpId())) contentUri else null
        }

    private fun ClipboardManager.setUriClip(contentUri: Uri, mimeType: String, opId: String?): Boolean {
        val effectiveMime = mimeType.ifBlank { FileActionLauncher.DEFAULT_MIME_TYPE }
        val description = ClipDescription(CLIP_LABEL, arrayOf(effectiveMime))
        return setPrimaryClipSafely(
            manager = this,
            clip = ClipData(description, ClipData.Item(contentUri)),
            kind = "file_uri",
            opId = opId,
            charLength = null,
        )
    }

    private fun setPrimaryClipSafely(
        manager: ClipboardManager,
        clip: ClipData,
        kind: String,
        charLength: Int?,
        opId: String? = null,
    ): Boolean {
        return try {
            manager.setPrimaryClip(clip)
            true
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            val fields = buildMap {
                put("kind", kind)
                if (charLength != null) put("charLength", charLength.toString())
                put("errorType", err::class.java.simpleName)
                err.cause?.let { put("causeType", it::class.java.simpleName) }
                put("errorMessage", err.message ?: "no message")
            }
            diagnostics?.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.CLIPBOARD,
                event = "clipboard.write.failed",
                opId = opId,
                fields = fields,
            )
            false
        }
    }

    private fun prepareClipboardCacheFile(rawFileName: String, mimeType: String): File {
        val dir = clipboardShareDir
        if (!dir.exists()) {
            dir.mkdirs()
        }
        val cleanBase = TransferPathSanitizer.sanitizeFileName(rawFileName, fallback = "clipboard")
        val withExt = if (cleanBase.contains('.') || !mimeType.startsWith("image/")) {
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
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val (targetW, targetH) = computeConstrainedTargetSize(info.size.width, info.size.height)
                if (targetW > 0 && targetH > 0 && (targetW != info.size.width || targetH != info.size.height)) {
                    decoder.setTargetSize(targetW, targetH)
                }
            }
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            val sampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight)
            val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOptions) }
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

    private fun sniffUriImageMime(uri: Uri): String? {
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val header = ByteArray(IMAGE_MAGIC_HEADER_BYTES)
                var readTotal = 0
                while (readTotal < header.size) {
                    val n = stream.read(header, readTotal, header.size - readTotal)
                    if (n < 0) break
                    readTotal += n
                }
                sniffImageMimeType(header, readTotal)
            }
        }.getOrNull()
    }

    private fun resolveUriMimeType(uri: Uri, description: ClipDescription): String? {
        var sawWildcardImage = false
        val fromResolver = runCatching { context.contentResolver.getType(uri) }.getOrNull()
            ?.let(::normalizeMime)
            ?.takeIf { it.isNotEmpty() && it != "*/*" }
        if (fromResolver != null) {
            if (fromResolver == MIME_IMAGE_WILDCARD) {
                sawWildcardImage = true
            } else {
                return fromResolver
            }
        }

        for (index in 0 until description.mimeTypeCount) {
            val candidate = normalizeMime(description.getMimeType(index))
            if (isConcreteImageMime(candidate)) {
                return candidate
            }
            if (candidate == MIME_IMAGE_WILDCARD) {
                sawWildcardImage = true
            }
        }

        val lastSegment = uri.lastPathSegment.orEmpty()
        val dotIdx = lastSegment.lastIndexOf('.')
        if (dotIdx > 0 && dotIdx < lastSegment.lastIndex) {
            val ext = lastSegment.substring(dotIdx + 1).lowercase()
            val fromExt = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                ?.let(::normalizeMime)
                ?.takeIf { it.isNotEmpty() && it != "*/*" }
            if (fromExt != null) return fromExt
        }
        if (sawWildcardImage) {
            return MIME_IMAGE_WILDCARD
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
        private const val IMAGE_MAGIC_HEADER_BYTES: Int = 16
        private const val MIME_PNG: String = "image/png"
        private const val MIME_IMAGE_WILDCARD: String = "image/*"
        internal const val MAX_TRANSCODE_PIXELS: Long = 25_000_000L
        internal const val MAX_TRANSCODE_DIMENSION: Int = 6_000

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

        fun normalizeMime(mimeType: String?): String {
            return mimeType?.lowercase()?.substringBefore(';')?.trim().orEmpty()
        }

        fun isConcreteImageMime(mimeType: String?): Boolean {
            val normalized = normalizeMime(mimeType)
            return normalized.startsWith("image/") && normalized != MIME_IMAGE_WILDCARD
        }

        fun sniffImageMimeType(header: ByteArray, length: Int = header.size): String? {
            val len = minOf(length, header.size)
            if (len >= 8 &&
                header[0] == 0x89.toByte() &&
                header[1] == 0x50.toByte() &&
                header[2] == 0x4E.toByte() &&
                header[3] == 0x47.toByte() &&
                header[4] == 0x0D.toByte() &&
                header[5] == 0x0A.toByte() &&
                header[6] == 0x1A.toByte() &&
                header[7] == 0x0A.toByte()
            ) {
                return MIME_PNG
            }
            if (len >= 3 &&
                header[0] == 0xFF.toByte() &&
                header[1] == 0xD8.toByte() &&
                header[2] == 0xFF.toByte()
            ) {
                return "image/jpeg"
            }
            if (len >= 6 &&
                header[0] == 'G'.code.toByte() &&
                header[1] == 'I'.code.toByte() &&
                header[2] == 'F'.code.toByte() &&
                header[3] == '8'.code.toByte() &&
                (header[4] == '7'.code.toByte() || header[4] == '9'.code.toByte()) &&
                header[5] == 'a'.code.toByte()
            ) {
                return "image/gif"
            }
            if (len >= 12 &&
                header[0] == 'R'.code.toByte() &&
                header[1] == 'I'.code.toByte() &&
                header[2] == 'F'.code.toByte() &&
                header[3] == 'F'.code.toByte() &&
                header[8] == 'W'.code.toByte() &&
                header[9] == 'E'.code.toByte() &&
                header[10] == 'B'.code.toByte() &&
                header[11] == 'P'.code.toByte()
            ) {
                return "image/webp"
            }
            if (len >= 2 && header[0] == 'B'.code.toByte() && header[1] == 'M'.code.toByte()) {
                return "image/bmp"
            }
            if (len >= 4 &&
                header[0] == 0x00.toByte() &&
                header[1] == 0x00.toByte() &&
                header[2] == 0x01.toByte() &&
                header[3] == 0x00.toByte()
            ) {
                return "image/x-icon"
            }
            return null
        }

        fun computeConstrainedTargetSize(
            width: Int,
            height: Int,
            maxPixels: Long = MAX_TRANSCODE_PIXELS,
            maxDimension: Int = MAX_TRANSCODE_DIMENSION,
        ): Pair<Int, Int> {
            if (width <= 0 || height <= 0) return width to height
            val maxSide = maxOf(width, height)
            val pixelCount = width.toLong() * height.toLong()
            if (maxSide <= maxDimension && pixelCount <= maxPixels) {
                return width to height
            }
            val dimScale = if (maxSide > maxDimension) maxDimension.toDouble() / maxSide.toDouble() else 1.0
            val pixelScale = if (pixelCount > maxPixels) sqrt(maxPixels.toDouble() / pixelCount.toDouble()) else 1.0
            val scale = minOf(dimScale, pixelScale)
            val targetW = floor(width.toDouble() * scale).toInt().coerceAtLeast(1)
            val targetH = floor(height.toDouble() * scale).toInt().coerceAtLeast(1)
            return targetW to targetH
        }

        fun computeInSampleSize(
            width: Int,
            height: Int,
            maxPixels: Long = MAX_TRANSCODE_PIXELS,
            maxDimension: Int = MAX_TRANSCODE_DIMENSION,
        ): Int {
            if (width <= 0 || height <= 0) return 1
            var sample = 1
            while (true) {
                val sampledW = (width / sample).coerceAtLeast(1)
                val sampledH = (height / sample).coerceAtLeast(1)
                if (maxOf(sampledW, sampledH) <= maxDimension &&
                    sampledW.toLong() * sampledH.toLong() <= maxPixels
                ) {
                    return sample
                }
                sample *= 2
            }
        }

        // Upload preparation owns per-file metadata for batches, even when every URI is an image.
        internal inline fun <T : Any> singleImageMime(uris: List<T>, resolveMime: (T) -> String?): String? =
            uris.singleOrNull()?.let(resolveMime)?.takeIf { it.startsWith("image/", ignoreCase = true) }

        fun isLocalStorageUriScheme(scheme: String?): Boolean {
            return scheme.equals(ContentResolver.SCHEME_CONTENT, ignoreCase = true) ||
                scheme.equals(ContentResolver.SCHEME_FILE, ignoreCase = true)
        }

        fun isServerSupportedImageMime(mimeType: String): Boolean {
            return normalizeMime(mimeType) in SERVER_SUPPORTED_IMAGE_MIMES
        }

        fun extensionForImageMime(mimeType: String): String {
            return when (normalizeMime(mimeType)) {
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
