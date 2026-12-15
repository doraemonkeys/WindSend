package com.doraemon.windsend.ui.home

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardPullGestureTest {
    private var haptics = 0
    private var swaps = 0
    private val gesture = ClipboardPullGesture(
        triggerPx = 96f,
        onArmed = { haptics++ },
        onSwap = { swaps++ },
    )
    private val input = NestedScrollSource.UserInput
    private val velocity = Velocity(40f, 1600f)

    private fun pull(delta: Float) = gesture.onPostScroll(Offset.Zero, Offset(0f, delta), input)
    private fun push(delta: Float) = gesture.onPreScroll(Offset(0f, -delta), input)

    @Test
    fun onlyUnconsumedTouchTravelAtTheTopCounts() = runTest {
        assertEquals(Offset.Zero, pull(120f))
        gesture.down()
        assertEquals(Offset.Zero, gesture.onPostScroll(Offset.Zero, Offset(0f, 120f), NestedScrollSource.SideEffect))
        assertEquals(Offset.Zero, gesture.onPreScroll(Offset(0f, 120f), input))
        assertEquals(Offset(0f, 48f), gesture.onPostScroll(Offset(0f, 144f), Offset(12f, 48f), input))
        assertEquals(0.5f, gesture.progress)
        gesture.up()
        assertEquals(Velocity(0f, velocity.y), gesture.onPreFling(velocity))
        assertEquals(0.5f, gesture.progress)
        checkNotNull(gesture.rebound).travelPx = 24f
        assertEquals(0.25f, gesture.progress)
        assertEquals(0, swaps)
        assertEquals(0, haptics)
    }

    @Test
    fun travelStartsNearlyOneToOneAndResistanceBuildsWithoutAThresholdJump() {
        gesture.down()
        pull(1f)
        assertEquals(1f, gesture.offsetPx, 0.01f)
        pull(94f)
        val before = gesture.offsetPx
        pull(1f)
        assertEquals(64f, gesture.offsetPx, 0.01f)
        assertTrue(gesture.offsetPx - before in 0f..1f)
        pull(1000f)
        assertEquals(96f, gesture.offsetPx, 0.01f)
        assertEquals(Offset(0f, -192f), push(220f))
        assertEquals(0f, gesture.offsetPx)
    }

    @Test
    fun thresholdJitterDoesNotRepeatHapticsOrLoseTheRelease() = runTest {
        gesture.down()
        pull(96f)
        push(5f)
        assertTrue(gesture.armed)
        assertEquals(1f, gesture.progress)
        pull(6f)
        push(9f)
        assertEquals(1, haptics)
        assertEquals(0, swaps)
        gesture.up()
        gesture.onPreFling(Velocity.Zero)
        assertEquals(Velocity.Zero, gesture.onPreFling(velocity))
        assertEquals(1, swaps)
        assertTrue(gesture.rebound!!.submitted)
    }

    @Test
    fun reversingPastTheHysteresisDisarmsBeforeRelease() = runTest {
        gesture.down()
        pull(100f)
        push(20f)
        assertFalse(gesture.armed)
        gesture.up()
        gesture.onPreFling(Velocity.Zero)
        assertEquals(0, swaps)
    }

    @Test
    fun closingTheGapReturnsExcessScrollAndUpwardFlingToTheList() = runTest {
        gesture.down()
        pull(48f)
        assertEquals(Offset(0f, -48f), push(88f))
        gesture.up()
        assertEquals(Velocity.Zero, gesture.onPreFling(Velocity(0f, -800f)))
        assertEquals(0, swaps)
    }

    @Test
    fun cancellationOrFlingWithoutFingerUpCannotCommitEvenAnArmedPull() = runTest {
        gesture.down()
        pull(110f)
        gesture.cancel()
        gesture.up()
        gesture.onPreFling(Velocity.Zero)

        gesture.down()
        pull(110f)
        gesture.onPreFling(Velocity.Zero)
        assertEquals(0, swaps)
        assertFalse(gesture.armed)
        assertFalse(gesture.rebound!!.submitted)
    }

    @Test
    fun reGrabPreservesPositionButCannotInheritAuthorizationOrLateAnimationFrames() = runTest {
        gesture.down()
        pull(144f)
        gesture.cancel()
        val spring = checkNotNull(gesture.rebound)
        spring.travelPx = 90f
        val before = gesture.offsetPx

        gesture.down()
        pull(8f)
        val caught = gesture.offsetPx
        assertTrue(caught > before && caught <= before + 8f)
        spring.travelPx = 0f
        assertEquals(caught, gesture.offsetPx)
        assertFalse(gesture.armed)
        gesture.up()
        gesture.onPreFling(velocity)
        assertEquals(0, swaps)
    }

    @Test
    fun consecutiveShortPullsNeverCombineIntoASwap() = runTest {
        repeat(2) {
            gesture.down()
            pull(64f)
            gesture.up()
            gesture.onPreFling(velocity)
        }
        assertEquals(0, swaps)
        assertEquals(0, haptics)
    }
}
