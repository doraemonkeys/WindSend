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
        transferId = TransferId("first"),
        deviceId = "a",
        deviceName = "Desktop A",
        direction = TransferDirection.UPLOAD,
        phase = TransferPhase.TRANSFERRING,
    )
    private val second = first.copy(transferId = TransferId("second"), deviceId = "b", deviceName = "Desktop B")
    private val replacement = first.copy(transferId = TransferId("replacement"))

    private val firstSession = ForegroundSessionId("first")
    private val replacementSession = ForegroundSessionId("replacement")

    private class Fixture(scope: CoroutineScope) {
        val registry = ActiveTransferRegistry()
        val events = mutableListOf<String>()
        val published = mutableListOf<List<ActiveTransferState>>()
        var promoted = true
        var now = 0L
        var duringPublish: () -> Unit = {}
        val service = TransferServiceLifecycle(
            scope = scope,
            registry = registry,
            elapsedMs = { now },
            promote = { session, active ->
                events.add("start ${session.value} ${active.size}")
                promoted
            },
            publish = { session, active ->
                published.add(active.toList())
                duringPublish()
                events.add("publish ${session.value} ${active.size}")
            },
            stop = { session, startId -> events.add("stop ${session.value} $startId") },
        )

        fun claim(transfer: ActiveTransferState): Job =
            checkNotNull(registry.claim(transfer, ReadGrantCandidates.None) { Job() })

        fun finish(transfer: ActiveTransferState) = registry.release(transfer.deviceId, transfer.transferId)

        fun progress(transfer: ActiveTransferState) {
            registry.updateState(transfer.deviceId, transfer.transferId) {
                it.copy(transferredBytes = it.transferredBytes + 1)
            }
        }
    }

    @Test
    fun pendingClipboardRequestProtectsLateFileWithoutClaimingTheDeviceSlot() = runTest {
        val f = Fixture(backgroundScope)
        val job = Job()
        var released = 0
        val request = f.registry.registerRequest(first.copy(phase = TransferPhase.PREPARING), job) { released++ }
        assertTrue(request.protect { true })
        assertTrue(f.registry.activeTransfers.value.isEmpty())
        f.service.start(firstSession, 1)
        runCurrent()
        f.claim(replacement)
        job.complete()
        runCurrent()
        assertEquals(1, released)
        assertEquals(firstSession, f.registry.foregroundSession()?.sessionId)
        assertEquals(listOf(listOf(replacement)), f.published)
        f.finish(replacement)
        runCurrent()
        assertEquals("stop first 1", f.events.last())
    }

    @Test
    fun cancellingAPreparationDoesNotCancelAnExistingFileOnThatDevice() = runTest {
        val f = Fixture(backgroundScope)
        val file = f.claim(first)
        val pending = Job()
        f.registry.registerRequest(replacement, pending) {}.protect { true }
        assertEquals(1, f.registry.cancelTransfers(setOf(replacement.transferId)))
        assertTrue(pending.isCancelled)
        assertTrue(file.isActive)
        assertEquals(listOf(first), f.registry.transfersFor(firstSession).toList())
    }

    @Test
    fun finishWhilePublishingRemovesNotificationAfterLastPostAndIgnoresFutureTransfers() = runTest {
        val f = Fixture(backgroundScope)
        f.claim(first)
        f.service.start(firstSession, 1)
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
        f.service.start(firstSession, 1)
        runCurrent()
        f.now = 349
        f.registry.updateState(first.deviceId, first.transferId) {
            it.copy(transferredBytes = 42, totalBytes = 100, bytesPerSecond = 10, currentFileName = "next.jpg")
        }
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
    fun conflatedHandoffPublishesTheRemainingTransferWithoutWaitingForProgress() = runTest {
        val f = Fixture(backgroundScope)
        f.claim(first)
        f.service.start(firstSession, 1)
        runCurrent()

        // The main queue can miss the overlap entirely, leaving just one transfer in each snapshot.
        f.now = 349
        f.claim(second)
        f.finish(first)
        runCurrent()
        assertEquals(listOf(listOf(second)), f.published)

        f.now = 350
        f.progress(second)
        runCurrent()
        assertEquals(1, f.published.size)
        f.now = 699
        f.progress(second)
        runCurrent()
        assertEquals(2, f.published.size)
        f.finish(second)
        runCurrent()
        assertEquals("stop first 1", f.events.last())
    }

    @Test
    fun replacementOnSameDeviceRefreshesEvenWhenPrimaryAndCountStayTheSame() = runTest {
        val f = Fixture(backgroundScope)
        val next = second.copy(transferId = TransferId("next"))
        f.claim(first)
        f.claim(second)
        f.service.start(firstSession, 1)
        runCurrent()

        f.finish(second)
        f.claim(next)
        runCurrent()
        assertEquals(listOf(listOf(first, next)), f.published)
    }

    @Test
    fun deviceNameAndTransferPhasePublishAsSoonAsTheyBecomeKnown() = runTest {
        val f = Fixture(backgroundScope)
        val preparing = first.copy(phase = TransferPhase.PREPARING)
        f.claim(preparing.copy(deviceName = null))
        f.service.start(firstSession, 1)
        runCurrent()

        f.registry.updateState(first.deviceId, first.transferId) { preparing }
        runCurrent()
        f.registry.updateState(first.deviceId, first.transferId) { first }
        runCurrent()
        assertEquals(listOf(preparing, first), f.published.map { it.single() })
    }

    @Test
    fun conflatedIdleGapDoesNotPublishReplacementOrStopItsService() = runTest {
        val f = Fixture(backgroundScope)
        f.claim(first)
        f.service.start(firstSession, 1)
        runCurrent()
        f.now = 400
        f.progress(first)
        f.finish(first)
        f.claim(replacement)
        runCurrent()
        assertEquals(listOf("start first 1", "stop first 1"), f.events)
        f.service.start(replacementSession, 2)
        runCurrent()
        f.finish(replacement)
        runCurrent()
        assertEquals(listOf("start replacement 1", "stop replacement 2"), f.events.takeLast(2))
    }

    @Test
    fun queuedProgressCannotOutliveNewStartAndOnlyLatestGrantRefreshStops() = runTest {
        val f = Fixture(backgroundScope)
        f.claim(first)
        f.service.start(firstSession, 1)
        runCurrent()
        f.now = 400
        f.progress(first)
        f.finish(first)
        f.claim(replacement)
        f.service.start(replacementSession, 2)
        f.service.start(replacementSession, 3)
        runCurrent()
        f.finish(replacement)
        runCurrent()
        assertEquals(
            listOf("start first 1", "start replacement 1", "start replacement 1", "stop replacement 3"),
            f.events,
        )
    }

    @Test
    fun timeoutCancelsTheEntireSessionIncludingTransfersThatJoinedAfterPromotion() = runTest {
        val f = Fixture(backgroundScope)
        val a = f.claim(first)
        f.service.start(firstSession, 1)
        runCurrent()
        val b = f.claim(second)
        a.invokeOnCompletion { f.finish(first) }
        b.invokeOnCompletion { f.finish(second) }
        assertEquals(firstSession, f.service.timeout(1))
        assertTrue(a.isCancelled && b.isCancelled)
        runCurrent()
        assertEquals(listOf("start first 1", "stop first 1"), f.events)
    }

    @Test
    fun timeoutDuringConflatedIdleGapCannotCancelTheNextSession() = runTest {
        val f = Fixture(backgroundScope)
        f.claim(first)
        f.service.start(firstSession, 1)
        runCurrent()
        f.finish(first)
        val next = f.claim(replacement)
        assertEquals(firstSession, f.service.timeout(1))
        assertTrue(next.isActive)
    }

    @Test
    fun remainingJobGetsItsOwnCancelActionAndDrainsTheOriginalSession() = runTest {
        val f = Fixture(backgroundScope)
        f.claim(first)
        val b = f.claim(second)
        f.service.start(firstSession, 4)
        runCurrent()
        f.finish(first)
        runCurrent()
        assertEquals(listOf("start first 2", "publish first 1"), f.events)
        val remaining = checkNotNull(NotificationCancelTarget.snapshot(f.published.single()))
        b.invokeOnCompletion { f.finish(second) }
        assertEquals(1, f.registry.cancelTransfers(remaining.transferIds))
        assertTrue(b.isCancelled)
        runCurrent()
        assertEquals("stop first 4", f.events.last())
    }

    @Test
    fun timeoutStopsImmediatelyWithoutPublishingDuringCancellationOrCancellingAnotherStart() = runTest {
        val f = Fixture(backgroundScope)
        val a = f.claim(first)
        f.service.start(firstSession, 2)
        runCurrent()
        assertNull(f.service.timeout(1))
        assertTrue(a.isActive)
        f.now = 400
        f.progress(first)
        assertEquals(firstSession, f.service.timeout(2))
        assertTrue(a.isCancelled)
        f.finish(first)
        runCurrent()
        assertEquals(listOf("start first 1", "stop first 2"), f.events)
    }

    @Test
    fun delayedStartAndRejectedPromotionCannotLeaveAnObserver() = runTest {
        val f = Fixture(backgroundScope)
        f.claim(replacement)
        f.service.start(firstSession, 1)
        f.promoted = false
        f.service.start(replacementSession, 2)
        f.now = 400
        f.progress(replacement)
        runCurrent()
        assertEquals(
            listOf("start first 0", "stop first 1", "start replacement 1", "stop replacement 2"),
            f.events,
        )
    }
}
