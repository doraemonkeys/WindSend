package com.doraemon.windsend.ui.backup

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.backup.BackupContents
import com.doraemon.windsend.backup.ConflictPolicy
import com.doraemon.windsend.backup.RestoreSelection
import com.doraemon.windsend.backup.plan
import com.doraemon.windsend.platform.InstalledFilePickerApp
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.runtime.AppUiSettings
import com.doraemon.windsend.runtime.PortableSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupPresentationTest {
    @Test
    fun plainBackupWarningMatchesSelectedExportPayload() {
        assertEquals(
            PlainBackupWarning(R.string.backup_plain_warning, containsSecrets = true),
            plainBackupWarningOrNull(includeDevices = true, includeSettings = true),
        )
        assertEquals(
            PlainBackupWarning(R.string.backup_plain_devices_warning, containsSecrets = true),
            plainBackupWarningOrNull(includeDevices = true, includeSettings = false),
        )
        assertEquals(
            PlainBackupWarning(R.string.backup_plain_settings_warning, containsSecrets = false),
            plainBackupWarningOrNull(includeDevices = false, includeSettings = true),
        )
        assertNull(plainBackupWarningOrNull(includeDevices = false, includeSettings = false))
    }

    @Test
    fun customPickerPreviewUsesResolvedAppNameOnlyWhenAvailableForSamePackage() {
        val pending = resolveCustomPickerPreview("bin.mt.plus", CustomPickerProbeState.Pending)
        assertEquals("bin.mt.plus", pending.displayLabel)
        assertFalse(pending.showMissingWarning)

        val available = resolveCustomPickerPreview(
            "bin.mt.plus",
            CustomPickerProbeState.Available(InstalledFilePickerApp("bin.mt.plus", "MT Manager")),
        )
        assertEquals("MT Manager", available.displayLabel)
        assertFalse(available.showMissingWarning)

        val missing = resolveCustomPickerPreview(
            "bin.mt.plus",
            CustomPickerProbeState.Missing("bin.mt.plus"),
        )
        assertEquals("bin.mt.plus", missing.displayLabel)
        assertTrue(missing.showMissingWarning)

        // Stale probe results from a previously previewed package must never leak into the new package.
        val staleAvailable = resolveCustomPickerPreview(
            "pl.solidexplorer2",
            CustomPickerProbeState.Available(InstalledFilePickerApp("bin.mt.plus", "MT Manager")),
        )
        assertEquals("pl.solidexplorer2", staleAvailable.displayLabel)
        assertFalse(staleAvailable.showMissingWarning)

        val staleMissing = resolveCustomPickerPreview(
            "pl.solidexplorer2",
            CustomPickerProbeState.Missing("bin.mt.plus"),
        )
        assertEquals("pl.solidexplorer2", staleMissing.displayLabel)
        assertFalse(staleMissing.showMissingWarning)
    }

    @Test
    fun restoreAllSkippedHintMatchesBackupSettingsAvailability() {
        val existing = DeviceProfile(
            id = "11111111-1111-4111-8111-111111111111",
            name = "Workstation",
            ip = "192.168.1.42",
            secretKeyHex = "a1".repeat(32),
            trustedCertificatePem = "cert-existing",
        )
        val fresh = existing.copy(
            id = "22222222-2222-4222-8222-222222222222",
            name = "Laptop",
            ip = "192.168.1.43",
            secretKeyHex = "b2".repeat(32),
            trustedCertificatePem = "cert-fresh",
        )
        val settings = PortableSettings.from(AppUiSettings(defaultLocalDeviceName = "Pixel 9"))
        val devicesOnlyBackup = BackupContents(1L, "Phone", "0.9", listOf(existing), settings = null)
        val fullBackup = devicesOnlyBackup.copy(settings = settings)
        val mixedDevicesOnlyBackup = devicesOnlyBackup.copy(devices = listOf(existing, fresh))
        val settingsOnlyBackup = BackupContents(1L, "Phone", "0.9", emptyList(), settings = settings)

        val devicesOnlySelection = RestoreSelection(devicesOnlyBackup)
        assertEquals(
            R.string.backup_all_skipped_devices_only_hint,
            restoreAllSkippedHintOrNull(
                devicesOnlyBackup,
                devicesOnlySelection,
                devicesOnlyBackup.plan(listOf(existing), devicesOnlySelection),
            ),
        )

        val updateSelection = devicesOnlySelection.copy(conflicts = ConflictPolicy.UPDATE)
        assertNull(
            restoreAllSkippedHintOrNull(
                devicesOnlyBackup,
                updateSelection,
                devicesOnlyBackup.plan(listOf(existing), updateSelection),
            ),
        )

        val emptySelection = devicesOnlySelection.copy(ids = emptySet())
        assertNull(
            restoreAllSkippedHintOrNull(
                devicesOnlyBackup,
                emptySelection,
                devicesOnlyBackup.plan(listOf(existing), emptySelection),
            ),
        )

        val defaultFullSelection = RestoreSelection(fullBackup)
        assertNull(
            restoreAllSkippedHintOrNull(
                fullBackup,
                defaultFullSelection,
                fullBackup.plan(listOf(existing), defaultFullSelection),
            ),
        )

        val fullWithoutSettingsSelection = defaultFullSelection.copy(includeSettings = false)
        assertEquals(
            R.string.backup_all_skipped_hint,
            restoreAllSkippedHintOrNull(
                fullBackup,
                fullWithoutSettingsSelection,
                fullBackup.plan(listOf(existing), fullWithoutSettingsSelection),
            ),
        )

        val allMixedSelection = RestoreSelection(mixedDevicesOnlyBackup)
        assertNull(
            restoreAllSkippedHintOrNull(
                mixedDevicesOnlyBackup,
                allMixedSelection,
                mixedDevicesOnlyBackup.plan(listOf(existing), allMixedSelection),
            ),
        )

        val existingOnlyMixedSelection = allMixedSelection.copy(ids = setOf(existing.id))
        assertEquals(
            R.string.backup_all_skipped_devices_only_hint,
            restoreAllSkippedHintOrNull(
                mixedDevicesOnlyBackup,
                existingOnlyMixedSelection,
                mixedDevicesOnlyBackup.plan(listOf(existing), existingOnlyMixedSelection),
            ),
        )

        val uncheckedSettingsSelection = RestoreSelection(settingsOnlyBackup).copy(includeSettings = false)
        assertNull(
            restoreAllSkippedHintOrNull(
                settingsOnlyBackup,
                uncheckedSettingsSelection,
                settingsOnlyBackup.plan(listOf(existing), uncheckedSettingsSelection),
            ),
        )
    }

    @Test
    fun backupNoticeActionPrioritizesWarningsAndGatesReturnHomeOnHomeOrigin() {
        val device = DeviceProfile(
            id = "11111111-1111-4111-8111-111111111111",
            name = "Workstation",
            ip = "192.168.1.42",
            secretKeyHex = "a1".repeat(32),
            trustedCertificatePem = "cert-existing",
        )
        val contents = BackupContents(1L, "Phone", "0.9", listOf(device), settings = null)
        val plan = contents.plan(emptyList(), RestoreSelection(contents))

        assertNull(resolveBackupNoticeAction(BackupNotice.Exported, hasReturnHomeAction = true))
        assertNull(resolveBackupNoticeAction(BackupNotice.Exported, hasReturnHomeAction = false))

        val cleanRestore = BackupNotice.Restored(plan)
        assertEquals(
            BackupNoticeAction.ReturnHome,
            resolveBackupNoticeAction(cleanRestore, hasReturnHomeAction = true),
        )
        assertNull(resolveBackupNoticeAction(cleanRestore, hasReturnHomeAction = false))

        val localeWarning = BackupNotice.Restored(
            plan = plan,
            warning = RestoreWarning.LOCALE_REFRESH_FAILED,
            opId = "op-locale",
        )
        assertEquals(
            BackupNoticeAction.OpenDiagnostics("op-locale"),
            resolveBackupNoticeAction(localeWarning, hasReturnHomeAction = true),
        )
        assertEquals(
            BackupNoticeAction.OpenDiagnostics("op-locale"),
            resolveBackupNoticeAction(localeWarning, hasReturnHomeAction = false),
        )

        val partialCommitWarning = BackupNotice.Restored(
            plan = plan,
            warning = RestoreWarning.PARTIAL_COMMIT,
            opId = "op-partial",
        )
        assertEquals(
            BackupNoticeAction.OpenDiagnostics("op-partial"),
            resolveBackupNoticeAction(partialCommitWarning, hasReturnHomeAction = true),
        )

        val warningWithoutOpId = BackupNotice.Restored(
            plan = plan,
            warning = RestoreWarning.LOCALE_REFRESH_FAILED,
            opId = "   ",
        )
        assertNull(resolveBackupNoticeAction(warningWithoutOpId, hasReturnHomeAction = true))
    }

    @Test
    fun backupListContentInsetsReservesBottomNavOnlyWhenUncoveredByImeAndIgnoresSideNav() {
        val density = Density(density = 2f)

        val portraitClosed = backupListContentInsets(
            basePadding = 16.dp,
            navigationBars = WindowInsets(bottom = 24.dp),
            ime = WindowInsets(0, 0, 0, 0),
        )
        assertEquals(32, portraitClosed.getLeft(density, LayoutDirection.Ltr))
        assertEquals(32, portraitClosed.getTop(density))
        assertEquals(32, portraitClosed.getRight(density, LayoutDirection.Ltr))
        assertEquals(80, portraitClosed.getBottom(density))

        // Once the IME covers the navigation bar, tail content padding collapses back to basePadding.
        val portraitImeOpen = backupListContentInsets(
            basePadding = 16.dp,
            navigationBars = WindowInsets(bottom = 48.dp),
            ime = WindowInsets(bottom = 300.dp),
        )
        assertEquals(32, portraitImeOpen.getBottom(density))

        // During IME slide-in/out while partially overlapping the nav bar, only the uncovered remainder applies.
        val portraitImeAnimating = backupListContentInsets(
            basePadding = 16.dp,
            navigationBars = WindowInsets(bottom = 48.dp),
            ime = WindowInsets(bottom = 20.dp),
        )
        assertEquals(88, portraitImeAnimating.getBottom(density))

        // Landscape 3-button nav bars sit on left/right and are already handled by outerPadding.
        val landscapeSideNav = backupListContentInsets(
            basePadding = 16.dp,
            navigationBars = WindowInsets(left = 0.dp, top = 0.dp, right = 48.dp, bottom = 0.dp),
            ime = WindowInsets(0, 0, 0, 0),
        )
        assertEquals(32, landscapeSideNav.getLeft(density, LayoutDirection.Ltr))
        assertEquals(32, landscapeSideNav.getRight(density, LayoutDirection.Ltr))
        assertEquals(32, landscapeSideNav.getLeft(density, LayoutDirection.Rtl))
        assertEquals(32, landscapeSideNav.getRight(density, LayoutDirection.Rtl))
        assertEquals(32, landscapeSideNav.getBottom(density))
    }
}
