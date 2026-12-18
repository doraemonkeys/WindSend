package com.doraemon.windsend.runtime

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class StartupMetrics(
    val firstFrameMillis: Long? = null,
    val homeReadyMillis: Long? = null,
)

internal enum class EntryPoint {
    HOME, HISTORY, DIAGNOSTICS, SHARE, SHORTCUT, QUICK_SETTINGS, TILE_PREFERENCES;

    val isMain: Boolean get() = this == HOME || this == HISTORY || this == DIAGNOSTICS
}
internal enum class HomeCards { LOADING, AVAILABLE, NOT_APPLICABLE }

/** Main-thread only. Each Activity owns its clock even when another screen started this process. */
internal class ActivityLaunchTracker(
    private val diagnostics: DiagnosticRecorder,
    private val processStartMs: Long,
    private val nowMs: () -> Long,
) {
    private var firstActivity = true
    private val mainMetrics = MutableStateFlow(StartupMetrics())
    val metrics = mainMetrics.asStateFlow()

    fun begin(entry: EntryPoint, startedMs: Long, recreated: Boolean, opId: String? = null): Launch {
        val launch = Launch(entry, startedMs, firstActivity, recreated, opId)
        firstActivity = false
        if (entry.isMain) mainMetrics.value = StartupMetrics()
        return launch
    }

    inner class Launch(
        private val entry: EntryPoint,
        private val startedMs: Long,
        private val firstInProcess: Boolean,
        private val recreated: Boolean,
        private val opId: String?,
    ) {
        private var firstFrameMs: Long? = null
        private var finished = false

        // A non-home route or an empty list must never include time spent navigating or pairing.
        fun onPreDraw(cards: HomeCards = HomeCards.NOT_APPLICABLE): Boolean {
            if (finished) return true
            val now = nowMs()
            val elapsed = (now - startedMs).coerceAtLeast(0L)
            if (firstFrameMs == null) {
                firstFrameMs = elapsed
                record("first_frame.pre_draw", elapsed, now)
                if (entry.isMain) mainMetrics.value = StartupMetrics(elapsed)
            }
            if (entry == EntryPoint.HOME) {
                when (cards) {
                    HomeCards.LOADING -> return false
                    HomeCards.AVAILABLE -> {
                        record("home.cards.ready", elapsed, now)
                        mainMetrics.value = StartupMetrics(firstFrameMs, elapsed)
                    }
                    HomeCards.NOT_APPLICABLE -> Unit
                }
            }
            finished = true
            return true
        }

        private fun record(event: String, elapsed: Long, now: Long) {
            diagnostics.record(
                level = DiagnosticLevel.INFO,
                stage = DiagnosticStage.STARTUP,
                event = event,
                sessionId = "launch-$startedMs",
                opId = opId,
                durationMs = elapsed,
                fields = buildMap {
                    put("entry", entry.name)
                    put("firstInProcess", firstInProcess.toString())
                    put("recreated", recreated.toString())
                    if (firstInProcess) put("sinceAppCreateMs", (now - processStartMs).toString())
                },
            )
        }
    }
}
