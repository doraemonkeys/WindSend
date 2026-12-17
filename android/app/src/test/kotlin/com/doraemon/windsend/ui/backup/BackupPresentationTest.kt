package com.doraemon.windsend.ui.backup

import com.doraemon.windsend.R
import com.doraemon.windsend.platform.InstalledFilePickerApp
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
}
