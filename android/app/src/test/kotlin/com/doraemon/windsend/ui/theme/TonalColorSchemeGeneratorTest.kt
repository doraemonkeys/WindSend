package com.doraemon.windsend.ui.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TonalColorSchemeGeneratorTest {
    @Test
    fun exposesAllEighteenFlutterColorSeeds() {
        assertEquals(18, AppColorSeed.entries.size)
    }

    @Test
    fun allEighteenSeedsMeetWcagContrastInLightAndDarkThemes() {
        for (seed in AppColorSeed.entries) {
            for (darkTheme in listOf(false, true)) {
                val scheme = seed.colorScheme(darkTheme = darkTheme)
                val tag = "${seed.name}/${if (darkTheme) "dark" else "light"}"

                assertContrast(tag, "primary/onPrimary", scheme.onPrimary, scheme.primary, 4.5)
                assertContrast(
                    tag,
                    "primaryContainer/onPrimaryContainer",
                    scheme.onPrimaryContainer,
                    scheme.primaryContainer,
                    4.5,
                )
                assertContrast(tag, "secondary/onSecondary", scheme.onSecondary, scheme.secondary, 4.5)
                assertContrast(
                    tag,
                    "secondaryContainer/onSecondaryContainer",
                    scheme.onSecondaryContainer,
                    scheme.secondaryContainer,
                    4.5,
                )
                assertContrast(tag, "tertiary/onTertiary", scheme.onTertiary, scheme.tertiary, 4.5)
                assertContrast(
                    tag,
                    "tertiaryContainer/onTertiaryContainer",
                    scheme.onTertiaryContainer,
                    scheme.tertiaryContainer,
                    4.5,
                )
                assertContrast(tag, "surface/onSurface", scheme.onSurface, scheme.surface, 10.0)
                assertContrast(
                    tag,
                    "surfaceContainer/onSurfaceVariant",
                    scheme.onSurfaceVariant,
                    scheme.surfaceContainer,
                    4.5,
                )
                assertContrast(
                    tag,
                    "inverseSurface/inverseOnSurface",
                    scheme.inverseOnSurface,
                    scheme.inverseSurface,
                    10.0,
                )
                assertContrast(
                    tag,
                    "inverseSurface/inversePrimary",
                    scheme.inversePrimary,
                    scheme.inverseSurface,
                    4.5,
                )
                assertContrast(tag, "error/onError", scheme.onError, scheme.error, 4.5)
                assertContrast(
                    tag,
                    "errorContainer/onErrorContainer",
                    scheme.onErrorContainer,
                    scheme.errorContainer,
                    4.5,
                )
            }
        }
    }

    @Test
    fun nonBaselineSeedsDoNotLeakDefaultMaterialPurpleIntoSurfaceTertiaryOrInverseSlots() {
        val defaultLight = lightColorScheme()
        val defaultDark = darkColorScheme()
        val nonPurpleSeeds = listOf(
            AppColorSeed.MINT_GREEN,
            AppColorSeed.SKY_BLUE,
            AppColorSeed.TEAL,
            AppColorSeed.YELLOW,
            AppColorSeed.ORANGE,
            AppColorSeed.RED,
        )

        for (seed in nonPurpleSeeds) {
            val light = seed.colorScheme(darkTheme = false)
            assertNotEquals("${seed.name} light surface leaked default", defaultLight.surface, light.surface)
            assertNotEquals(
                "${seed.name} light surfaceContainer leaked default",
                defaultLight.surfaceContainer,
                light.surfaceContainer,
            )
            assertNotEquals("${seed.name} light tertiary leaked default", defaultLight.tertiary, light.tertiary)
            assertNotEquals(
                "${seed.name} light inversePrimary leaked default",
                defaultLight.inversePrimary,
                light.inversePrimary,
            )

            val dark = seed.colorScheme(darkTheme = true)
            assertNotEquals("${seed.name} dark surface leaked default", defaultDark.surface, dark.surface)
            assertNotEquals(
                "${seed.name} dark surfaceContainer leaked default",
                defaultDark.surfaceContainer,
                dark.surfaceContainer,
            )
            assertNotEquals("${seed.name} dark tertiary leaked default", defaultDark.tertiary, dark.tertiary)
            assertNotEquals(
                "${seed.name} dark inversePrimary leaked default",
                defaultDark.inversePrimary,
                dark.inversePrimary,
            )
        }
    }

    private fun assertContrast(
        tag: String,
        pair: String,
        fg: androidx.compose.ui.graphics.Color,
        bg: androidx.compose.ui.graphics.Color,
        minRatio: Double,
    ) {
        val ratio = TonalColorSchemeGenerator.contrastRatio(fg, bg)
        assertTrue(
            "$tag $pair contrast ratio $ratio fell below $minRatio",
            ratio >= minRatio,
        )
    }
}
