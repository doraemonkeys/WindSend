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
                throwable = IllegalStateException("all relay bridges busy"),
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
}
