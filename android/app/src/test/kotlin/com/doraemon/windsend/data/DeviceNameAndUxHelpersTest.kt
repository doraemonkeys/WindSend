package com.doraemon.windsend.data

import com.doraemon.windsend.platform.AppLanguage
import com.doraemon.windsend.ui.device.VisibleDragSlot
import com.doraemon.windsend.ui.device.computeDragSwapTargetIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceNameAndUxHelpersTest {
    @Test
    fun nextAvailableNameDeduplicatesSequentiallyAndTrims() {
        assertEquals("Workstation", DeviceNameResolver.nextAvailableName("Workstation", emptyList()))
        assertEquals(
            "Workstation (2)",
            DeviceNameResolver.nextAvailableName("Workstation", listOf("Workstation")),
        )
        assertEquals(
            "Workstation (3)",
            DeviceNameResolver.nextAvailableName(
                "  Workstation  ",
                listOf("Workstation", "Workstation (2)"),
            ),
        )
        assertEquals(
            "Workstation (2)",
            DeviceNameResolver.nextAvailableName(
                "Workstation",
                listOf("Workstation", "Workstation (3)"),
            ),
        )
        assertEquals(
            DeviceNameResolver.DEFAULT_DEVICE_NAME,
            DeviceNameResolver.nextAvailableName("   ", emptyList()),
        )
    }

    @Test
    fun appLanguageParsesBcp47TagsResiliently() {
        assertEquals(AppLanguage.FOLLOW_SYSTEM, AppLanguage.fromLanguageTag(null))
        assertEquals(AppLanguage.FOLLOW_SYSTEM, AppLanguage.fromLanguageTag(""))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromLanguageTag("en"))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromLanguageTag("en-US"))
        assertEquals(AppLanguage.CHINESE, AppLanguage.fromLanguageTag("zh"))
        assertEquals(AppLanguage.CHINESE, AppLanguage.fromLanguageTag("zh-Hans-CN"))
        assertEquals(AppLanguage.CHINESE, AppLanguage.fromLanguageTag("zh_TW,en-US"))
        assertEquals(AppLanguage.FOLLOW_SYSTEM, AppLanguage.fromLanguageTag("fr-FR"))
    }

    @Test
    fun dragSwapTargetTriggersOnlyWhenCrossingAdjacentMidpoint() {
        val slots = listOf(
            VisibleDragSlot(index = 0, offsetPx = 0, sizePx = 100),
            VisibleDragSlot(index = 1, offsetPx = 110, sizePx = 100),
            VisibleDragSlot(index = 2, offsetPx = 220, sizePx = 100),
        )

        // Item 0 center is 50; item 1 center is 160 -> needs > 110px downward drag.
        assertNull(computeDragSwapTargetIndex(0, 80f, slots, itemCount = 3))
        assertEquals(1, computeDragSwapTargetIndex(0, 120f, slots, itemCount = 3))

        // Item 1 center is 160; item 0 center is 50 -> needs < -110px upward drag.
        assertNull(computeDragSwapTargetIndex(1, -90f, slots, itemCount = 3))
        assertEquals(0, computeDragSwapTargetIndex(1, -120f, slots, itemCount = 3))

        // Out-of-bounds boundaries never swap past ends.
        assertNull(computeDragSwapTargetIndex(0, -150f, slots, itemCount = 3))
        assertNull(computeDragSwapTargetIndex(2, 150f, slots, itemCount = 3))
    }
}
