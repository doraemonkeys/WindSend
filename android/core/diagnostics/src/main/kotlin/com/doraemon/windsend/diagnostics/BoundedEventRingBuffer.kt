package com.doraemon.windsend.diagnostics

/**
 * Fixed-capacity ring buffer for O(1), allocation-light retention of recent diagnostic events.
 * Keeps live inspection instant without reading from disk on the UI thread.
 */
class BoundedEventRingBuffer(
    val capacity: Int = DEFAULT_CAPACITY,
) {
    init {
        require(capacity > 0) { "Ring buffer capacity must be positive, got $capacity" }
    }

    private val lock = Any()
    private val buffer = arrayOfNulls<DiagnosticEvent>(capacity)
    private var nextIndex = 0
    private var count = 0

    fun append(event: DiagnosticEvent) {
        synchronized(lock) {
            buffer[nextIndex] = event
            nextIndex = (nextIndex + 1) % capacity
            if (count < capacity) {
                count++
            }
        }
    }

    fun snapshot(): List<DiagnosticEvent> {
        synchronized(lock) {
            if (count == 0) return emptyList()
            val result = ArrayList<DiagnosticEvent>(count)
            val start = if (count < capacity) 0 else nextIndex
            for (offset in 0 until count) {
                val entry = buffer[(start + offset) % capacity]
                if (entry != null) {
                    result.add(entry)
                }
            }
            return result
        }
    }

    fun size(): Int = synchronized(lock) { count }

    fun clear() {
        synchronized(lock) {
            buffer.fill(null)
            nextIndex = 0
            count = 0
        }
    }

    companion object {
        const val DEFAULT_CAPACITY: Int = 512
    }
}
