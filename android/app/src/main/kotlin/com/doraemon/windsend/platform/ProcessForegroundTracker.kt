package com.doraemon.windsend.platform

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.view.inspector.WindowInspector
import androidx.annotation.MainThread
import com.doraemon.windsend.MainActivity
import java.util.concurrent.atomic.AtomicInteger

internal enum class WindowFocus { FOCUSED, UNFOCUSED, BACKGROUND }

interface ProcessForegroundState {
    val isAnyActivityForeground: Boolean
    val isMainActivityResumed: Boolean
}

/**
 * Zero-IPC in-memory lifecycle tracker differentiating foreground UI sessions from background
 * transitions.
 *
 * Used by:
 * - [com.doraemon.windsend.transfer.TransferForegroundController] to avoid Android 12+
 *   `ForegroundServiceStartNotAllowedException` when a deferred short-transfer timer fires after
 *   the app has already left the foreground.
 * - Background completion notifications so `MainActivity` foreground sessions rely solely on
 *   `ActionFeedbackBar` without redundant status-bar notification noise.
 */
class ProcessForegroundTracker : Application.ActivityLifecycleCallbacks, ProcessForegroundState {
    private val startedActivities = AtomicInteger(0)
    // Only lifecycle callbacks mutate the snapshot. Notification routing also reads it off main.
    @Volatile private var resumedActivities: Set<Activity> = emptySet()

    override val isAnyActivityForeground: Boolean
        get() = startedActivities.get() > 0

    override val isMainActivityResumed: Boolean
        get() = resumedActivities.any { it is MainActivity }

    @MainThread
    internal fun windowFocus(): WindowFocus {
        if (!isAnyActivityForeground) return WindowFocus.BACKGROUND
        if (resumedActivities.any { it.hasWindowFocus() }) return WindowFocus.FOCUSED
        // A dialog can hold input focus instead of its activity. A resumed split-screen
        // activity by itself does not prove that any of our windows has focus.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            WindowInspector.getGlobalWindowViews().any { it.hasWindowFocus() }
        ) return WindowFocus.FOCUSED
        return WindowFocus.UNFOCUSED
    }

    override fun onActivityStarted(activity: Activity) {
        startedActivities.incrementAndGet()
    }

    override fun onActivityStopped(activity: Activity) {
        startedActivities.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
    }

    override fun onActivityResumed(activity: Activity) {
        resumedActivities += activity
    }

    override fun onActivityPaused(activity: Activity) {
        resumedActivities -= activity
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
