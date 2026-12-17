package com.doraemon.windsend.diagnostics

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit

class DiagnosticRecorderTest {
    @TempDir
    lateinit var tempDir: File

    private class FakeClock(
        var epochMs: Long = 1_700_000_000_000L,
        var nanos: Long = 0L,
    ) : DiagnosticClock {
        override fun epochMillis(): Long = epochMs
        override fun monotonicNanos(): Long = nanos
        fun advanceMillis(ms: Long) {
            epochMs += ms
            nanos += TimeUnit.MILLISECONDS.toNanos(ms)
        }
    }

    @Test
    fun requestTimingSeparatesUserSelectionFromDispatchLatency() {
        val share = RequestTiming("share_intent", startedNanos = 1_000_000L, selectedNanos = 15_001_000_000L)
        val fields = share.dispatchFields(nowNanos = 15_008_000_000L)
        assertEquals("15007", fields["entryToRequestMs"])
        assertEquals("7", fields["selectionToRequestMs"])
        val tap = RequestTiming("home_tap", startedNanos = 0L)
        assertEquals(mapOf("entry" to "home_tap", "entryToRequestMs" to "8"), tap.dispatchFields(8_500_000L))
    }

    @Test
    fun `records operation trace with deterministic duration, redaction, and export bundle`() {
        val clock = FakeClock()
        val idGen = object : DiagnosticIdGenerator {
            private var seq = 0
            override fun nextOperationId(): String = "op-${++seq}"
        }

        val sink = RollingJsonlSink(directory = File(tempDir, "bundle"))
        DiagnosticRecorder(
            clock = clock,
            idGenerator = idGen,
            fileSink = sink,
            initialMinLevel = DiagnosticLevel.DEBUG,
        ).use { recorder ->
            // Below minLevel -> ignored
            recorder.record(
                level = DiagnosticLevel.TRACE,
                stage = DiagnosticStage.PROTOCOL,
                event = "frame.byte",
            )

            val trace = recorder.startOperation(
                stage = DiagnosticStage.CONNECTION,
                event = "connect.start",
                deviceId = "dev-desktop",
                fields = mapOf("mode" to "auto", "secretKeyHex" to "00112233445566778899aabbccddeeff"),
            )
            clock.advanceMillis(42)
            trace.milestone("connect.direct.probe", fields = mapOf("ip" to "192.168.1.5"))
            clock.advanceMillis(18)
            trace.fail(
                errorKind = DiagnosticErrorKind.RELAY_DEVICE_BUSY,
                event = "connect.failed",
                throwable = IllegalStateException("all relay bridges busy", SecurityException("peer refused")),
            )

            val allEvents = recorder.recentEvents()
            assertEquals(3, allEvents.size)
            assertEquals("op-1", allEvents[0].opId)
            assertEquals("[REDACTED:len=32]", allEvents[0].fields["secretKeyHex"])
            assertEquals(42L, allEvents[1].durationMs)
            assertEquals(60L, allEvents[2].durationMs)
            assertEquals(DiagnosticErrorKind.RELAY_DEVICE_BUSY, allEvents[2].errorKind)
            assertTrue(DiagnosticErrorKind.RELAY_DEVICE_BUSY.isRetryable)
            assertFalse(DiagnosticErrorKind.RELAY_DEVICE_BUSY.triggersLanRediscovery)

            val filtered = recorder.recentEvents(
                minLevel = DiagnosticLevel.ERROR,
                stage = DiagnosticStage.CONNECTION,
                query = "busy",
            )
            assertEquals(1, filtered.size)

            val bundle = recorder.exportBundleText(
                metadata = mapOf("appVersion" to "0.1.0", "secretToken" to "do-not-leak"),
            )
            assertTrue(bundle.contains("meta.appVersion=0.1.0"))
            assertTrue(bundle.contains("meta.secretToken=[REDACTED:len=11]"))
            assertFalse(bundle.contains("00112233445566778899aabbccddeeff"))
            assertFalse(bundle.contains("do-not-leak"))
            assertTrue(bundle.contains("connect.failed"))
            assertTrue(bundle.contains("IllegalStateException"))
            assertTrue(bundle.contains("all relay bridges busy"))
            assertTrue(bundle.contains("SecurityException"))
            assertTrue(bundle.contains("peer refused"))
            assertEquals(3L, recorder.recordedCount())
        }
    }

    @Test
    fun `reads bounded persisted disk history and tolerates malformed trailing lines`() {
        val dir = File(tempDir, "history")
        DiagnosticRecorder(fileSink = RollingJsonlSink(directory = dir)).use { writer ->
            repeat(5) { idx ->
                writer.record(
                    level = DiagnosticLevel.INFO,
                    stage = DiagnosticStage.STARTUP,
                    event = "boot.event.$idx",
                )
            }
            writer.flush()
        }

        // Simulate abrupt SIGKILL leaving a partial JSON line on disk.
        val activeLog = File(dir, "${RollingJsonlSink.DEFAULT_BASE_FILE_NAME}.jsonl")
        activeLog.appendText("{\"tsEpochMs\":1700000000,\"level\":\"ERR\n")

        DiagnosticRecorder(fileSink = RollingJsonlSink(directory = dir)).use { reader ->
            val bounded = reader.readPersistedHistory(maxEvents = 4)
            assertEquals(6, bounded.totalLinesRead)
            assertTrue(bounded.truncatedToLimit)
            assertEquals(1, bounded.malformedLineCount)
            assertEquals(listOf("boot.event.2", "boot.event.3", "boot.event.4"), bounded.events.map { it.event })
        }
    }

    @Test
    fun `reuses explicit correlation opId and formats structured clipboard output`() {
        val clock = FakeClock()
        val idGen = object : DiagnosticIdGenerator {
            private var seq = 0
            override fun nextOperationId(): String = "gen-${++seq}"
        }
        val recorder = DiagnosticRecorder(clock = clock, idGenerator = idGen)

        val inherited = recorder.startOperation(
            stage = DiagnosticStage.PROTOCOL,
            event = "rpc.copy.start",
            opId = "corr-abc123",
            deviceId = "dev-1",
            fields = mapOf("endpoint" to "192.168.1.9:6779"),
        )
        assertEquals("corr-abc123", inherited.opId)
        inherited.fail(
            errorKind = DiagnosticErrorKind.TIMEOUT,
            event = "rpc.copy.failed",
        )

        val generated = recorder.startOperation(
            stage = DiagnosticStage.PROTOCOL,
            event = "rpc.ping.start",
            opId = "   ",
        )
        assertEquals("gen-1", generated.opId)
        assertEquals("gen-2", recorder.nextOperationId())

        val failedEvent = recorder.recentEvents().first { it.event == "rpc.copy.failed" }
        assertEquals("corr-abc123", failedEvent.opId)
        val formatted = DiagnosticRecorder.formatEventForClipboard(failedEvent)
        assertTrue(formatted.contains("[ERROR/PROTOCOL] rpc.copy.failed"))
        assertTrue(formatted.contains("op=corr-abc123"))
        assertTrue(formatted.contains("device=dev-1"))
        assertTrue(formatted.contains("errorKind=TIMEOUT"))
    }

    @Test
    fun `filters events by sessionId for continuous clipboard sync diagnostics`() {
        val recorder = DiagnosticRecorder()
        recorder.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.CLIPBOARD,
            event = "sync.attach.active",
            opId = "op-100",
            sessionId = "sync-deadbeef1234",
            deviceId = "dev-desktop",
        )
        recorder.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.CLIPBOARD,
            event = "sync.attach.active",
            opId = "op-200",
            sessionId = "sync-other9999999",
            deviceId = "dev-laptop",
        )

        val matched = recorder.recentEvents(query = "sync-deadbeef")
        assertEquals(1, matched.size)
        assertEquals("sync-deadbeef1234", matched.single().sessionId)
    }

    @Test
    fun `filters and formats events using resolved device names and exports filtered bundles`() {
        val clock = FakeClock()
        val recorder = DiagnosticRecorder(clock = clock)
        val deviceNames = mapOf(
            "0c56f8af-430b-4d36-b5d1-b0490403aa52" to "Studio PC",
            "99999999-1111-2222-3333-444444444444" to "Unused Mac",
        )
        recorder.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.TRANSFER,
            event = "transfer.upload.start",
            opId = "op-aaa",
            deviceId = "0c56f8af-430b-4d36-b5d1-b0490403aa52",
        )
        recorder.record(
            level = DiagnosticLevel.ERROR,
            stage = DiagnosticStage.TRANSFER,
            event = "transfer.upload.failed",
            opId = "op-bbb",
            deviceId = "deadbeef-0000-0000-0000-000000000000",
        )

        val byDeviceName = recorder.recentEvents(
            query = "studio pc",
            deviceNameResolver = deviceNames::get,
        )
        assertEquals(1, byDeviceName.size)
        assertEquals("op-aaa", byDeviceName.single().opId)

        val formattedKnown = DiagnosticRecorder.formatEventForClipboard(
            event = byDeviceName.single(),
            deviceNameResolver = deviceNames::get,
        )
        assertTrue(formattedKnown.contains("device=Studio PC (0c56f8af-430b-4d36-b5d1-b0490403aa52)"))

        val unknownEvent = recorder.recentEvents(query = "op-bbb").single()
        val formattedUnknown = DiagnosticRecorder.formatEventForClipboard(
            event = unknownEvent,
            deviceNameResolver = deviceNames::get,
        )
        assertTrue(formattedUnknown.contains("device=deadbeef-0000-0000-0000-000000000000"))

        val filteredBundle = recorder.exportFilteredBundleText(
            events = byDeviceName,
            metadata = mapOf("appVersion" to "0.1.0", "secretToken" to "topsecretvalue"),
            filterSummary = "query=studio pc",
            deviceNamesById = deviceNames,
        )
        assertTrue(filteredBundle.contains("# WindSend Diagnostic Bundle (Filtered)"))
        assertTrue(filteredBundle.contains("exportedEventCount=1"))
        assertTrue(filteredBundle.contains("filter=query=studio pc"))
        assertTrue(filteredBundle.contains("device.0c56f8af-430b-4d36-b5d1-b0490403aa52=Studio PC"))
        assertFalse(filteredBundle.contains("Unused Mac"))
        assertFalse(filteredBundle.contains("topsecretvalue"))
        assertTrue(filteredBundle.contains("transfer.upload.start"))
        assertFalse(filteredBundle.contains("transfer.upload.failed"))
    }

    @Test
    fun `change listeners notify on record and clear, isolate failures, and unsubscribe cleanly`() {
        var clearedCallbackCount = 0
        val recorder = DiagnosticRecorder(onCleared = { clearedCallbackCount++ })
        var calls = 0

        val faultyHandle = recorder.addChangeListener { error("listener boom") }
        val handle = recorder.addChangeListener { calls++ }

        recorder.record(DiagnosticLevel.INFO, DiagnosticStage.UI, "ui.tap")
        assertEquals(1, calls)

        recorder.clear()
        assertEquals(1, clearedCallbackCount)
        assertEquals(2, calls)

        handle.close()
        handle.close()
        faultyHandle.close()

        recorder.record(DiagnosticLevel.INFO, DiagnosticStage.UI, "ui.after_close")
        assertEquals(2, calls)
    }
}
