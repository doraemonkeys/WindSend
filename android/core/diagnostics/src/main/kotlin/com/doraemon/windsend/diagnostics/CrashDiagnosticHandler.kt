package com.doraemon.windsend.diagnostics

import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Uncaught exception handler that records a redacted crash event into [DiagnosticRecorder] and
 * performs a bounded synchronous flush to disk before delegating to Android's default crash path.
 *
 * Design notes:
 * - Re-entrancy guarded so an exception inside the diagnostics path itself never causes infinite
 *   recursion or masks the original fatal crash.
 * - Preserves full `Caused by` chains within a bounded character budget so root causes remain
 *   visible even on deep coroutine/Compose stacks.
 */
class CrashDiagnosticHandler(
    private val recorder: DiagnosticRecorder,
    private val delegate: Thread.UncaughtExceptionHandler?,
    private val isMainThreadProvider: (Thread) -> Boolean = { it.name.equals("main", ignoreCase = true) },
    private val flushTimeoutMs: Long = DEFAULT_CRASH_FLUSH_TIMEOUT_MS,
    private val maxStackTraceChars: Int = DiagnosticRedactor.DEFAULT_MAX_STACK_TRACE_LENGTH,
    private val crashMarkerStore: CrashMarkerStore? = null,
    private val clock: DiagnosticClock = SystemDiagnosticClock,
) : Thread.UncaughtExceptionHandler {
    private val handlingCrash = AtomicBoolean(false)

    override fun uncaughtException(thread: Thread, throwable: Throwable) {
        if (handlingCrash.compareAndSet(false, true)) {
            runCatching {
                val rootCause = findRootCause(throwable)
                val fields = LinkedHashMap<String, String>(8).apply {
                    put("threadName", thread.name)
                    put("isMainThread", isMainThreadProvider(thread).toString())
                    put("exceptionType", throwable::class.java.name)
                    put("exceptionMessage", throwable.message ?: "no message")
                    if (rootCause !== throwable) {
                        put("rootCauseType", rootCause::class.java.name)
                        put("rootCauseMessage", rootCause.message ?: "no message")
                    }
                    put(
                        DiagnosticRedactor.STACK_TRACE_FIELD_KEY,
                        formatBoundedStackTrace(throwable, maxStackTraceChars),
                    )
                }
                recorder.record(
                    level = DiagnosticLevel.ERROR,
                    stage = DiagnosticStage.CRASH,
                    event = EVENT_UNCAUGHT_EXCEPTION,
                    errorKind = DiagnosticErrorKind.UNCAUGHT_CRASH,
                    fields = fields,
                )
                recorder.flush(timeoutMs = flushTimeoutMs)
                crashMarkerStore?.write(
                    tsEpochMs = clock.epochMillis(),
                    exceptionType = rootCause::class.java.simpleName.ifBlank { rootCause::class.java.name },
                    exceptionMessage = rootCause.message ?: throwable.message ?: "no message",
                )
            }
        }
        try {
            delegate?.uncaughtException(thread, throwable)
        } finally {
            handlingCrash.set(false)
        }
    }

    companion object {
        const val EVENT_UNCAUGHT_EXCEPTION: String = "app.uncaught_exception"
        const val DEFAULT_CRASH_FLUSH_TIMEOUT_MS: Long = 1_500L
        private const val MAX_CAUSE_DEPTH: Int = 8
        private const val MAX_FRAMES_PER_CAUSE: Int = 20

        fun installDefault(
            recorder: DiagnosticRecorder,
            isMainThreadProvider: (Thread) -> Boolean = { it.name.equals("main", ignoreCase = true) },
            flushTimeoutMs: Long = DEFAULT_CRASH_FLUSH_TIMEOUT_MS,
            crashMarkerStore: CrashMarkerStore? = null,
        ): CrashDiagnosticHandler {
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            if (previous is CrashDiagnosticHandler) {
                return previous
            }
            val installed = CrashDiagnosticHandler(
                recorder = recorder,
                delegate = previous,
                isMainThreadProvider = isMainThreadProvider,
                flushTimeoutMs = flushTimeoutMs,
                crashMarkerStore = crashMarkerStore,
            )
            Thread.setDefaultUncaughtExceptionHandler(installed)
            return installed
        }

        fun findRootCause(throwable: Throwable): Throwable {
            var current = throwable
            var depth = 0
            while (depth < MAX_CAUSE_DEPTH) {
                val next = current.cause ?: break
                if (next === current) break
                current = next
                depth++
            }
            return current
        }

        /**
         * Formats a stack trace prioritizing the top frames of every cause in the chain so a deep
         * outer wrapper never pushes the underlying `Caused by` root cause past the truncation cap.
         */
        fun formatBoundedStackTrace(
            throwable: Throwable,
            maxChars: Int = DiagnosticRedactor.DEFAULT_MAX_STACK_TRACE_LENGTH,
        ): String {
            if (maxChars <= 0) return ""
            val rawFull = runCatching {
                StringWriter().also { sw -> throwable.printStackTrace(PrintWriter(sw)) }.toString().trimEnd()
            }.getOrNull()
            if (rawFull != null && rawFull.length <= maxChars) {
                return rawFull
            }

            val structured = buildString {
                var current: Throwable? = throwable
                var depth = 0
                val visited = HashSet<Throwable>()
                while (current != null && depth < MAX_CAUSE_DEPTH && visited.add(current)) {
                    if (depth > 0) append("Caused by: ")
                    append(current::class.java.name)
                    current.message?.let { msg ->
                        append(": ")
                        append(msg)
                    }
                    append('\n')
                    val frames = current.stackTrace
                    val limit = minOf(frames.size, MAX_FRAMES_PER_CAUSE)
                    for (index in 0 until limit) {
                        append("\tat ")
                        append(frames[index])
                        append('\n')
                    }
                    if (frames.size > limit) {
                        append("\t... ")
                        append(frames.size - limit)
                        append(" more\n")
                    }
                    current = current.cause
                    depth++
                }
            }.trimEnd()

            return if (structured.length <= maxChars) {
                structured
            } else {
                structured.substring(0, maxChars)
            }
        }
    }
}
