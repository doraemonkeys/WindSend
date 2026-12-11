package com.doraemon.windsend.diagnostics

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class BoundedEventRingBufferTest {
    @Test
    fun `retains most recent events in chronological order after wrap around`() {
        val buffer = BoundedEventRingBuffer(capacity = 3)
        repeat(5) { idx ->
            buffer.append(
                DiagnosticEvent(
                    tsEpochMs = idx.toLong(),
                    level = DiagnosticLevel.INFO,
                    stage = DiagnosticStage.UI,
                    event = "evt-$idx",
                ),
            )
        }

        assertEquals(3, buffer.size())
        assertEquals(listOf("evt-2", "evt-3", "evt-4"), buffer.snapshot().map { it.event })

        buffer.clear()
        assertEquals(0, buffer.size())
        assertEquals(emptyList<DiagnosticEvent>(), buffer.snapshot())
    }
}
