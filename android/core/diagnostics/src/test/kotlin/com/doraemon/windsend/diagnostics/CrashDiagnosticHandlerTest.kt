package com.doraemon.windsend.diagnostics

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class CrashDiagnosticHandlerTest {
    @TempDir
    lateinit var tempDir: File

    @Test
    fun `persists redacted crash event with root cause and flushes before delegating`() {
        val logDir = File(tempDir, "crash-logs")
        val delegatedCount = AtomicInteger(0)
        var flushedLinesAtDelegateTime: List<String> = emptyList()

        val sink = RollingJsonlSink(directory = logDir)
        val recorder = DiagnosticRecorder(
            fileSink = sink,
            initialMinLevel = DiagnosticLevel.INFO,
        )

        recorder.use { rec ->
            val handler = CrashDiagnosticHandler(
                recorder = rec,
                delegate = Thread.UncaughtExceptionHandler { _, _ ->
                    delegatedCount.incrementAndGet()
                    // Verify event is already flushed to disk before Android kills the process.
                    flushedLinesAtDelegateTime = File(logDir, "${RollingJsonlSink.DEFAULT_BASE_FILE_NAME}.jsonl")
                        .takeIf { it.exists() }
                        ?.readLines()
                        .orEmpty()
                },
                isMainThreadProvider = { true },
            )

            val root = IllegalArgumentException("bad key 00112233445566778899aabbccddeeff in header")
            val wrapper = IllegalStateException("outer failure", root)
            handler.uncaughtException(Thread("main"), wrapper)
        }

        assertEquals(1, delegatedCount.get())
        assertTrue(flushedLinesAtDelegateTime.isNotEmpty(), "Crash line must be flushed prior to delegate")

        // Verify a fresh process instance can read the persisted crash event back from disk.
        DiagnosticRecorder(fileSink = RollingJsonlSink(directory = logDir)).use { nextProcessRecorder ->
            val history = nextProcessRecorder.readPersistedHistory()
            assertEquals(1, history.events.size)
            assertEquals(0, history.malformedLineCount)

            val crash = history.events.single()
            assertEquals(DiagnosticLevel.ERROR, crash.level)
            assertEquals(DiagnosticStage.CRASH, crash.stage)
            assertEquals(CrashDiagnosticHandler.EVENT_UNCAUGHT_EXCEPTION, crash.event)
            assertEquals(DiagnosticErrorKind.UNCAUGHT_CRASH, crash.errorKind)
            assertEquals("true", crash.fields["isMainThread"])
            assertEquals(IllegalStateException::class.java.name, crash.fields["exceptionType"])
            assertEquals(IllegalArgumentException::class.java.name, crash.fields["rootCauseType"])

            val rootMsg = crash.fields["rootCauseMessage"].orEmpty()
            val stackTrace = crash.fields[DiagnosticRedactor.STACK_TRACE_FIELD_KEY].orEmpty()
            assertFalse(rootMsg.contains("00112233445566778899aabbccddeeff"))
            assertTrue(rootMsg.contains("[REDACTED:len=32]"))
            assertFalse(stackTrace.contains("00112233445566778899aabbccddeeff"))
            assertTrue(stackTrace.contains("Caused by:"))
            assertTrue(stackTrace.contains("IllegalArgumentException"))
        }
    }

    @Test
    fun `guards against recursive uncaught exceptions and still delegates`() {
        val delegateCalls = AtomicInteger(0)
        val recorder = DiagnosticRecorder()
        lateinit var handler: CrashDiagnosticHandler
        handler = CrashDiagnosticHandler(
            recorder = recorder,
            delegate = Thread.UncaughtExceptionHandler { thread, err ->
                if (delegateCalls.incrementAndGet() == 1) {
                    // Simulate re-entrant uncaught exception while first delegate is running.
                    handler.uncaughtException(thread, RuntimeException("nested crash"))
                }
            },
        )

        handler.uncaughtException(Thread("worker-1"), RuntimeException("primary crash"))

        assertEquals(2, delegateCalls.get())
        // Re-entrant crash must not trigger recursive logging into the recorder.
        assertEquals(1, recorder.recentEvents(stage = DiagnosticStage.CRASH).size)
    }

    @Test
    fun `preserves stack traces longer than regular field limit`() {
        val recorder = DiagnosticRecorder()
        val handler = CrashDiagnosticHandler(
            recorder = recorder,
            delegate = null,
        )

        val deepFrames = Array(35) { index ->
            StackTraceElement("com.doraemon.windsend.DeepClass$index", "deepMethod$index", "Deep$index.kt", index + 10)
        }
        val err = RuntimeException("deep stack crash").apply { stackTrace = deepFrames }
        handler.uncaughtException(Thread("worker-deep"), err)

        val stack = recorder.recentEvents(stage = DiagnosticStage.CRASH)
            .single()
            .fields[DiagnosticRedactor.STACK_TRACE_FIELD_KEY]
            .orEmpty()
        assertTrue(
            stack.length > DiagnosticRedactor.DEFAULT_MAX_VALUE_LENGTH,
            "Stack trace should not be truncated at standard 512-char field cap (was ${stack.length})",
        )
    }

    @Test
    fun `writes redacted crash marker on crash, consumes once, and clears when logs clear`() {
        val markerFile = File(tempDir, "diagnostics/last-crash.marker")
        val markerStore = CrashMarkerStore(markerFile)
        assertEquals(null, markerStore.consume())

        val recorder = DiagnosticRecorder(onCleared = markerStore::clear)
        val handler = CrashDiagnosticHandler(
            recorder = recorder,
            delegate = null,
            crashMarkerStore = markerStore,
        )
        handler.uncaughtException(
            Thread("main"),
            IllegalStateException("failed with key 00112233445566778899aabbccddeeff"),
        )
        assertTrue(markerFile.exists())

        val consumed = markerStore.consume()
        assertTrue(consumed != null)
        assertEquals("IllegalStateException", consumed!!.exceptionType)
        assertFalse(consumed.exceptionMessage.contains("00112233445566778899aabbccddeeff"))
        assertTrue(consumed.exceptionMessage.contains("[REDACTED:len=32]"))
        assertFalse(markerFile.exists())
        // Subsequent launches must see null with no repeat nag.
        assertEquals(null, markerStore.consume())

        // Corrupt marker is gracefully ignored and removed.
        markerFile.parentFile?.mkdirs()
        markerFile.writeText("{corrupt")
        assertEquals(null, markerStore.consume())
        assertFalse(markerFile.exists())

        // Clearing diagnostics logs also removes any unconsumed crash marker.
        markerStore.write(1_700_000_000_000L, "RuntimeException", "boom")
        assertTrue(markerFile.exists())
        recorder.clear()
        assertFalse(markerFile.exists())
    }
}
