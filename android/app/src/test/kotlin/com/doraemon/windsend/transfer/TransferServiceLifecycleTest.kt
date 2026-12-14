package com.doraemon.windsend.transfer

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TransferServiceLifecycleTest {
    private val first = ActiveTransferState(
        transferId = "first",
        deviceId = "a",
        deviceName = "Desktop A",
        direction = TransferDirection.UPLOAD,
        phase = TransferPhase.TRANSFERRING,
    )
    private val second = first.copy(transferId = "second", deviceId = "b")
    private val replacement = first.copy(transferId = "replacement")

    private class Fixture(scope: CoroutineScope) {
        val registry = ActiveTransferRegistry()
        val events = mutableListOf<String>()
        var promoted = true
        var now = 0L
        var duringPublish: () -> Unit = {}
        val service = TransferServiceLifecycle(
            scope = scope,
            registry = registry,
            elapsedMs = { now },
            promote = { session, active ->
                events.add("start $session ${active.size}")
                promoted
            },
            publish = { session, active ->
                duringPublish()
                events.add("publish $session ${active.size}")
            },
            stop = { session, startId -> events.add("stop $session $startId") },
        )

        fun claim(transfer: ActiveTransferState): Job =
            checkNotNull(registry.claim(transfer, emptyList()) { Job() })

        fun finish(transfer: ActiveTransferState) = registry.release(transfer.deviceId, transfer.transferId)

        fun progress(transfer: ActiveTransferState) {
            registry.updateState(transfer.deviceId, transfer.transferId) {
                it.copy(transferredBytes = it.transferredBytes + 1)
            }
        }
    }

    @Test
    fun finishWhilePublishingRemovesNotificationAfterLastPostAndIgnoresFutureTransfers() = runTest {
        val f = Fixture(backgroundScope)
        f.claim(first)
        f.service.start(first.transferId, 1)
        runCurrent()
        f.duringPublish = { f.finish(first) }
        f.now = 400
        f.progress(first)
        runCurrent()
        f.claim(replacement)
        f.now += 400
        f.progress(replacement)
        runCurrent()
        assertEquals(listOf("start first 1", "publish first 1", "stop first 1"), f.events)
    }

    @Test
    fun ordinaryProgressStaysThrottledAndDoesNotDuplicateTheInitialPost() = runTest {
        val f = Fixture(backgroundScope)
        f.claim(first)
        f.service.start(first.transferId, 1)
        runCurrent()
        f.now = 349
        f.progress(first)
        runCurrent()
        assertEquals(listOf("start first 1"), f.events)
        f.now = 350
        f.progress(first)
        runCurrent()
        f.finish(first)
        runCurrent()
        assertEquals(listOf("start first 1", "publish first 1", "stop first 1"), f.events)
    }

    @Test
    fun conflatedIdleGapDoesNotPublishReplacementOrStopItsService() = runTest {
        val f = Fixture(backgroundScope)
        f.claim(first)
        f.service.start(first.transferId, 1)
        runCurrent()
        f.now = 400
        f.progress(first)
        f.finish(first)
        f.claim(replacement)
        runCurrent()
        assertEquals(listOf("start first 1", "stop first 1"), f.events)
        f.service.start(replacement.transferId, 2)
        runCurrent()
        f.finish(replacement)
        runCurrent()
        assertEquals(listOf("start replacement 1", "stop replacement 2"), f.events.takeLast(2))
    }

    @Test
    fun queuedProgressCannotOutliveNewStartAndOnlyLatestGrantRefreshStops() = runTest {
        val f = Fixture(backgroundScope)
        f.claim(first)
        f.service.start(first.transferId, 1)
        runCurrent()
        f.now = 400
        f.progress(first)
        f.finish(first)
        f.claim(replacement)
        f.service.start(replacement.transferId, 2)
        f.service.start(replacement.transferId, 3)
        runCurrent()
        f.finish(replacement)
        runCurrent()
        assertEquals(
            listOf("start first 1", "start replacement 1", "start replacement 1", "stop replacement 3"),
            f.events,
        )
    }

    @Test
    fun cancelCapturesOnlyTheDisplayedSessionAndAllowsAllItsJobsToDrain() = runTest {
        val f = Fixture(backgroundScope)
        val a = f.claim(first)
        val b = f.claim(second)
        f.service.start(first.transferId, 1)
        runCurrent()
        a.invokeOnCompletion { f.finish(first) }
        b.invokeOnCompletion { f.finish(second) }
        assertTrue(f.registry.cancelSession(first.transferId))
        assertTrue(a.isCancelled && b.isCancelled)
        val next = f.claim(replacement)
        assertFalse(f.registry.cancelSession(first.transferId))
        assertTrue(next.isActive)
        runCurrent()
        assertEquals(listOf("start first 2", "stop first 1"), f.events)
    }

    @Test
    fun remainingJobKeepsSessionAndCanBeCancelledAfterOriginalJobFinishes() = runTest {
        val f = Fixture(backgroundScope)
        f.claim(first)
        val b = f.claim(second)
        f.service.start(first.transferId, 4)
        runCurrent()
        f.finish(first)
        runCurrent()
        assertEquals(listOf("start first 2", "publish first 1"), f.events)
        assertTrue(f.registry.cancelSession(first.transferId))
        assertTrue(b.isCancelled)
        f.finish(second)
        runCurrent()
        assertEquals("stop first 4", f.events.last())
    }

    @Test
    fun timeoutStopsImmediatelyWithoutPublishingDuringCancellationOrCancellingAnotherStart() = runTest {
        val f = Fixture(backgroundScope)
        val a = f.claim(first)
        f.service.start(first.transferId, 2)
        runCurrent()
        assertNull(f.service.timeout(1))
        assertTrue(a.isActive)
        f.now = 400
        f.progress(first)
        assertEquals(first.transferId, f.service.timeout(2))
        assertTrue(a.isCancelled)
        f.finish(first)
        runCurrent()
        assertEquals(listOf("start first 1", "stop first 2"), f.events)
    }

    @Test
    fun delayedStartAndRejectedPromotionCannotLeaveAnObserver() = runTest {
        val f = Fixture(backgroundScope)
        f.claim(replacement)
        f.service.start(first.transferId, 1)
        f.promoted = false
        f.service.start(replacement.transferId, 2)
        f.now = 400
        f.progress(replacement)
        runCurrent()
        assertEquals(
            listOf("start first 0", "stop first 1", "start replacement 1", "stop replacement 2"),
            f.events,
        )
    }
}
