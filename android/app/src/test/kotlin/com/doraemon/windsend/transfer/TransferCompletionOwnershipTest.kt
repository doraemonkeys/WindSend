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
        handled.releaseToApplication()
        yield()
        assertEquals(1, events.size)

        val detached = start(CompletionDestination.CALLER)
        repeat(2) { detached.releaseToApplication() }
        yield()
        assertEquals(listOf(app.transferId, detached.transferId), events.map { it.transferId })
    }

    @Test
    fun repeatedRejectedHandoffsLeaveNoPhantomServiceMembers() = runTest {
        val coordinator = createCoordinator(
            scope = this, connector = SessionConnector { error("unexpected connection") }, registry = registry,
        )
        val job = Job()
        val device = sampleProfile("id", "Home")
        fun handoff(accepted: Boolean) = coordinator.protectClipboardRequest(
            device, TransferDirection.DOWNLOAD, job, "op",
        ) { id ->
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
}
