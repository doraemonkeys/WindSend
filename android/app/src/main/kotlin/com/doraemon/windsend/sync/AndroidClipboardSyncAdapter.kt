package com.doraemon.windsend.sync

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.doraemon.windsend.platform.ClipboardBridge
import com.doraemon.windsend.platform.ClipboardImageTooLargeException
import com.doraemon.windsend.platform.LocalClipboardContent
import com.doraemon.windsend.protocol.sync.ClipboardEchoFilter
import com.doraemon.windsend.protocol.sync.ClipboardObservationSource
import com.doraemon.windsend.protocol.sync.ClipboardPayload
import com.doraemon.windsend.protocol.sync.ClipboardRevision
import com.doraemon.windsend.protocol.sync.ClipboardSnapshot
import com.doraemon.windsend.protocol.sync.ImagePixelNormalizer
import com.doraemon.windsend.protocol.sync.SyncHtmlMode
import com.doraemon.windsend.protocol.sync.TextBundle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder

sealed interface LocalClipboardCapture {
    data class Captured(val snapshot: ClipboardSnapshot) : LocalClipboardCapture
    data object Empty : LocalClipboardCapture
    data object AppWrite : LocalClipboardCapture
    data object Unchanged : LocalClipboardCapture
    data object Unsupported : LocalClipboardCapture
    data class TooLarge(val maxBytes: Int) : LocalClipboardCapture
    // Provider messages can contain URIs or copied text. Only the error type is diagnostic.
    class Failed(error: Exception) : LocalClipboardCapture {
        val message = error.message
        val errorType = error.javaClass.simpleName
    }
}

sealed interface RemoteClipboardApplyOutcome {
    data class Applied(val imageUriString: String? = null) : RemoteClipboardApplyOutcome
    data object Skipped : RemoteClipboardApplyOutcome
    data class Failed(val message: String?) : RemoteClipboardApplyOutcome
}

interface ClipboardSyncLocalAdapter {
    suspend fun primeBaseline(maxImageBytes: Int): Boolean

    suspend fun captureLocalChange(
        source: ClipboardObservationSource,
        maxImageBytes: Int,
    ): LocalClipboardCapture

    suspend fun applyRemotePayload(
        payload: ClipboardPayload,
        htmlMode: SyncHtmlMode,
        mayPublish: () -> Boolean,
    ): RemoteClipboardApplyOutcome

    /**
     * Best-effort mirror of manually entered text onto the local Android clipboard while
     * suppressing echo callbacks. Returning `false` (e.g. >1 MiB Binder cap) does not prevent
     * sending the text to the remote peer.
     */
    suspend fun mirrorManualTextSuppressed(text: String): Boolean

    suspend fun copyTimelinePayloadSuppressed(payload: ClipboardPayload): Boolean

    fun observeForegroundChanges(onChanged: () -> Unit): () -> Unit

    fun clearEchoState()
}

/**
 * Android clipboard adapter bridging [ClipboardBridge], [ClipboardEchoFilter], and canonical
 * RGBA pixel fingerprinting for PNG echo suppression.
 */
class AndroidClipboardSyncAdapter(
    private val clipboardBridge: ClipboardBridge,
    private val echoFilter: ClipboardEchoFilter = ClipboardEchoFilter(),
    private val imageNormalizer: ImagePixelNormalizer = AndroidImagePixelNormalizer,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
) : ClipboardSyncLocalAdapter {
    override suspend fun primeBaseline(maxImageBytes: Int): Boolean {
        val revision = withContext(mainDispatcher) { clipboardBridge.primaryClipRevision() }
        if (revision != null) {
            echoFilter.observe(revision)
            return true
        }
        // An unfocused window may have no clipboard access yet. Never publish on open.
        return try {
            val read = clipboardBridge.readForSync() ?: return false
            if (read.content == LocalClipboardContent.Empty) {
                echoFilter.clear()
                return true
            }
            val actual = read.revision ?: run {
                val payload = read.content.payload(maxImageBytes) ?: return false
                ClipboardRevision.Unversioned(fingerprint(payload))
            }
            echoFilter.observe(actual)
            true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            false
        }
    }

    override suspend fun captureLocalChange(
        source: ClipboardObservationSource,
        maxImageBytes: Int,
    ): LocalClipboardCapture {
        val manual = source == ClipboardObservationSource.MANUAL_CLIPBOARD_PUSH
        if (!manual) {
            val revision = withContext(mainDispatcher) { clipboardBridge.primaryClipRevision() }
            suppression(revision)?.let { return it }
        }

        return try {
            // A write can land between the cheap description check and reading ClipData.
            // Decide again on the snapshot before resolving image bytes or enqueueing text.
            val read = clipboardBridge.readForSync() ?: return LocalClipboardCapture.Empty
            if (!manual) suppression(read.revision)?.let { return it }
            if (read.content == LocalClipboardContent.Empty) return LocalClipboardCapture.Empty
            val payload = read.content.payload(maxImageBytes) ?: return LocalClipboardCapture.Unsupported
            val fingerprint = fingerprint(payload)
            currentCoroutineContext().ensureActive()
            val changed = echoFilter.observe(read.revision ?: ClipboardRevision.Unversioned(fingerprint))
            if (!manual && !changed) return LocalClipboardCapture.Unchanged
            LocalClipboardCapture.Captured(ClipboardSnapshot(payload, fingerprint, nowEpochMs(), source))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: ClipboardImageTooLargeException) {
            LocalClipboardCapture.TooLarge(maxImageBytes)
        } catch (error: Exception) {
            LocalClipboardCapture.Failed(error)
        }
    }

    private fun suppression(revision: ClipboardRevision?): LocalClipboardCapture? = when {
        revision == null -> null
        revision == ClipboardRevision.AppWrite -> {
            echoFilter.observe(revision)
            LocalClipboardCapture.AppWrite
        }
        echoFilter.alreadyObserved(revision) -> LocalClipboardCapture.Unchanged
        else -> null
    }

    private suspend fun LocalClipboardContent.payload(maxImageBytes: Int): ClipboardPayload? = when (this) {
        is LocalClipboardContent.Text -> ClipboardPayload.Text(TextBundle(text, html))
        is LocalClipboardContent.Image -> ClipboardPayload.ImagePng(clipboardBridge.readImagePng(uri, mimeType, maxImageBytes))
        is LocalClipboardContent.Files, LocalClipboardContent.Empty -> null
    }

    private suspend fun fingerprint(payload: ClipboardPayload) = when (payload) {
        is ClipboardPayload.Text -> payload.fingerprint(imageNormalizer)
        is ClipboardPayload.ImagePng -> withContext(ioDispatcher) { payload.fingerprint(imageNormalizer) }
    }

    override suspend fun applyRemotePayload(
        payload: ClipboardPayload,
        htmlMode: SyncHtmlMode,
        mayPublish: () -> Boolean,
    ): RemoteClipboardApplyOutcome = writePayload(payload, htmlMode, REMOTE_IMAGE_FILE_NAME, mayPublish)

    override suspend fun mirrorManualTextSuppressed(text: String): Boolean =
        try {
            withContext(mainDispatcher) { clipboardBridge.writeText(CLIP_LABEL, text) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            false
        }

    override suspend fun copyTimelinePayloadSuppressed(payload: ClipboardPayload): Boolean =
        writePayload(payload, SyncHtmlMode.FULL, TIMELINE_COPY_IMAGE_NAME) { true } is RemoteClipboardApplyOutcome.Applied

    private suspend fun writePayload(
        payload: ClipboardPayload,
        htmlMode: SyncHtmlMode,
        imageName: String,
        mayPublish: () -> Boolean,
    ): RemoteClipboardApplyOutcome = try {
        if (!mayPublish()) RemoteClipboardApplyOutcome.Skipped else when (payload) {
            is ClipboardPayload.Text -> withContext(mainDispatcher) {
                if (!mayPublish()) return@withContext RemoteClipboardApplyOutcome.Skipped
                val html = payload.bundle.html.takeIf { htmlMode == SyncHtmlMode.FULL }
                if (clipboardBridge.writeTextWithHtml(CLIP_LABEL, payload.bundle.plainText, html)) {
                    RemoteClipboardApplyOutcome.Applied()
                } else RemoteClipboardApplyOutcome.Failed("Clipboard rejected text payload")
            }
            is ClipboardPayload.ImagePng -> {
                val image = clipboardBridge.prepareImage(imageName, payload.bytes, MIME_PNG)
                withContext(mainDispatcher) {
                    // Staging can span a complete visit to a different screen.
                    if (!mayPublish()) return@withContext RemoteClipboardApplyOutcome.Skipped
                    image?.publish()?.let { RemoteClipboardApplyOutcome.Applied(it) }
                        ?: RemoteClipboardApplyOutcome.Failed("Clipboard rejected image payload")
                }
            }
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        RemoteClipboardApplyOutcome.Failed(error.message)
    }

    override fun observeForegroundChanges(onChanged: () -> Unit): () -> Unit =
        clipboardBridge.addPrimaryClipChangedListener {
            if (suppression(clipboardBridge.primaryClipRevision()) == null) onChanged()
        }

    override fun clearEchoState() = echoFilter.clear()

    companion object {
        private const val CLIP_LABEL: String = "WindSend"
        private const val REMOTE_IMAGE_FILE_NAME: String = "clipboard_sync.png"
        private const val TIMELINE_COPY_IMAGE_NAME: String = "clipboard_sync_copy.png"
        private const val MIME_PNG: String = "image/png"
    }
}

/**
 * Decodes PNG bytes into canonical `width_le4 + height_le4 + rgba_pixels` matching
 * `windSend-rs/src/sync/clipboard_domain.rs::image_fingerprint_key`, bounded to avoid OOM.
 */
object AndroidImagePixelNormalizer : ImagePixelNormalizer {
    private const val MAX_FINGERPRINT_PIXELS: Long = 16_000_000L

    override fun normalizePngToCanonicalBytes(pngBytes: ByteArray): ByteArray? {
        if (pngBytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0 || width.toLong() * height.toLong() > MAX_FINGERPRINT_PIXELS) {
            return null
        }
        val decodeOpts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPremultiplied = false
        }
        val bitmap = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, decodeOpts) ?: return null
        return try {
            val argb = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(argb, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            val buffer = ByteBuffer.allocate(8 + argb.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            buffer.putInt(bitmap.width)
            buffer.putInt(bitmap.height)
            for (pixel in argb) {
                buffer.put(((pixel ushr 16) and 0xFF).toByte())
                buffer.put(((pixel ushr 8) and 0xFF).toByte())
                buffer.put((pixel and 0xFF).toByte())
                buffer.put(((pixel ushr 24) and 0xFF).toByte())
            }
            buffer.array()
        } finally {
            bitmap.recycle()
        }
    }
}
