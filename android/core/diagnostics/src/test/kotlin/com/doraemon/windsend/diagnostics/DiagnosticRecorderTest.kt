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
        }
    }
}
