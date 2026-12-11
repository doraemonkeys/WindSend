package com.doraemon.windsend.ui.history

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.util.LruCache
import android.util.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

internal data class ExifOrientationTransform(
    val rotationDegrees: Float = 0f,
    val flipHorizontal: Boolean = false,
) {
    val isIdentity: Boolean
        get() = rotationDegrees == 0f && !flipHorizontal
}

/**
 * On-demand image thumbnail and preview decoder backed by a bounded in-memory [LruCache].
 *
 * Design rationale:
 * - Zero disk thumbnail cache files to generate during high-frequency copy/share hot paths and
 *   zero orphaned thumbnail files to garbage-collect later.
 * - Received images reside at persistent `MediaStore` / SAF / `FileProvider` URIs, so thumbnails
 *   decode lazily on [Dispatchers.IO] only when the user actually scrolls the History screen.
 */
@SuppressLint("ExifInterface")
internal object HistoryThumbnailLoader {
    private const val CACHE_MAX_KIB: Int = 4 * 1024
    internal const val DEFAULT_THUMB_PX: Int = 192
    internal const val DETAIL_PREVIEW_PX: Int = 640
    private const val DEFAULT_PREVIEW_MAX_EDGE_PX: Int = 2048

    private val thumbnailCache = object : LruCache<String, Bitmap>(CACHE_MAX_KIB) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }

    internal fun cacheKey(uriString: String, targetPx: Int): String = "$uriString@$targetPx"

    fun getCachedThumbnail(
        uriString: String,
        targetPx: Int = DEFAULT_THUMB_PX,
    ): ImageBitmap? {
        return thumbnailCache.get(cacheKey(uriString, targetPx))?.asImageBitmap()
    }

    /**
     * Returns an exact-size cached bitmap when available, falling back to a lower-res list
     * thumbnail so detail views render an immediate frame while decoding higher resolution.
     */
    fun getBestCachedThumbnail(
        uriString: String,
        targetPx: Int,
    ): ImageBitmap? {
        return getCachedThumbnail(uriString, targetPx)
            ?: if (targetPx != DEFAULT_THUMB_PX) getCachedThumbnail(uriString, DEFAULT_THUMB_PX) else null
    }

    suspend fun loadThumbnail(
        context: Context,
        uriString: String,
        targetPx: Int = DEFAULT_THUMB_PX,
    ): ImageBitmap? {
        val key = cacheKey(uriString, targetPx)
        thumbnailCache.get(key)?.let { return it.asImageBitmap() }
        val decoded = withContext(Dispatchers.IO) {
            decodeThumbnailBitmap(context, uriString, targetPx)
        } ?: return null
        thumbnailCache.put(key, decoded)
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val decodedWithImageDecoder = decodeWithImageDecoder(context, uri, maxEdgePx)
            if (decodedWithImageDecoder != null) return decodedWithImageDecoder
        }
        return decodeWithBitmapFactoryAndExif(context, uri, maxEdgePx)
    }

    private fun decodeWithImageDecoder(context: Context, uri: Uri, maxEdgePx: Int): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return runCatching {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                // Software allocation keeps LruCache byte accounting accurate and avoids pinning
                // hardware textures across Compose redraws.
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                // ImageDecoder reports post-EXIF dimensions in info.size and applies EXIF rotation
                // automatically, so scaling directly against info.size bounds memory without skew.
                val (targetW, targetH) = computeScaledTargetSize(
                    width = info.size.width,
                    height = info.size.height,
                    maxEdgePx = maxEdgePx,
                )
                if (targetW > 0 && targetH > 0 && (targetW != info.size.width || targetH != info.size.height)) {
                    decoder.setTargetSize(targetW, targetH)
                }
            }
        }.getOrNull()
    }

    private fun decodeWithBitmapFactoryAndExif(context: Context, uri: Uri, maxEdgePx: Int): Bitmap? {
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
            val decoded = context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            } ?: return null
            val orientation = readExifOrientation(context, uri)
            applyExifTransform(decoded, resolveExifTransform(orientation))
        }.getOrNull()
    }

    // API 28+ decodes with ImageDecoder (native EXIF + HEIF/WebP); platform ExifInterface(InputStream)
    // is only an API 26-27/fallback path so we avoid adding an extra androidx.exifinterface dependency.
    private fun readExifOrientation(context: Context, uri: Uri): Int {
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    }

    private fun applyExifTransform(bitmap: Bitmap, transform: ExifOrientationTransform): Bitmap {
        if (transform.isIdentity) return bitmap
        val matrix = Matrix()
        if (transform.flipHorizontal) {
            matrix.postScale(-1f, 1f)
        }
        if (transform.rotationDegrees != 0f) {
            matrix.postRotate(transform.rotationDegrees)
        }
        return try {
            val transformed = Bitmap.createBitmap(
                bitmap,
                0,
                0,
                bitmap.width,
                bitmap.height,
                matrix,
                true,
            )
            if (transformed !== bitmap) {
                bitmap.recycle()
            }
            transformed
        } catch (_: OutOfMemoryError) {
            bitmap
        }
    }

    internal fun computeScaledTargetSize(width: Int, height: Int, maxEdgePx: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return width to height
        val limit = maxEdgePx.coerceAtLeast(1)
        val longest = maxOf(width, height)
        if (longest <= limit) return width to height
        val scale = limit.toDouble() / longest.toDouble()
        val targetW = (width * scale).roundToInt().coerceIn(1, limit)
        val targetH = (height * scale).roundToInt().coerceIn(1, limit)
        return targetW to targetH
    }

    internal fun resolveExifTransform(orientation: Int): ExifOrientationTransform {
        return when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> ExifOrientationTransform(flipHorizontal = true)
            ExifInterface.ORIENTATION_ROTATE_180 -> ExifOrientationTransform(rotationDegrees = 180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> ExifOrientationTransform(rotationDegrees = 180f, flipHorizontal = true)
            ExifInterface.ORIENTATION_TRANSPOSE -> ExifOrientationTransform(rotationDegrees = 270f, flipHorizontal = true)
            ExifInterface.ORIENTATION_ROTATE_90 -> ExifOrientationTransform(rotationDegrees = 90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> ExifOrientationTransform(rotationDegrees = 90f, flipHorizontal = true)
            ExifInterface.ORIENTATION_ROTATE_270 -> ExifOrientationTransform(rotationDegrees = 270f)
            else -> ExifOrientationTransform()
        }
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
