package com.doraemon.windsend.ui.history

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.LruCache
import android.util.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * On-demand image thumbnail and preview decoder backed by a bounded in-memory [LruCache].
 *
 * Design rationale:
 * - Zero disk thumbnail cache files to generate during high-frequency copy/share hot paths and
 *   zero orphaned thumbnail files to garbage-collect later.
 * - Received images reside at persistent `MediaStore` / SAF / `FileProvider` URIs, so thumbnails
 *   decode lazily on [Dispatchers.IO] only when the user actually scrolls the History screen.
 */
internal object HistoryThumbnailLoader {
    private const val CACHE_MAX_KIB: Int = 4 * 1024
    private const val DEFAULT_THUMB_PX: Int = 192
    private const val DEFAULT_PREVIEW_MAX_EDGE_PX: Int = 2048

    private val thumbnailCache = object : LruCache<String, Bitmap>(CACHE_MAX_KIB) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }

    fun getCachedThumbnail(uriString: String): ImageBitmap? {
        return thumbnailCache.get(uriString)?.asImageBitmap()
    }

    suspend fun loadThumbnail(
        context: Context,
        uriString: String,
        targetPx: Int = DEFAULT_THUMB_PX,
    ): ImageBitmap? {
        thumbnailCache.get(uriString)?.let { return it.asImageBitmap() }
        val decoded = withContext(Dispatchers.IO) {
            decodeThumbnailBitmap(context, uriString, targetPx)
        } ?: return null
        thumbnailCache.put(uriString, decoded)
        return decoded.asImageBitmap()
    }

    suspend fun loadFullPreview(
        context: Context,
        uriString: String,
        maxEdgePx: Int = DEFAULT_PREVIEW_MAX_EDGE_PX,
    ): ImageBitmap? = withContext(Dispatchers.IO) {
        decodeSampledBitmap(context, uriString, maxEdgePx)?.asImageBitmap()
    }

    suspend fun isUriReadable(context: Context, uriString: String?): Boolean {
        if (uriString.isNullOrBlank()) return false
        return withContext(Dispatchers.IO) {
            runCatching {
                val uri = uriString.toUri()
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
            }.getOrDefault(false)
        }
    }

    private fun decodeThumbnailBitmap(context: Context, uriString: String, targetPx: Int): Bitmap? {
        val uri = runCatching { uriString.toUri() }.getOrNull() ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val platformThumb = runCatching {
                context.contentResolver.loadThumbnail(uri, Size(targetPx, targetPx), null)
            }.getOrNull()
            if (platformThumb != null) return platformThumb
        }
        return decodeSampledBitmap(context, uriString, targetPx)
    }

    private fun decodeSampledBitmap(context: Context, uriString: String, maxEdgePx: Int): Bitmap? {
        val uri = runCatching { uriString.toUri() }.getOrNull() ?: return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val sampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxEdgePx)
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            }
        }.getOrNull()
    }

    internal fun computeInSampleSize(width: Int, height: Int, maxEdgePx: Int): Int {
        var sample = 1
        val target = maxEdgePx.coerceAtLeast(1)
        while ((width / (sample * 2)) >= target || (height / (sample * 2)) >= target) {
            sample *= 2
        }
        return sample
    }
}
