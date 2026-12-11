package com.doraemon.windsend.share

import com.doraemon.windsend.protocol.device.DeviceProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareShortcutPlannerTest {
    @Test
    fun roundTripsShortcutIdAndRejectsUnknownPrefixes() {
        val id = ShareShortcutPlanner.shortcutIdForDevice("abc-123")
        assertEquals("device:abc-123", id)
        assertEquals("abc-123", ShareShortcutPlanner.deviceIdFromShortcutId(id))
        assertNull(ShareShortcutPlanner.deviceIdFromShortcutId(null))
        assertNull(ShareShortcutPlanner.deviceIdFromShortcutId(""))
        assertNull(ShareShortcutPlanner.deviceIdFromShortcutId("device:"))
        assertNull(ShareShortcutPlanner.deviceIdFromShortcutId("other:abc-123"))
    }

    @Test
    fun detectsNoOpWhenDynamicShortcutsMatchAndNoStaleCachedEntriesExist() {
        val devices = listOf(profile("d1", "Work PC"), profile("d2", "Home PC"))
        val published = listOf(
            PublishedShortcutSnapshot(id = "device:d1", label = "Work PC", rank = 0),
            PublishedShortcutSnapshot(id = "device:d2", label = "Home PC", rank = 1),
        )

        val plan = ShareShortcutPlanner.plan(
            devices = devices,
            publishedDynamic = published,
            publishedCachedIds = setOf("device:d1", "device:d2"),
            maxShortcuts = 4,
        )

        assertFalse(plan.needsPublish)
        assertTrue(plan.staleIdsToRemove.isEmpty())
    }

    @Test
    fun removesDeletedDeviceFromBothDynamicAndCachedLongLivedShortcuts() {
        val devices = listOf(profile("d2", "Home PC"), profile("d1", "Renamed Work PC"))
        val published = listOf(
            PublishedShortcutSnapshot(id = "device:d1", label = "Work PC", rank = 0),
            PublishedShortcutSnapshot(id = "device:d2", label = "Home PC", rank = 1),
            PublishedShortcutSnapshot(id = "device:deleted", label = "Old Laptop", rank = 2),
        )

        val plan = ShareShortcutPlanner.plan(
            devices = devices,
            publishedDynamic = published,
            publishedCachedIds = setOf("device:ghost", "device:d2", "non_device_shortcut"),
            maxShortcuts = 4,
        )

        assertTrue(plan.needsPublish)
        assertEquals(listOf("d2", "d1"), plan.desiredDevices.map { it.id })
        assertEquals(listOf("device:deleted", "device:ghost"), plan.staleIdsToRemove)
    }

    @Test
    fun capsPublishedTargetsAndRemovesOverflowFromStaleList() {
        val devices = (1..5).map { profile("d$it", "PC-$it") }
        val plan = ShareShortcutPlanner.plan(
            devices = devices,
            publishedDynamic = emptyList(),
            publishedCachedIds = setOf("device:d4", "device:d5"),
            maxShortcuts = 3,
        )

        assertTrue(plan.needsPublish)
        assertEquals(listOf("d1", "d2", "d3"), plan.desiredDevices.map { it.id })
        assertEquals(listOf("device:d4", "device:d5"), plan.staleIdsToRemove)
    }

    private fun profile(id: String, name: String): DeviceProfile {
        return DeviceProfile(
            id = id,
            name = name,
            ip = "192.168.1.10",
            secretKeyHex = "00112233445566778899aabbccddeeff",
            trustedCertificatePem = "-----BEGIN CERTIFICATE-----\nFAKE\n-----END CERTIFICATE-----",
        )
    }
}
