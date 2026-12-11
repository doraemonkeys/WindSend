package com.doraemon.windsend.sync

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.doraemon.windsend.platform.ClipboardBridge
import com.doraemon.windsend.platform.ClipboardImageTooLargeException
import com.doraemon.windsend.platform.LocalClipboardContent
import com.doraemon.windsend.protocol.sync.ClipboardEchoFilter
import com.doraemon.windsend.protocol.sync.ClipboardObservationSource
import com.doraemon.windsend.protocol.sync.ClipboardPayload
import com.doraemon.windsend.protocol.sync.ClipboardSnapshot
import com.doraemon.windsend.protocol.sync.ImagePixelNormalizer
import com.doraemon.windsend.protocol.sync.SyncHtmlMode
import com.doraemon.windsend.protocol.sync.TextBundle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

sealed interface LocalClipboardCapture {
    data class Captured(val snapshot: ClipboardSnapshot) : LocalClipboardCapture
    data object Empty : LocalClipboardCapture
    data object SuppressedOrUnchanged : LocalClipboardCapture
    data object Unsupported : LocalClipboardCapture
    data class TooLarge(val maxBytes: Int) : LocalClipboardCapture
    data class Failed(val message: String?) : LocalClipboardCapture
}

sealed interface RemoteClipboardApplyOutcome {
    data class Applied(val imageUriString: String? = null) : RemoteClipboardApplyOutcome
    data class Failed(val message: String?) : RemoteClipboardApplyOutcome
}

interface ClipboardSyncLocalAdapter {
    suspend fun primeBaseline(maxImageBytes: Int): Boolean

    suspend fun captureLocalChange(
        source: ClipboardObservationSource,
        maxImageBytes: Int,
        bypassUnchangedCheck: Boolean = false,
    ): LocalClipboardCapture

    suspend fun applyRemotePayload(
        payload: ClipboardPayload,
        htmlMode: SyncHtmlMode,
    ): RemoteClipboardApplyOutcome

    suspend fun writeManualTextAndCapture(text: String): ClipboardSnapshot?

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
    private val nowMonotonicNanos: () -> Long = System::nanoTime,
) : ClipboardSyncLocalAdapter {
    @Volatile private var lastObservedClipTimestamp: Long? = null
    private val selfWritesInFlight = AtomicInteger(0)
    private val suppressWatcherUntilNanos = AtomicLong(0L)

    override suspend fun primeBaseline(maxImageBytes: Int): Boolean {
        val clipTs = runCatching {
            withContext(mainDispatcher) { clipboardBridge.readPrimaryClipTimestamp() }
        }.getOrNull()
        if (clipTs != null) {
            // Recording ClipDescription.timestamp avoids calling primaryClip on screen open,
            // preventing Android 12+'s spurious "pasted from your clipboard" privacy toast.
            lastObservedClipTimestamp = clipTs
            return true
        }

        val content = runCatching {
            withContext(mainDispatcher) { clipboardBridge.readContent() }
        }.getOrNull() ?: return false

        return when (content) {
            is LocalClipboardContent.Text -> {
                val payload = ClipboardPayload.Text(TextBundle(content.text, content.html))
                echoFilter.primeBaseline(payload.fingerprint(imageNormalizer))
                true
            }

            is LocalClipboardContent.Image -> {
                val pngBytes = runCatching {
                    clipboardBridge.readImagePng(content.uri, content.mimeType, maxImageBytes)
                }.getOrNull() ?: return false
                val payload = ClipboardPayload.ImagePng(pngBytes)
                echoFilter.primeBaseline(payload.fingerprint(imageNormalizer))
                true
            }

            LocalClipboardContent.Empty, is LocalClipboardContent.Files -> false
        }
    }

    override suspend fun captureLocalChange(
        source: ClipboardObservationSource,
        maxImageBytes: Int,
        bypassUnchangedCheck: Boolean,
    ): LocalClipboardCapture {
        val currentClipTs = runCatching {
            withContext(mainDispatcher) { clipboardBridge.readPrimaryClipTimestamp() }
        }.getOrNull()
        if (!bypassUnchangedCheck && currentClipTs != null && currentClipTs == lastObservedClipTimestamp) {
            return LocalClipboardCapture.SuppressedOrUnchanged
        }

        val content = try {
            withContext(mainDispatcher) { clipboardBridge.readContent() }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Throwable) {
            return LocalClipboardCapture.Failed(err.message)
        }
        if (currentClipTs != null) {
            lastObservedClipTimestamp = currentClipTs
        }

        return when (content) {
            LocalClipboardContent.Empty -> LocalClipboardCapture.Empty

            is LocalClipboardContent.Files -> LocalClipboardCapture.Unsupported

            is LocalClipboardContent.Text -> {
                val payload = ClipboardPayload.Text(TextBundle(content.text, content.html))
                val fingerprint = payload.fingerprint(imageNormalizer)
                if (!echoFilter.shouldEmitLocalObservation(fingerprint, bypassUnchangedCheck = bypassUnchangedCheck)) {
                    LocalClipboardCapture.SuppressedOrUnchanged
                } else {
                    LocalClipboardCapture.Captured(
                        ClipboardSnapshot(
                            payload = payload,
                            fingerprint = fingerprint,
                            observedAtEpochMs = nowEpochMs(),
                            source = source,
                        ),
                    )
                }
            }

            is LocalClipboardContent.Image -> {
                if (!bypassUnchangedCheck && echoFilter.isRecentlyAppliedImageUri(content.uri.toString())) {
                    return LocalClipboardCapture.SuppressedOrUnchanged
                }
                val pngBytes = try {
                    clipboardBridge.readImagePng(content.uri, content.mimeType, maxImageBytes)
                } catch (err: CancellationException) {
                    throw err
                } catch (err: ClipboardImageTooLargeException) {
                    return LocalClipboardCapture.TooLarge(err.maxBytes)
                } catch (err: Throwable) {
                    return LocalClipboardCapture.Failed(err.message)
                }
                val payload = ClipboardPayload.ImagePng(pngBytes)
                val fingerprint = withContext(ioDispatcher) { payload.fingerprint(imageNormalizer) }
                if (!echoFilter.shouldEmitLocalObservation(fingerprint, bypassUnchangedCheck = bypassUnchangedCheck)) {
                    LocalClipboardCapture.SuppressedOrUnchanged
                } else {
                    LocalClipboardCapture.Captured(
                        ClipboardSnapshot(
                            payload = payload,
                            fingerprint = fingerprint,
                            observedAtEpochMs = nowEpochMs(),
                            source = source,
                        ),
                    )
                }
            }
        }
    }

    override suspend fun applyRemotePayload(
        payload: ClipboardPayload,
        htmlMode: SyncHtmlMode,
    ): RemoteClipboardApplyOutcome {
        val fingerprint = withContext(ioDispatcher) { payload.fingerprint(imageNormalizer) }
        // Register suppression BEFORE mutating the OS clipboard so synchronous or near-immediate
        // OnPrimaryClipChangedListener callbacks cannot echo remote content back.
        echoFilter.recordRemoteApply(fingerprint)
        return withSelfWriteGuard {
            try {
                when (payload) {
                    is ClipboardPayload.Text -> {
                        val effectiveHtml = if (htmlMode == SyncHtmlMode.FULL) payload.bundle.html else null
                        val wrote = withContext(mainDispatcher) {
                            clipboardBridge.writeTextWithHtml(CLIP_LABEL, payload.bundle.plainText, effectiveHtml)
                                .also { if (it) recordCurrentClipTimestampOnMain() }
                        }
                        if (wrote) {
                            RemoteClipboardApplyOutcome.Applied()
                        } else {
                            RemoteClipboardApplyOutcome.Failed("Clipboard rejected text payload")
                        }
                    }

                    is ClipboardPayload.ImagePng -> {
                        val uri = clipboardBridge.writeImageBytes(
                            fileName = REMOTE_IMAGE_FILE_NAME,
                            bytes = payload.bytes,
                            mimeType = MIME_PNG,
                        )
                        if (uri == null) {
                            RemoteClipboardApplyOutcome.Failed("Clipboard rejected image payload")
                        } else {
                            echoFilter.recordRemoteApply(fingerprint, appliedImageUri = uri.toString())
                            withContext(mainDispatcher) { recordCurrentClipTimestampOnMain() }
                            RemoteClipboardApplyOutcome.Applied(imageUriString = uri.toString())
                        }
                    }
                }
            } catch (err: CancellationException) {
                throw err
            } catch (err: Throwable) {
                RemoteClipboardApplyOutcome.Failed(err.message)
            }
        }
    }

    override suspend fun writeManualTextAndCapture(text: String): ClipboardSnapshot? {
        val payload = ClipboardPayload.Text(TextBundle(plainText = text, html = null))
        val fingerprint = payload.fingerprint(imageNormalizer)
        // Register suppression before writing to OS clipboard so the foreground watcher does not
        // double-send this manual message.
        echoFilter.shouldEmitLocalObservation(fingerprint, bypassUnchangedCheck = true)
        return withSelfWriteGuard {
            try {
                val wrote = withContext(mainDispatcher) {
                    clipboardBridge.writeText(CLIP_LABEL, text)
                        .also { if (it) recordCurrentClipTimestampOnMain() }
                }
                if (!wrote) return@withSelfWriteGuard null
                ClipboardSnapshot(
                    payload = payload,
                    fingerprint = fingerprint,
                    observedAtEpochMs = nowEpochMs(),
                    source = ClipboardObservationSource.MANUAL_INPUT,
                )
            } catch (err: CancellationException) {
                throw err
            } catch (_: Throwable) {
                null
            }
        }
    }

    override suspend fun copyTimelinePayloadSuppressed(payload: ClipboardPayload): Boolean {
        val fingerprint = withContext(ioDispatcher) { payload.fingerprint(imageNormalizer) }
        // Re-copying an existing timeline bubble locally must NEVER re-broadcast it to desktop.
        echoFilter.recordRemoteApply(fingerprint)
        return withSelfWriteGuard {
            try {
                when (payload) {
                    is ClipboardPayload.Text -> {
                        withContext(mainDispatcher) {
                            clipboardBridge.writeTextWithHtml(CLIP_LABEL, payload.bundle.plainText, payload.bundle.html)
                                .also { if (it) recordCurrentClipTimestampOnMain() }
                        }
                    }

                    is ClipboardPayload.ImagePng -> {
                        val uri = clipboardBridge.writeImageBytes(
                            fileName = TIMELINE_COPY_IMAGE_NAME,
                            bytes = payload.bytes,
                            mimeType = MIME_PNG,
                        ) ?: return@withSelfWriteGuard false
                        echoFilter.recordRemoteApply(fingerprint, appliedImageUri = uri.toString())
                        withContext(mainDispatcher) { recordCurrentClipTimestampOnMain() }
                        true
                    }
                }
            } catch (err: CancellationException) {
                throw err
            } catch (_: Throwable) {
                false
            }
        }
    }

    override fun observeForegroundChanges(onChanged: () -> Unit): () -> Unit {
        return clipboardBridge.addPrimaryClipChangedListener {
            if (selfWritesInFlight.get() > 0) return@addPrimaryClipChangedListener
            val currentTs = clipboardBridge.readPrimaryClipTimestamp()
            if (currentTs != null && currentTs == lastObservedClipTimestamp) {
                return@addPrimaryClipChangedListener
            }
            if (currentTs == null && nowMonotonicNanos() < suppressWatcherUntilNanos.get()) {
                return@addPrimaryClipChangedListener
            }
            onChanged()
        }
    }

    override fun clearEchoState() {
        lastObservedClipTimestamp = null
        suppressWatcherUntilNanos.set(0L)
        echoFilter.clear()
    }

    private suspend inline fun <T> withSelfWriteGuard(block: () -> T): T {
        selfWritesInFlight.incrementAndGet()
        return try {
            block()
        } finally {
            suppressWatcherUntilNanos.set(
                nowMonotonicNanos() + TimeUnit.MILLISECONDS.toNanos(SELF_WRITE_CALLBACK_QUIET_MS),
            )
            selfWritesInFlight.decrementAndGet()
        }
    }

    private fun recordCurrentClipTimestampOnMain() {
        clipboardBridge.readPrimaryClipTimestamp()?.let { lastObservedClipTimestamp = it }
    }

    companion object {
        private const val CLIP_LABEL: String = "WindSend"
        private const val REMOTE_IMAGE_FILE_NAME: String = "clipboard_sync.png"
        private const val TIMELINE_COPY_IMAGE_NAME: String = "clipboard_sync_copy.png"
        private const val MIME_PNG: String = "image/png"
        private const val SELF_WRITE_CALLBACK_QUIET_MS: Long = 350L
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
