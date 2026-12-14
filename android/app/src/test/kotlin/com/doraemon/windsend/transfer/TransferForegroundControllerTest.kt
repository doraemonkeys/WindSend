package com.doraemon.windsend.transfer

import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.platform.ProcessForegroundState
import com.doraemon.windsend.transfer.TransferForegroundController.Companion.IMMEDIATE_FGS_BYTES
import com.doraemon.windsend.transfer.TransferForegroundController.Companion.IMMEDIATE_FGS_FILE_COUNT
import com.doraemon.windsend.transfer.TransferForegroundController.Companion.SHORT_TRANSFER_GRACE_MS
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TransferForegroundControllerTest {
    private class Fixture(scope: CoroutineScope) : ProcessForegroundState {
        override var isAnyActivityForeground = true
        override var isMainActivityResumed = true
        val registry = ActiveTransferRegistry()
        val starts = mutableListOf<List<String>>()
        val sessionIds = mutableListOf<ForegroundSessionId>()
        var acceptRequest: (List<String>) -> Boolean = { true }
        var prompts = 0
        var duringStart: () -> Unit = {}
        val controller = TransferForegroundController(
            scope = scope,
            currentSession = registry::foregroundSession,
            foregroundState = this,
            diagnostics = DiagnosticRecorder(),
            startForegroundService = { sessionId, candidates ->
                val uris = candidates.uris.toList()
                sessionIds.add(sessionId)
                starts.add(uris)
                duringStart()
                acceptRequest(uris)
            },
        )

        init {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                controller.notificationPromptEvents.collect { prompts++ }
            }
        }

        fun start(transfer: ActiveTransferState, vararg uris: String) {
            checkNotNull(registry.claim(transfer, ReadGrantCandidates.fromSources(uris.toList())) { Job() })
            controller.onTransferLifecycleChanged()
        }

        fun finish(transfer: ActiveTransferState) {
            registry.release(transfer.deviceId, transfer.transferId)
            controller.onTransferLifecycleChanged()
        }
    }

    private val small = ActiveTransferState(
        transferId = TransferId("tx-1"),
        deviceId = "dev-1",
        deviceName = "Desktop",
        direction = TransferDirection.UPLOAD,
        phase = TransferPhase.TRANSFERRING,
        startKind = TransferStartKind.CLIPBOARD_IMAGE,
        totalBytes = 180 * 1024L,
        totalFiles = 1,
    )

    @Test
    fun shortClipboardImageCompletingBeforeGraceNeverStartsFgsOrPromptsPermission() = runTest {
        val f = Fixture(backgroundScope)
        f.start(small)
        advanceTimeBy(SHORT_TRANSFER_GRACE_MS - 1)
        f.finish(small)
        advanceTimeBy(SHORT_TRANSFER_GRACE_MS)
        assertTrue(f.starts.isEmpty())
        assertEquals(0, f.prompts)
        assertFalse(f.controller.hasStartRequest)
    }

    @Test
    fun smallForegroundFilePromotesAt800ms() = runTest {
        val f = Fixture(backgroundScope)
        f.start(small.copy(startKind = TransferStartKind.FILE_UPLOAD))

        // Keep the expected user-visible window independent of the controller's default.
        val expectedGraceMs = 800L
        advanceTimeBy(expectedGraceMs)
        assertTrue(f.starts.isEmpty())
        assertEquals(0, f.prompts)

        // advanceTimeBy excludes work scheduled exactly at the boundary.
        runCurrent()
        assertEquals(1, f.starts.size)
        assertEquals(1, f.prompts)
    }

    @Test
    fun largeDownloadAndFolderUploadPromoteImmediatelyAndEmitPromptOnlyInMainForeground() = runTest {
        val f = Fixture(backgroundScope)
        val large = small.copy(
            startKind = TransferStartKind.DOWNLOAD,
            direction = TransferDirection.DOWNLOAD,
            totalBytes = IMMEDIATE_FGS_BYTES,
        )
        f.start(large)
        assertTrue(f.controller.hasStartRequest)
        assertEquals(1, f.starts.size)
        runCurrent()
        assertEquals(1, f.prompts)
        f.finish(large)
        assertFalse(f.controller.hasStartRequest)

        f.isMainActivityResumed = false
        f.start(small.copy(transferId = TransferId("tx-2"), startKind = TransferStartKind.FOLDER_UPLOAD, totalBytes = 0))
        assertTrue(f.controller.hasStartRequest)
        assertEquals(2, f.starts.size)
        runCurrent()
        assertEquals(1, f.prompts)
    }

    @Test
    fun resolvedBatchCrossingFileThresholdPromotesOnceWithoutWaitingForGrace() = runTest {
        val f = Fixture(backgroundScope)
        f.start(small.copy(startKind = TransferStartKind.FILE_UPLOAD, phase = TransferPhase.PREPARING))
        assertTrue(f.starts.isEmpty())
        f.registry.updateState(small.deviceId, small.transferId) {
            it.copy(phase = TransferPhase.TRANSFERRING, totalFiles = IMMEDIATE_FGS_FILE_COUNT)
        }
        f.controller.onTransferLifecycleChanged()
        assertEquals(1, f.starts.size)
        advanceTimeBy(SHORT_TRANSFER_GRACE_MS)
        runCurrent()
        assertEquals(1, f.starts.size)
    }

    @Test
    fun graceTimerPromotesSlowTransferInForegroundAndSkipsWhenAppAlreadyBackgrounded() = runTest {
        val f = Fixture(backgroundScope)
        f.start(small)
        f.isAnyActivityForeground = false
        advanceTimeBy(SHORT_TRANSFER_GRACE_MS)
        runCurrent()
        assertTrue(f.starts.isEmpty())
        assertFalse(f.controller.hasStartRequest)
        f.finish(small)

        f.isAnyActivityForeground = true
        f.start(small.copy(transferId = TransferId("tx-2")))
        advanceTimeBy(SHORT_TRANSFER_GRACE_MS)
        runCurrent()
        assertEquals(1, f.starts.size)
        assertTrue(f.controller.hasStartRequest)
    }

    @Test
    fun newSessionGetsFullGraceEvenIfTheIdleNotificationIsLate() = runTest {
        val f = Fixture(backgroundScope)
        f.start(small)
        advanceTimeBy(SHORT_TRANSFER_GRACE_MS - 1)
        f.registry.release(small.deviceId, small.transferId)
        f.start(small.copy(transferId = TransferId("tx-2")))
        f.controller.onTransferLifecycleChanged()
        advanceTimeBy(SHORT_TRANSFER_GRACE_MS - 1)
        runCurrent()
        assertTrue(f.starts.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, f.starts.size)
    }

    @Test
    fun graceRechecksMembershipEvenBeforeTheFinishNotificationArrives() = runTest {
        val f = Fixture(backgroundScope)
        f.start(small)
        f.registry.release(small.deviceId, small.transferId)
        advanceTimeBy(SHORT_TRANSFER_GRACE_MS)
        runCurrent()
        assertTrue(f.starts.isEmpty())
    }

    @Test
    fun userLeavingForegroundAndBackgroundHandoffPromoteAndRefreshUriGrants() = runTest {
        val f = Fixture(backgroundScope)
        f.isMainActivityResumed = false
        f.start(small)
        assertTrue(f.starts.isEmpty())
        f.controller.onUserLeavingForeground()
        assertEquals(1, f.starts.size)
        assertTrue(f.controller.hasStartRequest)

        assertTrue(f.controller.promoteForBackgroundHandoff(small.transferId))
        assertEquals(2, f.starts.size)
        f.finish(small)
        assertFalse(f.controller.promoteForBackgroundHandoff(small.transferId))
        assertEquals(2, f.starts.size)
        assertFalse(f.controller.hasStartRequest)
    }

    @Test
    fun completionDuringHandoffDeclinesTheHandoff() = runTest {
        val f = Fixture(backgroundScope)
        f.start(small)
        f.duringStart = { f.registry.release(small.deviceId, small.transferId) }
        assertFalse(f.controller.promoteForBackgroundHandoff(small.transferId))
        assertFalse(f.controller.hasStartRequest)
    }

    @Test
    fun completionDuringStartDoesNotPromptOrCarryGrantsForward() = runTest {
        val f = Fixture(backgroundScope)
        val large = small.copy(totalBytes = IMMEDIATE_FGS_BYTES)
        f.duringStart = { f.registry.release(large.deviceId, large.transferId) }
        f.start(large, "content://provider/image")
        runCurrent()
        assertEquals(0, f.prompts)
        assertFalse(f.controller.hasStartRequest)
    }

    @Test
    fun failedGrantCanStartBareServiceButCannotFinishShareOrSuppressRetry() = runTest {
        val f = Fixture(backgroundScope)
        val uri = "content://provider/1"
        f.acceptRequest = { it.isEmpty() }
        f.start(small.copy(totalBytes = IMMEDIATE_FGS_BYTES), uri)
        assertEquals(listOf(listOf(uri), emptyList()), f.starts)
        assertTrue(f.controller.hasStartRequest)
        assertFalse(f.controller.promoteForBackgroundHandoff(small.transferId))
        assertEquals(3, f.starts.size)
        f.acceptRequest = { true }
        f.controller.onUserLeavingForeground()
        f.controller.onTransferLifecycleChanged()
        assertEquals(listOf(listOf(uri), emptyList(), listOf(uri), listOf(uri)), f.starts)
        runCurrent()
        assertEquals(1, f.prompts)
    }

    @Test
    fun handoffUsesOnlyTheClaimedTransferAndRechecksItEvenIfSessionSurvives() = runTest {
        val f = Fixture(backgroundScope)
        val other = small.copy(transferId = TransferId("other"), deviceId = "dev-2")
        f.start(small, "content://provider/1")
        f.start(other, "content://provider/2")
        f.duringStart = { f.registry.release(other.deviceId, other.transferId) }
        assertFalse(f.controller.promoteForBackgroundHandoff(other.transferId))
        assertTrue(f.controller.hasStartRequest)
        assertFalse(f.controller.promoteForBackgroundHandoff(other.transferId))
        assertEquals(listOf(listOf("content://provider/2")), f.starts)
    }

    @Test
    fun concurrentSecondDeviceUploadRefreshesUriGrantsWhileFgsAlreadyActiveWithoutReprompting() = runTest {
        val f = Fixture(backgroundScope)
        val firstUri = "content://provider/dev1/a"
        val secondUri = "content://provider/dev2/tree"
        val first = small.copy(totalBytes = IMMEDIATE_FGS_BYTES)
        val second = small.copy(transferId = TransferId("tx-2"), deviceId = "dev-2", startKind = TransferStartKind.FOLDER_UPLOAD)
        f.start(first, firstUri)
        f.controller.onTransferLifecycleChanged()
        assertEquals(listOf(listOf(firstUri)), f.starts)
        f.start(second, secondUri)
        f.finish(first)
        f.controller.onTransferLifecycleChanged()
        runCurrent()
        assertEquals(listOf(listOf(firstUri), listOf(secondUri)), f.starts)
        assertEquals(1, f.prompts)

        // The next session must reacquire its grants even if the idle callback is late.
        f.registry.release(second.deviceId, second.transferId)
        f.start(second.copy(transferId = TransferId("tx-3")), secondUri)
        assertEquals(3, f.starts.size)
        assertEquals(listOf(secondUri), f.starts.last())
        assertEquals(f.sessionIds[0], f.sessionIds[1])
        assertTrue(f.sessionIds[1] != f.sessionIds[2])
    }
}
