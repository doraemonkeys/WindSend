package com.doraemon.windsend.shortcut

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import androidx.core.graphics.ColorUtils
import com.doraemon.windsend.platform.SampledImageDecoder
import com.doraemon.windsend.platform.shortcutBackground
import com.doraemon.windsend.platform.shortcutSymbolBitmap
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

// The system picker grants temporary access. Retain only a small, orientation-correct image
// for editing, never the original URI or a full-resolution copy in launcher metadata.
internal class ShortcutIcons(private val context: Context) {
    private val directory get() = File(context.noBackupFilesDir, "shortcut-icons")

    fun importPhoto(uri: Uri): ShortcutArtwork.Photo {
        val bitmap = requireNotNull(SampledImageDecoder.decodeSampledBitmap(context, uri.toString(), PHOTO_EDGE_PX))
        val photo = ShortcutArtwork.Photo(UUID.randomUUID())
        val destination = imageFile(photo)
        directory.mkdirs()
        destination.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, PNG_QUALITY, it)) }
        return photo
    }

    private fun imageFile(photo: ShortcutArtwork.Photo) = File(directory, "${photo.id}.png")

    // A newly picked image can still belong to an editor or a pending launcher confirmation.
    fun prune(used: Collection<ShortcutArtwork>) {
        val keep = used.filterIsInstance<ShortcutArtwork.Photo>().mapTo(hashSetOf(), ::imageFile)
        val cutoff = System.currentTimeMillis() - DRAFT_RETENTION_MS
        directory.listFiles()?.forEach { file ->
            if (file.extension == "png" && file !in keep && file.lastModified() < cutoff) file.delete()
        }
    }

    fun render(background: Int, artwork: ShortcutArtwork): Bitmap? = when (artwork) {
        is ShortcutArtwork.Symbol -> {
            val contrast = ColorUtils.calculateContrast(Color.WHITE, background)
            val foreground = if (contrast >= MIN_WHITE_CONTRAST) Color.WHITE else Color.BLACK
            context.shortcutSymbolBitmap(artwork.glyph, background, foreground)
        }
        is ShortcutArtwork.Photo -> BitmapFactory.decodeFile(imageFile(artwork).path)?.let { photo ->
            val bitmap = context.shortcutBackground(background)
            val center = bitmap.width / 2f
            val radius = center * PHOTO_DIAMETER_RATIO
            val scale = radius * 2 / minOf(photo.width, photo.height)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                shader = BitmapShader(photo, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                    setLocalMatrix(Matrix().apply {
                        setScale(scale, scale)
                        postTranslate(center - photo.width * scale / 2f, center - photo.height * scale / 2f)
                    })
                }
            }
            Canvas(bitmap).drawCircle(center, center, radius, paint)
            bitmap
        }
    }

    private companion object {
        const val PHOTO_EDGE_PX = 320
        const val PNG_QUALITY = 100
        const val PHOTO_DIAMETER_RATIO = 0.53f
        const val MIN_WHITE_CONTRAST = 4.5
        val DRAFT_RETENTION_MS = TimeUnit.DAYS.toMillis(1)
    }
}
