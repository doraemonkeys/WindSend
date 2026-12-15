package com.doraemon.windsend.ui.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Velocity

/**
 * Let the list own touch slop, clicks and scrolling. Only the unconsumed drag at its top
 * belongs to the clipboard. A fling alone must never authorize a clipboard write.
 */
internal class ClipboardPullGesture(
    private val triggerPx: Float,
    private val onArmed: () -> Unit,
    private val onSwap: () -> Unit,
) : NestedScrollConnection {
    private enum class Touch { Idle, Down, Released }

    // Only the spring writes this object. Once a drag takes over, late animation frames
    // can no longer move the list under the finger.
    class Rebound(startPx: Float, val submitted: Boolean, startProgress: Float) {
        var travelPx by mutableFloatStateOf(startPx)
        private val progressPerPx = if (startPx > 0f) startProgress / startPx else 0f
        val progress: Float get() = (travelPx * progressPerPx).coerceIn(0f, 1f)
    }

    var rebound by mutableStateOf<Rebound?>(Rebound(0f, false, 0f))
        private set
    private var touch = Touch.Idle
    private var travelPx by mutableFloatStateOf(0f)
    private var freshPullPx by mutableFloatStateOf(0f)
    var armed by mutableStateOf(false)
        private set

    val progress: Float
        get() = rebound?.progress ?: if (armed) 1f else freshPullPx / triggerPx

    // Unit slope at first contact, then continuous resistance through the threshold.
    val offsetPx: Float
        get() {
            val travel = rebound?.travelPx ?: travelPx
            return travel / (1f + travel / (MAX_TRAVEL * triggerPx))
        }

    fun down() {
        cancel()
        touch = Touch.Down
    }

    fun up() {
        if (touch == Touch.Down) touch = Touch.Released
    }

    fun cancel() {
        finish(submit = false)
    }

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (source != NestedScrollSource.UserInput || available.y >= 0f) return Offset.Zero
        if (touch != Touch.Down || rebound != null || travelPx == 0f) return Offset.Zero
        val consumed = available.y.coerceAtLeast(-travelPx)
        drag(consumed)
        return Offset(0f, consumed)
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (touch != Touch.Down || source != NestedScrollSource.UserInput || available.y <= 0f) return Offset.Zero
        drag(available.y)
        return Offset(0f, available.y)
    }

    private fun drag(delta: Float) {
        // Carry the visible position across a re-grab, but never credit it toward a new swap.
        // Bound stored travel so even a very deep pull is easy to undo.
        travelPx = ((rebound?.travelPx ?: travelPx) + delta).coerceIn(0f, triggerPx * MAX_TRAVEL)
        rebound = null
        freshPullPx = (freshPullPx + delta).coerceIn(0f, travelPx)
        // A small reversal while lifting the finger shouldn't undo the tactile cue.
        if (!armed && freshPullPx >= triggerPx) {
            armed = true
            onArmed()
        } else if (freshPullPx < triggerPx * DISARM_FRACTION) {
            armed = false
        }
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        val pulled = rebound == null && travelPx > 0f
        // Compose also dispatches a zero-velocity fling for cancelled drags.
        finish(submit = touch == Touch.Released && armed)
        return if (pulled) Velocity(0f, available.y) else Velocity.Zero
    }

    private fun finish(submit: Boolean) {
        touch = Touch.Idle
        if (rebound != null) return
        rebound = Rebound(travelPx, submit, progress)
        freshPullPx = 0f
        armed = false
        if (submit) onSwap()
    }

    private companion object {
        const val MAX_TRAVEL = 2f
        const val DISARM_FRACTION = 0.875f
    }
}
