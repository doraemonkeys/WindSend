package com.doraemon.windsend.data

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.platform.AppLanguage
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.share.shouldDismissSheetDrag
import com.doraemon.windsend.ui.device.ComposerSendState
import com.doraemon.windsend.ui.device.TextComposerState
import com.doraemon.windsend.ui.device.VisibleDragSlot
import com.doraemon.windsend.ui.device.applyRelayEnabledToggle
import com.doraemon.windsend.ui.device.canToggleRelayEnabled
import com.doraemon.windsend.ui.device.computeDragSwapTargetIndex
import com.doraemon.windsend.ui.device.reconcileOrderedDeviceIds
import com.doraemon.windsend.ui.layout.withoutBottom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    fun wrappedDeviceNameDoesNotMoveTheDraggedCardAwayFromTheFinger() {
        val short = VisibleDragSlot(index = 0, offsetPx = 20, sizePx = 80)
        val tall = VisibleDragSlot(index = 1, offsetPx = 108, sizePx = 120)
        assertEquals(128, short.shiftAfterSwapWith(tall))
        assertEquals(-88, tall.shiftAfterSwapWith(short))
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

    @Test
    fun reconcileOrderedDeviceIdsPreservesInProgressOrderAcrossBackgroundIpUpdates() {
        val d1 = sampleDevice("d1", "192.168.1.10")
        val d2 = sampleDevice("d2", "192.168.1.11")
        val d3 = sampleDevice("d3", "192.168.1.12")
        val d4 = sampleDevice("d4", "192.168.1.13")

        // User dragged d3 to top: [d3, d1, d2], then background LAN heal updates d1's IP.
        val afterIpHeal = reconcileOrderedDeviceIds(
            currentOrder = listOf("d3", "d1", "d2"),
            latestDevices = listOf(d1.copy(ip = "192.168.1.99"), d2, d3),
        )
        assertEquals(listOf("d3", "d1", "d2"), afterIpHeal)

        // If d2 is deleted and d4 is added, remaining custom order stays intact and d4 appends.
        val afterAddRemove = reconcileOrderedDeviceIds(
            currentOrder = listOf("d3", "d1", "d2"),
            latestDevices = listOf(d1, d3, d4),
        )
        assertEquals(listOf("d3", "d1", "d4"), afterAddRemove)
    }

    @Test
    fun shareSheetDragDismissesOnDistanceOrDownwardFling() {
        assertFalse(shouldDismissSheetDrag(offsetPx = 40f, velocityPxPerSec = 100f, dismissDistancePx = 96f, dismissVelocityPxPerSec = 560f))
        assertTrue(shouldDismissSheetDrag(offsetPx = 96f, velocityPxPerSec = 0f, dismissDistancePx = 96f, dismissVelocityPxPerSec = 560f))
        assertTrue(shouldDismissSheetDrag(offsetPx = 20f, velocityPxPerSec = 600f, dismissDistancePx = 96f, dismissVelocityPxPerSec = 560f))
        assertFalse(shouldDismissSheetDrag(offsetPx = 0f, velocityPxPerSec = -800f, dismissDistancePx = 96f, dismissVelocityPxPerSec = 560f))
    }

    @Test
    fun paddingWithoutBottomPreservesTopAndSidesWhileClearingBottomInset() {
        val insets = PaddingValues(start = 8.dp, top = 64.dp, end = 12.dp, bottom = 28.dp)
        val strippedLtr = insets.withoutBottom(LayoutDirection.Ltr)
        assertEquals(8.dp, strippedLtr.calculateLeftPadding(LayoutDirection.Ltr))
        assertEquals(64.dp, strippedLtr.calculateTopPadding())
        assertEquals(12.dp, strippedLtr.calculateRightPadding(LayoutDirection.Ltr))
        assertEquals(0.dp, strippedLtr.calculateBottomPadding())

        val strippedRtl = insets.withoutBottom(LayoutDirection.Rtl)
        assertEquals(12.dp, strippedRtl.calculateLeftPadding(LayoutDirection.Rtl))
        assertEquals(64.dp, strippedRtl.calculateTopPadding())
        assertEquals(8.dp, strippedRtl.calculateRightPadding(LayoutDirection.Rtl))
        assertEquals(0.dp, strippedRtl.calculateBottomPadding())
    }

    @Test
    fun deviceEndpointRejectsBlankBracketsAndWhitespaceWhilePreservingValidHosts() {
        assertNull(DeviceEndpoint.parseOrNull("[ ]", 6779))
        assertNull(DeviceEndpoint.parseOrNull("[]", 6779))
        assertNull(DeviceEndpoint.parseOrNull("[   ]", 6779))
        assertNull(DeviceEndpoint.parseOrNull("192.168.1.10 extra", 6779))
        assertNull(DeviceEndpoint.parseOrNull("   ", 6779))

        assertEquals("::1", DeviceEndpoint.parseOrNull("[::1]", 6779)?.host)
        assertEquals("192.168.1.10", DeviceEndpoint.parseOrNull(" 192.168.1.10 ", 6779)?.host)
        assertEquals("desktop.local", DeviceEndpoint.parseOrNull("desktop.local", 6779)?.host)
    }

    @Test
    fun textComposerStateKeepsSendingLockedWhileTypingAndDoesNotMarkUnsentEditsAsSent() {
        val initial = TextComposerState(TextFieldValue("hello"))
        val (sending, payload) = initial.startSend()!!
        assertEquals("hello", payload)
        assertTrue(sending.isSending)
        assertFalse(sending.canSend)
        assertFalse(sending.canClear)

        // Typing while SENDING must NOT reset state to IDLE or allow duplicate sends.
        val editedWhileSending = sending.edit(TextFieldValue("hello world"))
        assertEquals("hello world", editedWhileSending.draft.text)
        assertEquals(ComposerSendState.Sending, editedWhileSending.sendState)
        assertFalse(editedWhileSending.canSend)
        assertNull(editedWhileSending.startSend())

        // Clearing while SENDING must be ignored.
        assertEquals(editedWhileSending, editedWhileSending.onCleared())

        // When the earlier snapshot completes, unsent edits must return to IDLE (NOT SENT).
        val afterEditedSuccess = editedWhileSending.onSendSucceeded(payload, "Sent to PC")
        assertEquals(ComposerSendState.Idle, afterEditedSuccess.sendState)
        assertNull(afterEditedSuccess.statusMessage)
        assertTrue(afterEditedSuccess.canSend)

        // When text was NOT edited during SENDING, completion transitions to SENT.
        val afterUneditedSuccess = sending.onSendSucceeded(payload, "Sent to PC")
        assertEquals(ComposerSendState.Sent("Sent to PC"), afterUneditedSuccess.sendState)
        assertEquals("Sent to PC", afterUneditedSuccess.statusMessage)
    }

    @Test
    fun movingTheCursorPreservesFailureDetailsUntilTheUserActuallyEdits() {
        val draft = TextFieldValue("12345678", TextRange(8))
        val failed = TextComposerState(draft).onSendFailed("failed", "op-1")
        val moved = failed.edit(draft.copy(selection = TextRange(2, 6)))
        assertEquals("op-1", moved.failedOpId)
        assertEquals(TextRange(2, 6), moved.draft.selection)
        val edited = moved.edit(TextFieldValue("129078", TextRange(4)))
        assertNull(edited.failedOpId)
        assertEquals("129078", edited.startSend()!!.second)
    }

    @Test
    fun relayToggleGuardPreventsZombieDeviceWhenDirectHostIsBlank() {
        val relayOnly = sampleDevice("d-relay", "").copy(
            enableRelay = true,
            onlyUseRelay = true,
            relayServerAddress = "relay.example.com:6778",
        )
        assertFalse(canToggleRelayEnabled(relayOnly, targetEnabled = false))
        assertEquals(relayOnly, applyRelayEnabledToggle(relayOnly, targetEnabled = false))

        // Corrupted/legacy empty-IP device with relay disabled can still turn relay ON.
        val zombie = relayOnly.copy(enableRelay = false, onlyUseRelay = false)
        assertTrue(canToggleRelayEnabled(zombie, targetEnabled = true))
        assertTrue(applyRelayEnabledToggle(zombie, targetEnabled = true).enableRelay)

        // Device with direct IP can disable relay cleanly and clears onlyUseRelay.
        val dualPath = sampleDevice("d-dual", "192.168.1.20").copy(
            enableRelay = true,
            onlyUseRelay = true,
            relayServerAddress = "relay.example.com:6778",
        )
        assertTrue(canToggleRelayEnabled(dualPath, targetEnabled = false))
        val disabled = applyRelayEnabledToggle(dualPath, targetEnabled = false)
        assertFalse(disabled.enableRelay)
        assertFalse(disabled.onlyUseRelay)
    }

    private fun sampleDevice(id: String, ip: String): DeviceProfile = DeviceProfile(
        id = id,
        name = "PC-$id",
        ip = ip,
        secretKeyHex = "aa".repeat(32),
        trustedCertificatePem = "-----BEGIN CERTIFICATE-----\nA\n-----END CERTIFICATE-----",
    )
}
