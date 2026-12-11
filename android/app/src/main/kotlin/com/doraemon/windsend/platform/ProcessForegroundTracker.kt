package com.doraemon.windsend.platform

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.doraemon.windsend.MainActivity
import java.util.concurrent.atomic.AtomicInteger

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
    private val resumedMainActivities = AtomicInteger(0)

    override val isAnyActivityForeground: Boolean
        get() = startedActivities.get() > 0

    override val isMainActivityResumed: Boolean
        get() = resumedMainActivities.get() > 0

    override fun onActivityStarted(activity: Activity) {
        startedActivities.incrementAndGet()
    }

    override fun onActivityStopped(activity: Activity) {
        startedActivities.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
    }

    override fun onActivityResumed(activity: Activity) {
        if (activity is MainActivity) {
            resumedMainActivities.incrementAndGet()
        }
    }

    override fun onActivityPaused(activity: Activity) {
        if (activity is MainActivity) {
            resumedMainActivities.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
