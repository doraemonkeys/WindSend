package com.doraemon.windsend.ui.layout

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * Maximum body width for primary cards, settings groups, and sheets on tablets and landscape
 * displays, matching Flutter WindSend's 600dp readability constraint while remaining a no-op on
 * standard handheld phone widths.
 */
internal val CONTENT_MAX_WIDTH: Dp = 600.dp

internal fun Modifier.centeredMaxContentWidth(maxWidth: Dp = CONTENT_MAX_WIDTH): Modifier {
    return this.widthIn(max = maxWidth).fillMaxWidth()
}

/**
 * Keeps top app-bar and horizontal safe-area insets while stripping the bottom navigation-bar
 * inset so scrollable containers can glide edge-to-edge behind the translucent gesture bar
 * without hard clipping. Callers MUST pass [PaddingValues.calculateBottomPadding] into inner
 * scroll content padding so the final item clears the gesture bar.
 */
internal fun PaddingValues.withoutBottom(layoutDirection: LayoutDirection): PaddingValues {
    return PaddingValues(
        start = calculateStartPadding(layoutDirection),
        top = calculateTopPadding(),
        end = calculateEndPadding(layoutDirection),
        bottom = 0.dp,
    )
}
