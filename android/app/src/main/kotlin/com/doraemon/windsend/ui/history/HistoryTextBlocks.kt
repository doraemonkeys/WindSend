package com.doraemon.windsend.ui.history

/**
 * Compose measures a scrollable Text in full, even if only a few lines are visible.
 * Compute just the requested slices so opening a multi-MiB entry neither lays it all
 * out on the UI thread nor allocates a second copy of the body.
 */
internal class HistoryTextBlocks(private val text: String) {
    val count = if (fitsSingleLayout()) 1 else (text.length + BLOCK_CHARS - 1) / BLOCK_CHARS

    // Long unbroken lines are expensive to wrap, and thousands of short lines are expensive
    // to lay out and draw. Bound both costs without splitting ordinary multi-line documents.
    private fun fitsSingleLayout(): Boolean {
        if (text.length > MAX_DOCUMENT_CHARS) return false
        if (text.length < MAX_LINES) return true
        var start = 0
        repeat(MAX_LINES) {
            val end = text.indexOf('\n', start)
            if (end < 0) return text.length - start <= MAX_LINE_CHARS
            if (end - start > MAX_LINE_CHARS) return false
            start = end + 1
        }
        return false
    }

    operator fun get(index: Int): String = text.substring(boundary(index), boundary(index + 1))

    private fun boundary(index: Int): Int {
        if (index == 0) return 0
        if (index == count) return text.length
        val end = index * BLOCK_CHARS
        // Prefer whole lines, but keep the search bounded for minified JSON or a single long URL.
        for (i in end - 1 downTo end - LINE_LOOKBACK) {
            if (text[i] == '\n') return i + 1
        }
        val splitPair = text[end - 1].isHighSurrogate() || (text[end - 1] == '\r' && text[end] == '\n')
        return if (splitPair) end - 1 else end
    }

    private companion object {
        const val MAX_DOCUMENT_CHARS = 128 * 1_024
        const val MAX_LINE_CHARS = 32 * 1_024
        const val MAX_LINES = 4_096
        const val BLOCK_CHARS = 2_048
        const val LINE_LOOKBACK = BLOCK_CHARS / 4
    }
}
