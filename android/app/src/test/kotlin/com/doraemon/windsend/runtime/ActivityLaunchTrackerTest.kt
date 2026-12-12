package com.doraemon.windsend.runtime

import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivityLaunchTrackerTest {
    private var now = 0L
    private val diagnostics = DiagnosticRecorder()
    private val tracker = ActivityLaunchTracker(diagnostics, processStartMs = 0L) { now }

    @Test
    fun diagnosticsFromShareExcludesHumanDwellAndDoesNotMeasureHomeLater() {
        val share = tracker.begin(EntryPoint.SHARE, 50, false, "share-id")
        now = 200
        share.onPreDraw()
        assertNull(tracker.metrics.value.firstFrameMillis)
        val main = tracker.begin(EntryPoint.DIAGNOSTICS, 15_000, false)
        now = 15_350
        assertTrue(main.onPreDraw(HomeCards.AVAILABLE))
        assertEquals(StartupMetrics(350), tracker.metrics.value)
        val events = diagnostics.recentEvents()
        assertEquals(listOf(150L, 350L), events.map { it.durationMs })
        assertEquals("share-id", events.first().opId)
        assertEquals("200", events.first().fields["sinceAppCreateMs"])
        assertFalse("sinceAppCreateMs" in events.last().fields)
    }

    @Test
    fun restoredHomeRecordsFirstFrameAndFirstUsableFrameExactlyOnce() {
        val home = tracker.begin(EntryPoint.HOME, 100, true)
        now = 300
        assertFalse(home.onPreDraw(HomeCards.LOADING))
        assertEquals(StartupMetrics(200), tracker.metrics.value)
        now = 410
        assertTrue(home.onPreDraw(HomeCards.AVAILABLE))
        now = 500
        home.onPreDraw(HomeCards.AVAILABLE)
        assertEquals(StartupMetrics(200, 310), tracker.metrics.value)
        val events = diagnostics.recentEvents()
        assertEquals(2, events.size)
        assertTrue(events.all { it.fields["firstInProcess"] == "true" && it.fields["recreated"] == "true" })
    }

    @Test
    fun emptyHomeNeverIncludesTimeSpentPairing() {
        val home = tracker.begin(EntryPoint.HOME, 0, false)
        now = 120
        assertTrue(home.onPreDraw(HomeCards.NOT_APPLICABLE))
        now = 10_000
        home.onPreDraw(HomeCards.AVAILABLE)
        assertEquals(StartupMetrics(120), tracker.metrics.value)
    }
}
