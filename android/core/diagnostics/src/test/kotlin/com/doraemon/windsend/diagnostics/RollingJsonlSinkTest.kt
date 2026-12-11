package com.doraemon.windsend.diagnostics

import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class RollingJsonlSinkTest {
    @TempDir
    lateinit var tempDir: File

    @Test
    fun `construction performs zero disk io until first event is enqueued`() {
        val logDir = File(tempDir, "lazy-logs")
        RollingJsonlSink(directory = logDir).use { sink ->
            assertFalse(logDir.exists(), "Sink constructor must not touch disk on hot startup path")
            assertEquals(0, sink.storageStats().fileCount)

            sink.enqueue(
                DiagnosticEvent(
                    tsEpochMs = 1L,
                    level = DiagnosticLevel.INFO,
                    stage = DiagnosticStage.STARTUP,
                    event = "app.ready",
                ),
            )
            assertTrue(sink.flush())
            assertTrue(logDir.exists())
            assertEquals(1, sink.storageStats().fileCount)
        }
    }

    @Test
    fun `rotates files cleanly and preserves chronological order across segments`() {
        val logDir = File(tempDir, "rotated-logs")
        RollingJsonlSink(
            directory = logDir,
            maxFileBytes = 220L,
            maxFiles = 3,
            queueCapacity = 64,
        ).use { sink ->
            repeat(12) { idx ->
                sink.enqueue(
                    DiagnosticEvent(
                        tsEpochMs = 1000L + idx,
                        level = DiagnosticLevel.INFO,
                        stage = DiagnosticStage.TRANSFER,
                        event = "transfer.milestone.$idx",
                        fields = mapOf("index" to idx.toString(), "state" to "streaming"),
                    ),
                )
            }
            assertTrue(sink.flush())

            val stats = sink.storageStats()
            assertTrue(stats.fileCount in 2..3, "Expected 2..3 rotated files, got ${stats.fileCount}")

            val lines = sink.readAllLines()
            val timestamps = lines.map { Json.decodeFromString<DiagnosticEvent>(it).tsEpochMs }
            assertEquals(timestamps.sorted(), timestamps, "Persisted lines must stay chronologically ordered")
            assertEquals(1011L, timestamps.last(), "Latest event must be retained in active file")

            assertTrue(sink.clear())
            assertEquals(0, sink.storageStats().fileCount)
        }
    }

    @Test
    fun `drops oldest pending writes without blocking when queue saturates`() {
        val logDir = File(tempDir, "backpressure-logs")
        RollingJsonlSink(
            directory = logDir,
            maxFileBytes = 64L * 1024L,
            maxFiles = 2,
            queueCapacity = 4,
        ).use { sink ->
            repeat(40) { idx ->
                sink.enqueue(
                    DiagnosticEvent(
                        tsEpochMs = 2000L + idx,
                        level = DiagnosticLevel.INFO,
                        stage = DiagnosticStage.TRANSFER,
                        event = "burst.$idx",
                    ),
                )
            }
            assertTrue(sink.flush())
            val lines = sink.readAllLines()
            assertTrue(lines.isNotEmpty())
            val decoded = lines.map { Json.decodeFromString<DiagnosticEvent>(it) }
            assertEquals(2039L, decoded.last().tsEpochMs)
            assertEquals(40L, decoded.size.toLong() + sink.droppedCount())
        }
    }
}
