package com.doraemon.windsend.transfer

import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.platform.ProcessForegroundState
import com.doraemon.windsend.protocol.transfer.SessionConnector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferReadGrantsTest {
    @Test
    fun localClipboardImageStillGetsABareServiceWhenLeavingForeground() = runTest {
        val f = ForegroundTransfers(backgroundScope)
        f.coordinator.startUpload(
            deviceId = "A",
            startKind = TransferStartKind.CLIPBOARD_IMAGE,
            sourceUriStrings = listOf("file:///sdcard/photo.jpg"),
            resolveBatch = { awaitCancellation() },
        )
        assertTrue(f.starts.isEmpty())
        f.controller.onUserLeavingForeground()
        assertEquals(listOf(emptyList<String>()), f.starts)
    }

    @Test
    fun mixedUploadForwardsOnlyDistinctContentUrisOnPromotionAndHandoff() = runTest {
        val f = ForegroundTransfers(backgroundScope)
        val first = "content://media/1"
        val second = "CONTENT://provider/2"
        val upload = f.coordinator.startUpload(
            deviceId = "A",
            sourceUriStrings = listOf("file:///a", first, second, first, "https://example.com/a"),
            resolveBatch = { awaitCancellation() },
        )
        f.controller.onUserLeavingForeground()
        assertEquals(listOf(listOf(first, second)), f.starts)
        assertTrue(f.controller.promoteForBackgroundHandoff(upload.transferId))
        assertEquals(listOf(listOf(first, second), listOf(first, second)), f.starts)
    }

    @Test
    fun localUploadJoiningADownloadDoesNotRequestAGrantRefresh() = runTest {
        val f = ForegroundTransfers(backgroundScope)
        f.coordinator.startDownload("A", singleDownloadPlan("a.bin", TransferForegroundController.IMMEDIATE_FGS_BYTES))
        assertEquals(listOf(emptyList<String>()), f.starts)
        f.coordinator.startUpload(
            deviceId = "B",
            sourceUriStrings = listOf("file:///sdcard/b.txt"),
            resolveBatch = { awaitCancellation() },
        )
        f.controller.onUserLeavingForeground()
        assertEquals(listOf(emptyList<String>()), f.starts)
    }

    @Test
    fun refreshSendsOnlyNewUrisAndHandoffSendsTheFullTransferSet() = runTest {
        val f = ForegroundTransfers(backgroundScope)
        val shared = "content://provider/shared"
        val extra = "content://provider/extra"
        f.coordinator.startUpload(
            deviceId = "A",
            sourceUriStrings = listOf(shared),
            resolveBatch = { awaitCancellation() },
        )
        f.controller.onUserLeavingForeground()
        val second = f.coordinator.startUpload(
            deviceId = "B",
            sourceUriStrings = listOf(shared, "file:///b", extra, extra),
            resolveBatch = { awaitCancellation() },
        )
        assertEquals(listOf(listOf(shared), listOf(extra)), f.starts)
        assertTrue(f.controller.promoteForBackgroundHandoff(second.transferId))
        assertEquals(listOf(shared, extra), f.starts.last())
    }

    private class ForegroundTransfers(scope: CoroutineScope) : ProcessForegroundState {
        override val isAnyActivityForeground = true
        override val isMainActivityResumed = true
        val starts = mutableListOf<List<String>>()
        private val registry = ActiveTransferRegistry()
        val controller = TransferForegroundController(
            scope = scope,
            currentSession = registry::foregroundSession,
            foregroundState = this,
            diagnostics = DiagnosticRecorder(),
            startForegroundService = { _, candidates -> starts.add(candidates.uris.toList()) },
        )
        val coordinator = createCoordinator(
            scope = scope,
            profiles = listOf("A", "B").associateWith { sampleProfile(it, it) },
            registry = registry,
            connector = SessionConnector { error("Unexpected connection") },
            awaitEnvironmentReady = { awaitCancellation() },
            onTransferLifecycleChanged = controller::onTransferLifecycleChanged,
        )
    }
}
