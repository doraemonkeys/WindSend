package com.doraemon.windsend.platform

import android.content.Context
import android.graphics.Canvas
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.IconCompat

private const val ADAPTIVE_ICON_DP = 108
private const val GLYPH_RATIO = 0.44f

// Launchers and the Sharesheet apply their own masks. Keep the glyph inside the safe zone.
internal fun Context.shortcutIcon(
    @DrawableRes glyph: Int,
    @ColorInt background: Int,
    @ColorInt foreground: Int,
): IconCompat {
    val iconSize = (ADAPTIVE_ICON_DP * resources.displayMetrics.density).toInt()
    val bitmap = createBitmap(iconSize, iconSize)
    val canvas = Canvas(bitmap)
    canvas.drawColor(background)
    val size = (iconSize * GLYPH_RATIO).toInt()
    val inset = (iconSize - size) / 2
    requireNotNull(ContextCompat.getDrawable(this, glyph)).mutate().apply {
        setTint(foreground)
        setBounds(inset, inset, inset + size, inset + size)
        draw(canvas)
    }
    return IconCompat.createWithAdaptiveBitmap(bitmap)
}
