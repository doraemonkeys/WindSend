package com.doraemon.windsend.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin

/**
 * Pure-Kotlin Material 3 tonal-spot [ColorScheme] generator powered by the perceptual OKLCH space.
 *
 * Design rationale:
 * - Replaces naive 6-slot RGB `lerp` (which left `surface`, `tertiary`, and `inversePrimary` stuck
 *   on Compose's default baseline purple and produced unreadable white-on-yellow contrast).
 * - Preserves zero external dependency overhead for fast cold start while populating every M3
 *   surface, container, outline, tertiary, and inverse role consistently across all 18 color seeds.
 */
internal object TonalColorSchemeGenerator {
    private const val TERTIARY_HUE_SHIFT_RAD: Double = PI / 3.0 // +60 degrees
    private const val ERROR_HUE_RAD: Double = 28.0 * PI / 180.0
    private const val ERROR_CHROMA: Double = 0.175
    private const val MIN_PRIMARY_CHROMA: Double = 0.115
    private const val MAX_SECONDARY_CHROMA: Double = 0.045
    private const val SECONDARY_CHROMA_RATIO: Double = 0.34
    private const val TERTIARY_CHROMA: Double = 0.075
    private const val NEUTRAL_CHROMA: Double = 0.010
    private const val NEUTRAL_VARIANT_CHROMA: Double = 0.022
    private const val GAMUT_SEARCH_STEPS: Int = 14

    fun generate(seed: Color, darkTheme: Boolean): ColorScheme {
        val seedOklch = srgbToOklch(seed.red.toDouble(), seed.green.toDouble(), seed.blue.toDouble())
        val baseHue = seedOklch.hueRad
        val seedChroma = seedOklch.chroma

        val primaryChroma = maxOf(seedChroma, MIN_PRIMARY_CHROMA)
        val secondaryChroma = (seedChroma * SECONDARY_CHROMA_RATIO).coerceIn(0.024, MAX_SECONDARY_CHROMA)
        val tertiaryHue = normalizeAngle(baseHue + TERTIARY_HUE_SHIFT_RAD)

        val primary = TonalPalette(hueRad = baseHue, chroma = primaryChroma)
        val secondary = TonalPalette(hueRad = baseHue, chroma = secondaryChroma)
        val tertiary = TonalPalette(hueRad = tertiaryHue, chroma = TERTIARY_CHROMA)
        val neutral = TonalPalette(hueRad = baseHue, chroma = NEUTRAL_CHROMA)
        val neutralVariant = TonalPalette(hueRad = baseHue, chroma = NEUTRAL_VARIANT_CHROMA)
        val error = TonalPalette(hueRad = ERROR_HUE_RAD, chroma = ERROR_CHROMA)

        return if (darkTheme) {
            darkColorScheme(
                primary = primary.tone(80.0),
                onPrimary = primary.tone(20.0),
                primaryContainer = primary.tone(30.0),
                onPrimaryContainer = primary.tone(90.0),
                inversePrimary = primary.tone(40.0),
                secondary = secondary.tone(80.0),
                onSecondary = secondary.tone(20.0),
                secondaryContainer = secondary.tone(30.0),
                onSecondaryContainer = secondary.tone(90.0),
                tertiary = tertiary.tone(80.0),
                onTertiary = tertiary.tone(20.0),
                tertiaryContainer = tertiary.tone(30.0),
                onTertiaryContainer = tertiary.tone(90.0),
                background = neutral.tone(6.0),
                onBackground = neutral.tone(90.0),
                surface = neutral.tone(6.0),
                onSurface = neutral.tone(90.0),
                surfaceVariant = neutralVariant.tone(30.0),
                onSurfaceVariant = neutralVariant.tone(80.0),
                surfaceTint = primary.tone(80.0),
                inverseSurface = neutral.tone(90.0),
                inverseOnSurface = neutral.tone(20.0),
                error = error.tone(80.0),
                onError = error.tone(20.0),
                errorContainer = error.tone(30.0),
                onErrorContainer = error.tone(90.0),
                outline = neutralVariant.tone(60.0),
                outlineVariant = neutralVariant.tone(30.0),
                scrim = Color.Black,
                surfaceBright = neutral.tone(24.0),
                surfaceDim = neutral.tone(6.0),
                surfaceContainerLowest = neutral.tone(4.0),
                surfaceContainerLow = neutral.tone(10.0),
                surfaceContainer = neutral.tone(12.0),
                surfaceContainerHigh = neutral.tone(17.0),
                surfaceContainerHighest = neutral.tone(22.0),
            )
        } else {
            lightColorScheme(
                primary = primary.tone(40.0),
                onPrimary = primary.tone(100.0),
                primaryContainer = primary.tone(90.0),
                onPrimaryContainer = primary.tone(10.0),
                inversePrimary = primary.tone(80.0),
                secondary = secondary.tone(40.0),
                onSecondary = secondary.tone(100.0),
                secondaryContainer = secondary.tone(90.0),
                onSecondaryContainer = secondary.tone(10.0),
                tertiary = tertiary.tone(40.0),
                onTertiary = tertiary.tone(100.0),
                tertiaryContainer = tertiary.tone(90.0),
                onTertiaryContainer = tertiary.tone(10.0),
                background = neutral.tone(98.0),
                onBackground = neutral.tone(10.0),
                surface = neutral.tone(98.0),
                onSurface = neutral.tone(10.0),
                surfaceVariant = neutralVariant.tone(90.0),
                onSurfaceVariant = neutralVariant.tone(30.0),
                surfaceTint = primary.tone(40.0),
                inverseSurface = neutral.tone(20.0),
                inverseOnSurface = neutral.tone(95.0),
                error = error.tone(40.0),
                onError = error.tone(100.0),
                errorContainer = error.tone(90.0),
                onErrorContainer = error.tone(10.0),
                outline = neutralVariant.tone(50.0),
                outlineVariant = neutralVariant.tone(80.0),
                scrim = Color.Black,
                surfaceBright = neutral.tone(98.0),
                surfaceDim = neutral.tone(87.0),
                surfaceContainerLowest = neutral.tone(100.0),
                surfaceContainerLow = neutral.tone(96.0),
                surfaceContainer = neutral.tone(94.0),
                surfaceContainerHigh = neutral.tone(92.0),
                surfaceContainerHighest = neutral.tone(90.0),
            )
        }
    }

    /**
     * Computes WCAG 2.1 contrast ratio between [foreground] and [background] in `[1.0, 21.0]`.
     */
    internal fun contrastRatio(foreground: Color, background: Color): Double {
        val l1 = relativeLuminance(foreground)
        val l2 = relativeLuminance(background)
        val lighter = maxOf(l1, l2)
        val darker = minOf(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun relativeLuminance(color: Color): Double {
        val r = srgbToLinear(color.red.toDouble())
        val g = srgbToLinear(color.green.toDouble())
        val b = srgbToLinear(color.blue.toDouble())
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    private class TonalPalette(
        private val hueRad: Double,
        private val chroma: Double,
    ) {
        fun tone(cieTone: Double): Color {
            val clamped = cieTone.coerceIn(0.0, 100.0)
            if (clamped <= 0.0) return Color.Black
            if (clamped >= 100.0) return Color.White
            val targetL = cieToneToOklabL(clamped)
            return oklchToGamutMappedColor(targetL, chroma, hueRad)
        }
    }

    private data class Oklch(
        val lightness: Double,
        val chroma: Double,
        val hueRad: Double,
    )

    private data class LinearRgb(
        val r: Double,
        val g: Double,
        val b: Double,
    ) {
        fun isInGamut(): Boolean = r in 0.0..1.0 && g in 0.0..1.0 && b in 0.0..1.0
    }

    /**
     * Converts Material's CIE L* tone `[0, 100]` to the matching OKLab lightness `L` via relative
     * luminance `Y`, keeping contrast ratios predictable across all hues (including yellow/lime).
     */
    private fun cieToneToOklabL(tone: Double): Double {
        val y = if (tone > 8.0) {
            ((tone + 16.0) / 116.0).pow(3.0)
        } else {
            tone / 903.3
        }
        return cbrt(y.coerceIn(0.0, 1.0))
    }

    private fun srgbToOklch(r: Double, g: Double, b: Double): Oklch {
        val lr = srgbToLinear(r)
        val lg = srgbToLinear(g)
        val lb = srgbToLinear(b)

        val l = cbrt(0.4122214708 * lr + 0.5363325363 * lg + 0.0514459929 * lb)
        val m = cbrt(0.2119034982 * lr + 0.6806995451 * lg + 0.1073969566 * lb)
        val s = cbrt(0.0883024619 * lr + 0.2817188376 * lg + 0.6299787005 * lb)

        val okL = 0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s
        val okA = 1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s
        val okB = 0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s

        val chroma = hypot(okA, okB)
        val hue = normalizeAngle(atan2(okB, okA))
        return Oklch(lightness = okL, chroma = chroma, hueRad = hue)
    }

    private fun oklchToGamutMappedColor(lightness: Double, targetChroma: Double, hueRad: Double): Color {
        val cosH = cos(hueRad)
        val sinH = sin(hueRad)
        val direct = oklabToLinearRgb(lightness, targetChroma * cosH, targetChroma * sinH)
        val mapped = if (direct.isInGamut()) {
            direct
        } else {
            // Binary-search the maximum in-gamut chroma at fixed (L, h) so luminance stays accurate.
            var low = 0.0
            var high = targetChroma
            var best = oklabToLinearRgb(lightness, 0.0, 0.0)
            repeat(GAMUT_SEARCH_STEPS) {
                val mid = (low + high) * 0.5
                val candidate = oklabToLinearRgb(lightness, mid * cosH, mid * sinH)
                if (candidate.isInGamut()) {
                    best = candidate
                    low = mid
                } else {
                    high = mid
                }
            }
            best
        }
        return Color(
            red = linearToSrgb(mapped.r.coerceIn(0.0, 1.0)).toFloat(),
            green = linearToSrgb(mapped.g.coerceIn(0.0, 1.0)).toFloat(),
            blue = linearToSrgb(mapped.b.coerceIn(0.0, 1.0)).toFloat(),
            alpha = 1f,
        )
    }

    private fun oklabToLinearRgb(okL: Double, okA: Double, okB: Double): LinearRgb {
        val l = okL + 0.3963377774 * okA + 0.2158037573 * okB
        val m = okL - 0.1055613458 * okA - 0.0638541728 * okB
        val s = okL - 0.0894841775 * okA - 1.2914855480 * okB

        val l3 = l * l * l
        val m3 = m * m * m
        val s3 = s * s * s

        return LinearRgb(
            r = +4.0767416621 * l3 - 3.3077115913 * m3 + 0.2309699292 * s3,
            g = -1.2684380046 * l3 + 2.6097574011 * m3 - 0.3413193965 * s3,
            b = -0.0041960863 * l3 - 0.7034186147 * m3 + 1.7076147010 * s3,
        )
    }

    private fun srgbToLinear(channel: Double): Double {
        return if (channel <= 0.04045) {
            channel / 12.92
        } else {
            ((channel + 0.055) / 1.055).pow(2.4)
        }
    }

    private fun linearToSrgb(channel: Double): Double {
        return if (channel <= 0.0031308) {
            12.92 * channel
        } else {
            1.055 * channel.pow(1.0 / 2.4) - 0.055
        }
    }

    private fun normalizeAngle(rad: Double): Double {
        val twoPi = 2.0 * PI
        val wrapped = rad % twoPi
        return if (wrapped < 0.0) wrapped + twoPi else wrapped
    }
}
