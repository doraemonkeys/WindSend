package com.doraemon.windsend.transfer

import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationCancelTargetTest {
    private val registry = ActiveTransferRegistry()
    private val a = transfer("first", "desktop")
    private val b = transfer("second", "laptop")
    private val c = transfer("third", "tablet")

    @Test
    fun singleTransferTapCannotCancelAnotherDeviceThatJoinedBeforeDelivery() {
        val first = start(a)
        val action = displayedAction()
        val second = start(b)

        assertEquals(1, deliver(action))
        assertTrue(first.isCancelled)
        assertTrue(second.isActive)
        assertEquals(0, deliver(action))
    }

    @Test
    fun delayedTapAfterHandoffIsInertButTheSuccessorHasItsOwnWorkingButton() {
        val first = start(a)
        val original = displayedAction()
        val second = start(b)
        first.complete()
        val successor = displayedAction()

        assertNotEquals(original, successor)
        assertEquals(0, deliver(original))
        assertTrue(second.isActive)
        assertEquals(1, deliver(successor))
        assertTrue(second.isCancelled)
    }

    @Test
    fun batchCancelsEveryDisplayedJobEvenWhenEachCancellationSynchronouslyReleasesItsClaim() {
        val first = start(a)
        val second = start(b)
        val action = displayedAction()
        val third = start(c)

        assertEquals(2, deliver(action))
        assertTrue(first.isCancelled && second.isCancelled)
        assertTrue(third.isActive)
    }

    @Test
    fun replacementOnSameDeviceDoesNotInheritTheOldBatchAction() {
        val first = start(a)
        val second = start(b)
        val original = displayedAction()
        second.complete()
        val replacement = start(b.copy(transferId = TransferId("replacement")))

        assertNotEquals(original, displayedAction())
        assertEquals(1, deliver(original))
        assertTrue(first.isCancelled)
        assertTrue(replacement.isActive)
    }

    @Test
    fun delayedTapCannotCrossAnIdleGapOnTheSameDevice() {
        val first = start(a)
        val action = displayedAction()
        first.complete()
        val next = start(a.copy(transferId = TransferId("next")))

        assertEquals(0, deliver(action))
        assertTrue(next.isActive)
    }

    @Test
    fun identityDependsOnMembershipOnly() {
        val target = checkNotNull(NotificationCancelTarget.snapshot(listOf(a, b)))
        val refreshed = checkNotNull(NotificationCancelTarget.snapshot(listOf(b, a.copy(transferredBytes = 42))))
        assertEquals(target.pathSegments, refreshed.pathSegments)
        assertNotEquals(target.pathSegments, NotificationCancelTarget.snapshot(listOf(a))?.pathSegments)
        val decoded = NotificationCancelTarget.fromPathSegments(target.pathSegments)
        assertEquals(setOf(a.transferId, b.transferId), decoded?.transferIds)
    }

    @Test
    fun emptyPromotionOrMissingIdsCannotProduceAnAction() {
        assertNull(NotificationCancelTarget.snapshot(emptyList()))
        assertNull(NotificationCancelTarget.fromPathSegments(emptyList()))
        assertNull(NotificationCancelTarget.fromPathSegments(listOf("first", "")))
    }

    private fun displayedAction() =
        checkNotNull(NotificationCancelTarget.snapshot(registry.activeTransfers.value.values)).pathSegments

    private fun deliver(action: List<String>): Int {
        val target = checkNotNull(NotificationCancelTarget.fromPathSegments(action))
        return registry.cancelTransfers(target.transferIds)
    }

    private fun start(transfer: ActiveTransferState): CompletableJob {
        val job = Job()
        checkNotNull(registry.claim(transfer, ReadGrantCandidates.None) { job })
        job.invokeOnCompletion { registry.release(transfer.deviceId, transfer.transferId) }
        return job
    }

    private fun transfer(id: String, device: String) = ActiveTransferState(
        transferId = TransferId(id),
        deviceId = device,
        deviceName = device,
        direction = TransferDirection.UPLOAD,
        phase = TransferPhase.TRANSFERRING,
    )
}
