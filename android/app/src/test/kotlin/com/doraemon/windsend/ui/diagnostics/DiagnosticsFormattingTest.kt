package com.doraemon.windsend.ui.diagnostics

import com.doraemon.windsend.diagnostics.CrashDiagnosticHandler
import com.doraemon.windsend.diagnostics.DiagnosticEvent
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class DiagnosticsFormattingTest {
    @Test
    fun formatsDeviceLabelsForKnownUnknownAndShortIds() {
        val devices = mapOf(
            "0c56f8af-430b-4d36-b5d1-b0490403aa52" to "Workstation",
            "11111111-2222-3333-4444-555555555555" to "   ",
        )
        assertEquals(
            "Workstation (0c56f8af)",
            formatDeviceLabel("0c56f8af-430b-4d36-b5d1-b0490403aa52", devices),
        )
        assertEquals(
            "dev=11111111…",
            formatDeviceLabel("11111111-2222-3333-4444-555555555555", devices),
        )
        assertEquals(
            "dev=deadbeef…",
            formatDeviceLabel("deadbeef-0000-0000-0000-000000000000", devices),
        )
        assertEquals("dev=dev-1", formatDeviceLabel("dev-1", devices))
    }

    @Test
    fun formatsTimestampsDynamicallyForRequestedTimezone() {
        // 2026-01-15T00:05:06.789Z
        val epochMs = 1_768_435_506_789L
        assertEquals("00:05:06.789", formatTimestamp(epochMs, includeDate = false, zoneId = ZoneId.of("UTC")))
        assertEquals("08:05:06.789", formatTimestamp(epochMs, includeDate = false, zoneId = ZoneId.of("Asia/Shanghai")))
        assertEquals("01-15 08:05:06.789", formatTimestamp(epochMs, includeDate = true, zoneId = ZoneId.of("Asia/Shanghai")))
        assertEquals("01-14 19:05:06.789", formatTimestamp(epochMs, includeDate = true, zoneId = ZoneId.of("America/New_York")))
    }

    @Test
    fun resolvesInitialSourceByDeviceNameAndFallsBackToDiskForPreviousCrash() {
        val deviceId = "0c56f8af-430b-4d36-b5d1-b0490403aa52"
        val devices = mapOf(deviceId to "Mac Mini")
        val events = listOf(
            sampleEvent(ts = 100L, event = "transfer.upload.start", deviceId = deviceId),
        )

        assertEquals(
            DiagnosticLogSource.CURRENT_SESSION,
            resolveInitialDiagnosticSource("mac mini", events, devices::get),
        )
        assertEquals(
            DiagnosticLogSource.DISK_HISTORY,
            resolveInitialDiagnosticSource(CrashDiagnosticHandler.EVENT_UNCAUGHT_EXCEPTION, events, devices::get),
        )
        assertEquals(
            DiagnosticLogSource.CURRENT_SESSION,
            resolveInitialDiagnosticSource("", events, devices::get),
        )
    }

    @Test
    fun stableEventRowsKeepExistingKeysWhenLiveTailAppendsEvents() {
        val e1 = sampleEvent(ts = 1000L, event = "ping.start", opId = "op-1")
        val e2 = sampleEvent(ts = 1000L, event = "ping.start", opId = "op-1")
        val e3 = sampleEvent(ts = 1010L, event = "ping.complete", opId = "op-1")

        val before = buildStableEventRowsReversed(listOf(e1, e2))
        assertEquals(2, before.size)
        assertTrue(before[0].key != before[1].key)

        val after = buildStableEventRowsReversed(listOf(e1, e2, e3))
        assertEquals(3, after.size)
        // Newest event appears at index 0; older rows retain identical keys for expanded-state stability.
        assertEquals(e3, after[0].event)
        assertEquals(before[0].key, after[1].key)
        assertEquals(before[1].key, after[2].key)
    }

    @Test
    fun formatsChronologicalEventsForClipboardAndEnforcesSizeGuard() {
        val deviceId = "0c56f8af-430b-4d36-b5d1-b0490403aa52"
        val devices = mapOf(deviceId to "Desktop")
        val events = listOf(
            sampleEvent(ts = 1_768_435_506_000L, event = "op.start", opId = "op-1", deviceId = deviceId),
            sampleEvent(ts = 1_768_435_507_000L, event = "op.complete", opId = "op-1", deviceId = deviceId),
        )

        assertEquals(FormattedTraceClipboardResult.Empty, formatEventsForClipboard(emptyList(), devices))

        val ready = formatEventsForClipboard(events, devices)
        assertTrue(ready is FormattedTraceClipboardResult.Ready)
        val payload = ready as FormattedTraceClipboardResult.Ready
        assertEquals(2, payload.eventCount)
        assertTrue(payload.text.indexOf("op.start") < payload.text.indexOf("op.complete"))
        assertTrue(payload.text.contains("device=Desktop ($deviceId)"))

        val tooLarge = formatEventsForClipboard(events, devices, maxChars = 40)
        assertEquals(FormattedTraceClipboardResult.TooLarge, tooLarge)
    }

    @Test
    fun detectsActiveFiltersAndBuildsReadableSummary() {
        assertFalse(hasActiveDiagnosticFilters("   ", DiagnosticLevel.TRACE, null))
        assertTrue(hasActiveDiagnosticFilters("op-1", DiagnosticLevel.TRACE, null))
        assertTrue(hasActiveDiagnosticFilters("", DiagnosticLevel.WARN, null))
        assertTrue(hasActiveDiagnosticFilters("", DiagnosticLevel.TRACE, DiagnosticStage.TRANSFER))

        val summary = buildFilterSummary(
            sourceMode = DiagnosticLogSource.DISK_HISTORY,
            searchQuery = "  op-99  ",
            minLevel = DiagnosticLevel.ERROR,
            stageFilter = DiagnosticStage.CRASH,
        )
        assertEquals("source=disk_history, level>=ERROR, stage=CRASH, query=op-99", summary)
    }

    @Test
    fun countsOnlyErrorCrashEventsNotInformationalStartupMarkers() {
        val events = listOf(
            DiagnosticEvent(
                tsEpochMs = 1L,
                level = DiagnosticLevel.ERROR,
                stage = DiagnosticStage.CRASH,
                event = CrashDiagnosticHandler.EVENT_UNCAUGHT_EXCEPTION,
            ),
            DiagnosticEvent(
                tsEpochMs = 2L,
                level = DiagnosticLevel.INFO,
                stage = DiagnosticStage.CRASH,
                event = "crash.previous_detected",
            ),
            DiagnosticEvent(
                tsEpochMs = 3L,
                level = DiagnosticLevel.INFO,
                stage = DiagnosticStage.STARTUP,
                event = "crash.previous_detected",
            ),
        )
        assertEquals(1, countRecordedCrashes(events))
    }

    private fun sampleEvent(
        ts: Long,
        event: String,
        opId: String? = null,
        deviceId: String? = null,
    ): DiagnosticEvent = DiagnosticEvent(
        tsEpochMs = ts,
        level = DiagnosticLevel.INFO,
        stage = DiagnosticStage.TRANSFER,
        event = event,
        opId = opId,
        deviceId = deviceId,
    )
}
