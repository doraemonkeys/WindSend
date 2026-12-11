package com.doraemon.windsend.transfer

import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.platform.ProcessForegroundState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class TransferForegroundControllerTest {
    private class FakeForegroundState(
        @Volatile override var isAnyActivityForeground: Boolean = true,
        @Volatile override var isMainActivityResumed: Boolean = true,
    ) : ProcessForegroundState

    @Test
    fun shortClipboardImageCompletingBeforeGraceNeverStartsFgsOrPromptsPermission() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val starts = AtomicInteger(0)
        val stops = AtomicInteger(0)
        val prompts = AtomicInteger(0)

        try {
            val controller = TransferForegroundController(
                scope = scope,
                foregroundState = FakeForegroundState(isAnyActivityForeground = true, isMainActivityResumed = true),
                diagnostics = DiagnosticRecorder(),
                startForegroundService = { _ -> starts.incrementAndGet(); true },
                stopForegroundService = { stops.incrementAndGet() },
                shortTransferGraceMs = 150L,
            )
            val collector = scope.launch {
                controller.notificationPromptEvents.collect { prompts.incrementAndGet() }
            }

            val transfer = sampleState(
                startKind = TransferStartKind.CLIPBOARD_IMAGE,
                totalBytes = 180 * 1024L,
                totalFiles = 1,
            )
            controller.onActiveTransfersChanged(mapOf(transfer.deviceId to transfer))
            delay(40L)
            controller.onActiveTransfersChanged(emptyMap())
            delay(200L)

            assertEquals(0, starts.get())
            assertEquals(0, stops.get())
            assertEquals(0, prompts.get())
            assertFalse(controller.isForegroundServiceActive)
            collector.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun largeDownloadAndFolderUploadPromoteImmediatelyAndEmitPromptOnlyInMainForeground() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val starts = AtomicInteger(0)
        val stops = AtomicInteger(0)
        val prompts = AtomicInteger(0)
        val fg = FakeForegroundState(isAnyActivityForeground = true, isMainActivityResumed = true)

        try {
            val controller = TransferForegroundController(
                scope = scope,
                foregroundState = fg,
                diagnostics = DiagnosticRecorder(),
                startForegroundService = { _ -> starts.incrementAndGet(); true },
                stopForegroundService = { stops.incrementAndGet() },
                shortTransferGraceMs = 500L,
            )
            val collector = scope.launch {
                controller.notificationPromptEvents.collect { prompts.incrementAndGet() }
            }
            delay(20L)

            val largeDownload = sampleState(
                startKind = TransferStartKind.DOWNLOAD,
                direction = TransferDirection.DOWNLOAD,
                totalBytes = 12L * 1024L * 1024L,
                totalFiles = 1,
            )
            controller.onActiveTransfersChanged(mapOf(largeDownload.deviceId to largeDownload))
            delay(30L)

            assertTrue(controller.isForegroundServiceActive)
            assertEquals(1, starts.get())
            assertEquals(1, prompts.get())

            controller.onActiveTransfersChanged(emptyMap())
            assertFalse(controller.isForegroundServiceActive)
            assertEquals(1, stops.get())

            // Simulate ShareReceiverActivity in foreground (MainActivity NOT resumed):
            // folder upload still promotes FGS immediately, but MUST NOT trigger permission prompt.
            fg.isMainActivityResumed = false
            val folderUpload = sampleState(
                startKind = TransferStartKind.FOLDER_UPLOAD,
                totalBytes = 0L,
                totalFiles = 0,
            )
            controller.onActiveTransfersChanged(mapOf(folderUpload.deviceId to folderUpload))
            delay(30L)

            assertEquals(2, starts.get())
            assertEquals(1, prompts.get())
            collector.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun graceTimerPromotesSlowTransferInForegroundAndSkipsWhenAppAlreadyBackgrounded() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val starts = AtomicInteger(0)
        val fg = FakeForegroundState(isAnyActivityForeground = true, isMainActivityResumed = true)

        try {
            val controller = TransferForegroundController(
                scope = scope,
                foregroundState = fg,
                diagnostics = DiagnosticRecorder(),
                startForegroundService = { _ -> starts.incrementAndGet(); true },
                stopForegroundService = {},
                shortTransferGraceMs = 80L,
            )

            // Case 1: App leaves foreground before grace expires -> skip FGS start to avoid Android 12+ exception.
            val small = sampleState(startKind = TransferStartKind.FILE_UPLOAD, totalBytes = 64 * 1024L, totalFiles = 1)
            controller.onActiveTransfersChanged(mapOf(small.deviceId to small))
            fg.isAnyActivityForeground = false
            delay(140L)
            assertEquals(0, starts.get())
            assertFalse(controller.isForegroundServiceActive)

            // Case 2: Reset, stay foreground past grace window -> promotes cleanly.
            controller.onActiveTransfersChanged(emptyMap())
            fg.isAnyActivityForeground = true
            controller.onActiveTransfersChanged(mapOf(small.deviceId to small))
            delay(140L)
            assertEquals(1, starts.get())
            assertTrue(controller.isForegroundServiceActive)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun userLeavingForegroundAndBackgroundHandoffPromoteAndRefreshUriGrants() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val starts = AtomicInteger(0)
        val stops = AtomicInteger(0)
        val handoffStarts = AtomicInteger(0)

        try {
            val controller = TransferForegroundController(
                scope = scope,
                foregroundState = FakeForegroundState(isAnyActivityForeground = true, isMainActivityResumed = false),
                diagnostics = DiagnosticRecorder(),
                startForegroundService = { _ -> starts.incrementAndGet(); true },
                stopForegroundService = { stops.incrementAndGet() },
                shortTransferGraceMs = 5_000L,
            )

            val small = sampleState(startKind = TransferStartKind.FILE_UPLOAD, totalBytes = 1024L, totalFiles = 1)
            controller.onActiveTransfersChanged(mapOf(small.deviceId to small))
            assertEquals(0, starts.get())

            controller.onUserLeavingForeground()
            assertEquals(1, starts.get())
            assertTrue(controller.isForegroundServiceActive)

            // Even when FGS is already active (e.g. >4 MiB share upload), background handoff must
            // still invoke promoteAction so temporary content:// read grants reach the service.
            val handedOffWhileActive = controller.promoteForBackgroundHandoff(reason = "share_user_leave_handoff") {
                handoffStarts.incrementAndGet()
                true
            }
            assertTrue(handedOffWhileActive)
            assertEquals(1, handoffStarts.get())
            assertTrue(controller.isForegroundServiceActive)

            // Once transfers drain, a late handoff must stop immediately and never leak fgsActive=true.
            controller.onActiveTransfersChanged(emptyMap())
            assertFalse(controller.isForegroundServiceActive)
            val lateHandoff = controller.promoteForBackgroundHandoff {
                handoffStarts.incrementAndGet()
                true
            }
            assertFalse(lateHandoff)
            assertFalse(controller.isForegroundServiceActive)
            assertEquals(2, stops.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun concurrentSecondDeviceUploadRefreshesUriGrantsWhileFgsAlreadyActiveWithoutReprompting() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val grantedBatches = mutableListOf<List<String>>()
        val prompts = AtomicInteger(0)
        var currentUris: List<String> = listOf("content://provider/dev1/a")
        val fg = FakeForegroundState(isAnyActivityForeground = true, isMainActivityResumed = true)

        try {
            val controller = TransferForegroundController(
                scope = scope,
                foregroundState = fg,
                diagnostics = DiagnosticRecorder(),
                startForegroundService = { uris ->
                    grantedBatches.add(uris)
                    true
                },
                stopForegroundService = {},
                activeRetainedUrisProvider = { currentUris },
                shortTransferGraceMs = 5_000L,
            )
            val collector = scope.launch {
                controller.notificationPromptEvents.collect { prompts.incrementAndGet() }
            }
            delay(20L)

            // 1. Device 1 large upload promotes FGS with dev1 URI and emits 1 notification prompt.
            val dev1 = sampleState(
                transferId = "tx-1",
                deviceId = "dev-1",
                startKind = TransferStartKind.FILE_UPLOAD,
                totalBytes = 10L * 1024L * 1024L,
                totalFiles = 1,
            )
            controller.onActiveTransfersChanged(mapOf(dev1.deviceId to dev1))
            delay(20L)
            assertEquals(listOf(listOf("content://provider/dev1/a")), grantedBatches)
            assertEquals(1, prompts.get())

            // 2. Re-notifying with the exact same URIs must NOT trigger redundant Binder IPCs.
            controller.onActiveTransfersChanged(mapOf(dev1.deviceId to dev1.copy(phase = TransferPhase.TRANSFERRING)))
            assertEquals(1, grantedBatches.size)

            // 3. Concurrent Device 2 upload adds a new content:// URI -> refreshes FGS grants immediately
            //    without firing another notification permission prompt.
            val dev2 = sampleState(
                transferId = "tx-2",
                deviceId = "dev-2",
                startKind = TransferStartKind.FOLDER_UPLOAD,
                totalBytes = 0L,
                totalFiles = 0,
            )
            currentUris = listOf("content://provider/dev1/a", "content://provider/dev2/tree")
            controller.onActiveTransfersChanged(mapOf(dev1.deviceId to dev1, dev2.deviceId to dev2))
            delay(20L)

            assertEquals(2, grantedBatches.size)
            assertEquals(
                listOf("content://provider/dev1/a", "content://provider/dev2/tree"),
                grantedBatches.last(),
            )
            assertEquals(1, prompts.get())

            // 4. Subsequent update with no new URIs stays silent.
            controller.onActiveTransfersChanged(mapOf(dev1.deviceId to dev1, dev2.deviceId to dev2.copy(totalFiles = 20)))
            assertEquals(2, grantedBatches.size)

            // 5. After draining to empty and starting fresh with the same URI, grants re-trigger cleanly.
            controller.onActiveTransfersChanged(emptyMap())
            currentUris = listOf("content://provider/dev2/tree")
            controller.onActiveTransfersChanged(mapOf(dev2.deviceId to dev2))
            assertEquals(3, grantedBatches.size)
            collector.cancel()
        } finally {
            scope.cancel()
        }
    }

    private fun sampleState(
        transferId: String = "tx-1",
        deviceId: String = "dev-1",
        startKind: TransferStartKind,
        direction: TransferDirection = TransferDirection.UPLOAD,
        totalBytes: Long,
        totalFiles: Int,
    ): ActiveTransferState {
        return ActiveTransferState(
            transferId = transferId,
            deviceId = deviceId,
            deviceName = "Desktop",
            direction = direction,
            phase = TransferPhase.TRANSFERRING,
            startKind = startKind,
            totalBytes = totalBytes,
            totalFiles = totalFiles,
        )
    }
}
