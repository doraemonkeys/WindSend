package com.doraemon.windsend.ui.theme

import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import com.doraemon.windsend.R

enum class ThemePreference {
    FOLLOW_SYSTEM,
    LIGHT,
    DARK,
}

/**
 * Seed palette matching WindSend's existing Material 3 theme options so the native rewrite feels
 * familiar immediately while optionally supporting Android 12+ Material You dynamic color.
 */
enum class AppColorSeed(@param:StringRes val labelRes: Int, val seedColor: Color) {
    BASELINE(R.string.color_seed_baseline, Color(0xFF6750A4)),
    MINT_GREEN(R.string.color_seed_mint_green, Color(0xFF28BA7A)),
    SKY_BLUE(R.string.color_seed_sky_blue, Color(0xFF039BE5)),
    SOFT_PINK(R.string.color_seed_soft_pink, Color(0xFFF05D74)),
    LIGHT_LAVENDER(R.string.color_seed_light_lavender, Color(0xFF8E7ACA)),
    INDIGO(R.string.color_seed_indigo, Color(0xFF3F51B5)),
    TEAL(R.string.color_seed_teal, Color(0xFF009688)),
    ORANGE(R.string.color_seed_orange, Color(0xFFEF6C00)),
    RED(R.string.color_seed_red, Color(0xFFD32F2F)),
}

@Composable
fun WindSendTheme(
    themePreference: ThemePreference,
    colorSeed: AppColorSeed,
    useDynamicColor: Boolean,
    content: @Composable () -> Unit,
) {
    val darkTheme = when (themePreference) {
        ThemePreference.FOLLOW_SYSTEM -> isSystemInDarkTheme()
        ThemePreference.LIGHT -> false
        ThemePreference.DARK -> true
    }

    val context = LocalContext.current
    val colorScheme = when {
        useDynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> seededDarkColorScheme(colorSeed.seedColor)
        else -> seededLightColorScheme(colorSeed.seedColor)
    }

    MaterialTheme(
        colorScheme = colorScheme,
        content = content,
    )
}

private fun seededLightColorScheme(seed: Color): ColorScheme = lightColorScheme(
    primary = seed,
    onPrimary = Color.White,
    primaryContainer = lerp(seed, Color.White, 0.82f),
    onPrimaryContainer = lerp(seed, Color.Black, 0.65f),
    secondary = lerp(seed, Color(0xFF625B71), 0.55f),
    secondaryContainer = lerp(seed, Color.White, 0.88f),
)

private fun seededDarkColorScheme(seed: Color): ColorScheme = darkColorScheme(
    primary = lerp(seed, Color.White, 0.45f),
    onPrimary = lerp(seed, Color.Black, 0.72f),
    primaryContainer = lerp(seed, Color.Black, 0.48f),
    onPrimaryContainer = lerp(seed, Color.White, 0.85f),
    secondary = lerp(seed, Color(0xFFCCC2DC), 0.55f),
    secondaryContainer = lerp(seed, Color.Black, 0.58f),
)
