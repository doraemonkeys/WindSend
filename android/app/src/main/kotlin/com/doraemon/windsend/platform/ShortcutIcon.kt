package com.doraemon.windsend.platform

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap

private const val ADAPTIVE_ICON_DP = 108
private const val GLYPH_RATIO = 0.44f

// Launchers and the Sharesheet apply their own masks. Keep the glyph inside the safe zone.
internal fun Context.shortcutSymbolBitmap(
    @DrawableRes glyph: Int,
    @ColorInt background: Int,
    @ColorInt foreground: Int,
): Bitmap {
    val bitmap = shortcutBackground(background)
    val canvas = Canvas(bitmap)
    val iconSize = bitmap.width
    val size = (iconSize * GLYPH_RATIO).toInt()
    val inset = (iconSize - size) / 2
    requireNotNull(ContextCompat.getDrawable(this, glyph)).mutate().apply {
        setTint(foreground)
        setBounds(inset, inset, inset + size, inset + size)
        draw(canvas)
    }
    return bitmap
}

internal fun Context.shortcutBackground(@ColorInt color: Int): Bitmap {
    val size = (ADAPTIVE_ICON_DP * resources.displayMetrics.density).toInt()
    return createBitmap(size, size).apply { eraseColor(color) }
}
