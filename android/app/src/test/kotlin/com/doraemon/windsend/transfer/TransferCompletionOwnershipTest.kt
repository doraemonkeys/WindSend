package com.doraemon.windsend.transfer

import com.doraemon.windsend.protocol.transfer.SessionConnector
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferCompletionOwnershipTest {
    private val events = mutableListOf<TransferCompletionEvent>()
    private val registry = ActiveTransferRegistry()

    @Test
    fun rejectedTransferRoutesToExactlyOneDestinationEvenAfterLateHandoff() = runTest {
        val coordinator = createCoordinator(
            scope = this, connector = SessionConnector { error("unexpected connection") },
            registry = registry, onCompletionEvent = { events += it },
        )
        fun start(destination: CompletionDestination) = coordinator.startDownload(
            "missing", singleDownloadPlan("document", 1L), completion = destination,
        )

        val app = start(CompletionDestination.APPLICATION)
        app.releaseToApplication()
        assertEquals(listOf(app.transferId), events.map { it.transferId })

        val handled = start(CompletionDestination.CALLER)
        assertTrue(handled.awaitOutcome() is TransferOutcome.Failed)
        assertTrue(handled.claimCompletion())
        assertFalse(handled.claimCompletion())
        handled.releaseToApplication()
        yield()
        assertEquals(1, events.size)

        val detached = start(CompletionDestination.CALLER)
        assertTrue(detached.awaitOutcome() is TransferOutcome.Failed)
        repeat(2) { detached.releaseToApplication() }
        assertFalse(detached.claimCompletion())
        yield()
        assertEquals(listOf(app.transferId, detached.transferId), events.map { it.transferId })
    }

    @Test
    fun repeatedRejectedHandoffsLeaveNoPhantomServiceMembers() = runTest {
        val job = Job()
        val request = registry.registerRequest(pending("id", "request"), job) {}
        fun handoff(accepted: Boolean) = request.protect { id ->
            assertEquals(id, registry.foregroundSession()?.transfers?.single()?.transferId)
            accepted
        }

        repeat(2) {
            assertFalse(handoff(false))
            assertNull(registry.foregroundSession())
        }
        assertTrue(job.isActive)
        assertTrue(handoff(true))
        job.complete()
        assertNull(registry.foregroundSession())
    }

    private fun pending(device: String, id: String) = ActiveTransferState(
        TransferId(id), device, device, TransferDirection.DOWNLOAD, TransferPhase.PREPARING,
        TransferStartKind.CLIPBOARD_REQUEST,
    )

    @Test
    fun cancellingTheDisplayedFileNeverCancelsAParallelRequestOrItsReplacement() {
        val request = Job()
        registry.registerRequest(pending("a", "clipboard"), request) {}.protect { true }
        val file = pending("a", "file").copy(startKind = TransferStartKind.DOWNLOAD)
        val first = checkNotNull(registry.claim(file, ReadGrantCandidates.None) { Job() })
        registry.cancelTransfer(file.transferId)
        assertTrue(first.isCancelled)
        assertTrue(request.isActive)
        registry.release(file.deviceId, file.transferId)

        val replacement = file.copy(transferId = TransferId("second"))
        val next = checkNotNull(registry.claim(replacement, ReadGrantCandidates.None) { Job() })
        registry.cancelTransfer(file.transferId)
        assertTrue(next.isActive)
        registry.cancelDevice("a")
        assertTrue(next.isCancelled && request.isCancelled)
    }

    @Test
    fun serviceTimeoutDoesNotCancelAnUnprotectedRequestOnTheSameDevice() {
        val visible = Job()
        val background = Job()
        registry.registerRequest(pending("a", "visible"), visible) {}
        registry.registerRequest(pending("a", "background"), background) {}.protect { true }
        registry.cancelSessionOnTimeout(checkNotNull(registry.foregroundSession()).sessionId)
        assertTrue(background.isCancelled)
        assertTrue(visible.isActive)
        assertNull(registry.foregroundSession())
        visible.complete()
    }

    @Test
    fun removingDeviceCancelsItsRequestsAndFileOnlyRegardlessOfServiceMembership() {
        val visible = Job()
        val background = Job()
        val refused = Job()
        val other = Job()
        val file = Job()
        registry.registerRequest(pending("a", "visible"), visible) {}
        registry.registerRequest(pending("a", "refused"), refused) {}.protect { false }
        registry.registerRequest(pending("a", "background"), background) {}.protect { true }
        registry.registerRequest(pending("b", "other"), other) {}
        val state = pending("a", "file").copy(startKind = TransferStartKind.DOWNLOAD)
        assertEquals(file, registry.claim(state, ReadGrantCandidates.None) { file })
        registry.cancelDevice("a")
        assertTrue(listOf(visible, background, refused, file).all { it.isCancelled })
        assertTrue(other.isActive)
        other.complete()
    }
}
