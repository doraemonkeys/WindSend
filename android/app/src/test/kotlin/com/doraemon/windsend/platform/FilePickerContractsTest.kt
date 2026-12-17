package com.doraemon.windsend.platform

import android.content.ActivityNotFoundException
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FilePickerContractsTest {
    @Test
    fun validatesAndRestoresPersistedFilePickerPreferences() {
        assertTrue(FilePickerPreference.isValidPackageName("pl.solidexplorer2"))
        assertTrue(FilePickerPreference.isValidPackageName("bin.mt.plus"))
        assertTrue(FilePickerPreference.isValidPackageName("  com.mi.android.globalFileexplorer  "))
        assertFalse(FilePickerPreference.isValidPackageName(""))
        assertFalse(FilePickerPreference.isValidPackageName("   "))
        assertFalse(FilePickerPreference.isValidPackageName("singleword"))
        assertFalse(FilePickerPreference.isValidPackageName("com.has space.app"))
        assertFalse(FilePickerPreference.isValidPackageName("123.invalid.start"))

        assertEquals(
            FilePickerPreference.SystemDocument,
            FilePickerPreference.fromPersisted(null, null),
        )
        assertEquals(
            FilePickerPreference.SystemContent,
            FilePickerPreference.fromPersisted(FilePickerPreference.WIRE_SYSTEM_CONTENT, null),
        )
        assertEquals(
            FilePickerPreference.CustomApp("bin.mt.plus"),
            FilePickerPreference.fromPersisted(FilePickerPreference.WIRE_CUSTOM_APP, "  bin.mt.plus  "),
        )
        // Corrupted or blank persisted package for CUSTOM_APP safely reverts to SystemDocument.
        assertEquals(
            FilePickerPreference.SystemDocument,
            FilePickerPreference.fromPersisted(FilePickerPreference.WIRE_CUSTOM_APP, "   "),
        )
        assertEquals(
            FilePickerPreference.SystemDocument,
            FilePickerPreference.fromPersisted(FilePickerPreference.WIRE_CUSTOM_APP, "bad_pkg"),
        )
        assertNull(FilePickerPreference.customAppOrNull("invalid"))
        assertEquals(
            FilePickerPreference.CustomApp("bin.mt.plus"),
            FilePickerPreference.customAppOrNull("  bin.mt.plus  "),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun customAppRejectsUntrimmedPackageNameDirectly() {
        FilePickerPreference.CustomApp(" bin.mt.plus ")
    }

    @Test
    fun systemDocumentFallsBackToSystemContentOnStrippedRom() {
        var contentLaunched = false
        val outcome = FilePickerLaunchCoordinator.launchFilePicker(
            preference = FilePickerPreference.SystemDocument,
            launchSystemDocument = { throw ActivityNotFoundException("DocumentsUI disabled") },
            launchSystemContent = { contentLaunched = true },
            launchCustomApp = { error("Custom app must not be invoked") },
        )

        assertTrue(contentLaunched)
        val launched = outcome as FilePickerAttemptOutcome.Launched
        assertEquals(FilePickerPreference.SystemContent, launched.modeUsed)
        assertEquals(FilePickerPreference.SystemDocument, launched.fallbackFrom)
        assertTrue(launched.fallbackError is ActivityNotFoundException)
    }

    @Test
    fun systemContentFallsBackToSystemDocumentAndReportsFailureIfBothUnavailable() {
        var documentLaunched = false
        val rescued = FilePickerLaunchCoordinator.launchFilePicker(
            preference = FilePickerPreference.SystemContent,
            launchSystemDocument = { documentLaunched = true },
            launchSystemContent = { throw SecurityException("blocked") },
            launchCustomApp = { error("Custom app must not be invoked") },
        )
        assertTrue(documentLaunched)
        val launched = rescued as FilePickerAttemptOutcome.Launched
        assertEquals(FilePickerPreference.SystemDocument, launched.modeUsed)
        assertEquals(FilePickerPreference.SystemContent, launched.fallbackFrom)

        val bothFailed = FilePickerLaunchCoordinator.launchFilePicker(
            preference = FilePickerPreference.SystemDocument,
            launchSystemDocument = { throw ActivityNotFoundException("no open doc") },
            launchSystemContent = { throw ActivityNotFoundException("no get content") },
            launchCustomApp = { error("Custom app must not be invoked") },
        ) as FilePickerAttemptOutcome.Failed
        assertEquals(FilePickerPreference.SystemDocument, bothFailed.configuredPreference)
        assertTrue(bothFailed.fallbackAttempted)
        assertTrue(bothFailed.error is ActivityNotFoundException)
    }

    @Test
    fun customAppDoesNotSilentlyFallBackWhenTargetPackageIsUnavailable() {
        var fallbackTouched = false
        var launchedPkg: String? = null

        val ok = FilePickerLaunchCoordinator.launchFilePicker(
            preference = FilePickerPreference.CustomApp("pl.solidexplorer2"),
            launchSystemDocument = { fallbackTouched = true },
            launchSystemContent = { fallbackTouched = true },
            launchCustomApp = { pkg -> launchedPkg = pkg },
        )
        assertEquals("pl.solidexplorer2", launchedPkg)
        assertFalse(fallbackTouched)
        assertEquals(
            FilePickerAttemptOutcome.Launched(modeUsed = FilePickerPreference.CustomApp("pl.solidexplorer2")),
            ok,
        )

        val failed = FilePickerLaunchCoordinator.launchFilePicker(
            preference = FilePickerPreference.CustomApp("com.removed.files"),
            launchSystemDocument = { fallbackTouched = true },
            launchSystemContent = { fallbackTouched = true },
            launchCustomApp = { throw ActivityNotFoundException("package removed") },
        ) as FilePickerAttemptOutcome.Failed
        assertFalse(fallbackTouched)
        assertFalse(failed.fallbackAttempted)
        assertEquals(FilePickerPreference.CustomApp("com.removed.files"), failed.configuredPreference)
    }

    @Test(expected = IllegalStateException::class)
    fun launchCoordinatorDoesNotSwallowUnexpectedProgrammingErrors() {
        FilePickerLaunchCoordinator.launchFilePicker(
            preference = FilePickerPreference.SystemDocument,
            launchSystemDocument = { throw IllegalStateException("unexpected bug") },
            launchSystemContent = {},
            launchCustomApp = {},
        )
    }

    @Test
    fun launchGuardedSupportsOptionalFallbackAndClassifiesErrors() {
        val direct = FilePickerLaunchCoordinator.launchGuarded(primary = {})
        assertEquals(GuardedPickerAttemptOutcome.Launched(usedFallback = false), direct)

        val rescued = FilePickerLaunchCoordinator.launchGuarded(
            primary = { throw ActivityNotFoundException("no photo picker") },
            fallback = {},
        ) as GuardedPickerAttemptOutcome.Launched
        assertTrue(rescued.usedFallback)
        assertTrue(rescued.fallbackError is ActivityNotFoundException)

        val failedNoFallback = FilePickerLaunchCoordinator.launchGuarded(
            primary = { throw SecurityException("tree blocked") },
        ) as GuardedPickerAttemptOutcome.Failed
        assertFalse(failedNoFallback.fallbackAttempted)
        assertEquals(
            DiagnosticErrorKind.STORAGE_PERMISSION,
            FilePickerLaunchCoordinator.classifyLaunchError(failedNoFallback.error),
        )
        assertEquals(
            DiagnosticErrorKind.IO_SOURCE,
            FilePickerLaunchCoordinator.classifyLaunchError(ActivityNotFoundException("missing")),
        )
    }

    @Test
    fun deduplicatesPickedUrisPreservingOrderAndSkippingNulls() {
        assertEquals(
            listOf("content://a", "content://b", "content://c"),
            FilePickerIntentFactory.deduplicatePickedItems(
                primaryData = "content://a",
                clipItems = listOf("content://a", null, "content://b", "content://c", "content://b"),
            ),
        )
        assertEquals(
            listOf("content://only"),
            FilePickerIntentFactory.deduplicatePickedItems(
                primaryData = "content://only",
                clipItems = emptyList(),
            ),
        )
        assertTrue(
            FilePickerIntentFactory.deduplicatePickedItems<String>(
                primaryData = null,
                clipItems = listOf(null),
            ).isEmpty(),
        )
    }

    @Test
    fun deduplicatesAndSortsDiscoveredFilePickerAppsDeterministically() {
        val apps = FilePickerAppDiscovery.deduplicateAndSortApps(
            listOf(
                InstalledFilePickerApp("pl.solidexplorer2", "Solid Explorer"),
                InstalledFilePickerApp("bin.mt.plus", "MT Manager"),
                InstalledFilePickerApp("pl.solidexplorer2", "Duplicate Solid"),
                InstalledFilePickerApp("com.alpha.files", "   "),
                InstalledFilePickerApp("com.beta.files", "mt manager"),
            ),
        )

        assertEquals(
            listOf(
                InstalledFilePickerApp("com.alpha.files", "com.alpha.files"),
                InstalledFilePickerApp("bin.mt.plus", "MT Manager"),
                InstalledFilePickerApp("com.beta.files", "mt manager"),
                InstalledFilePickerApp("pl.solidexplorer2", "Solid Explorer"),
            ),
            apps,
        )
    }

    @Test
    fun picksDisplayLabelWithAppThenActivityThenPackageFallback() {
        assertEquals(
            "MT Manager",
            FilePickerAppDiscovery.pickDisplayLabel(
                appLabel = "  MT Manager  ",
                activityLabel = "File Picker",
                packageName = "bin.mt.plus",
            ),
        )
        assertEquals(
            "File Picker",
            FilePickerAppDiscovery.pickDisplayLabel(
                appLabel = "   ",
                activityLabel = " File Picker ",
                packageName = "bin.mt.plus",
            ),
        )
        assertEquals(
            "bin.mt.plus",
            FilePickerAppDiscovery.pickDisplayLabel(
                appLabel = null,
                activityLabel = "",
                packageName = "bin.mt.plus",
            ),
        )
    }
}
