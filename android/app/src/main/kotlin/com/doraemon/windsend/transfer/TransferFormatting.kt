package com.doraemon.windsend.transfer

import java.util.Locale
import kotlin.math.roundToInt

/**
 * Pure human-readable formatting helpers for transfer progress bars, speeds, and completion
 * summaries.
 */
object TransferFormatting {
    private const val KILOBYTE: Double = 1024.0
    private const val MEGABYTE: Double = 1024.0 * 1024.0
    private const val GIGABYTE: Double = 1024.0 * 1024.0 * 1024.0

    fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe < 1024L -> "$safe B"
            safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / KILOBYTE)
            safe < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", safe / MEGABYTE)
            else -> String.format(Locale.US, "%.2f GB", safe / GIGABYTE)
        }
    }

    fun formatSpeed(bytesPerSecond: Long): String {
        return "${formatBytes(bytesPerSecond)}/s"
    }

    fun formatPercent(fraction: Float): Int {
        return (fraction.coerceIn(0f, 1f) * 100f).roundToInt()
    }
}
