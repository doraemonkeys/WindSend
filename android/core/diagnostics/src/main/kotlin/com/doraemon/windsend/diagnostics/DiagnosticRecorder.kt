package com.doraemon.windsend.diagnostics

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.Closeable
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Primary structured observability facade shared by pure-JVM protocol code and Android UI layers.
 *
 * Recording is non-blocking: events are redacted, kept in a bounded ring buffer for immediate
 * in-app inspection, and asynchronously persisted to rolling JSONL files.
 */
class DiagnosticRecorder(
    private val clock: DiagnosticClock = SystemDiagnosticClock,
    private val idGenerator: DiagnosticIdGenerator = UuidPrefixIdGenerator,
    private val redactor: DiagnosticRedactor = DiagnosticRedactor(),
    private val ringBuffer: BoundedEventRingBuffer = BoundedEventRingBuffer(),
    private val fileSink: RollingJsonlSink? = null,
    initialMinLevel: DiagnosticLevel = DiagnosticLevel.INFO,
    private val onCleared: () -> Unit = {},
) : Closeable {
    private val minLevelRef = AtomicReference(initialMinLevel)
    private val totalRecorded = AtomicLong(0L)
    private val changeListeners = CopyOnWriteArrayList<() -> Unit>()
    // Lazily constructed because disk history decoding and bundle export only run off hot startup paths.
    private val json: Json by lazy {
        Json {
            encodeDefaults = false
            ignoreUnknownKeys = true
        }
    }

    var minLevel: DiagnosticLevel
        get() = minLevelRef.get()
        set(value) {
            minLevelRef.set(value)
        }

    fun record(
        level: DiagnosticLevel,
        stage: DiagnosticStage,
        event: String,
        opId: String? = null,
        sessionId: String? = null,
        deviceId: String? = null,
        durationMs: Long? = null,
        errorKind: DiagnosticErrorKind? = null,
        fields: Map<String, String> = emptyMap(),
    ) {
        if (level.priority < minLevelRef.get().priority) {
            return
        }
        val raw = DiagnosticEvent(
            tsEpochMs = clock.epochMillis(),
            level = level,
            stage = stage,
            event = event,
            opId = opId,
            sessionId = sessionId,
            deviceId = deviceId,
            durationMs = durationMs,
            errorKind = errorKind,
            fields = fields,
        )
        val sanitized = redactor.sanitize(raw)
        ringBuffer.append(sanitized)
        totalRecorded.incrementAndGet()
        fileSink?.enqueue(sanitized)
        notifyChangeListeners()
    }

    /**
     * Subscribes to event mutations (new records or clears) for live diagnostics tailing.
     *
     * When no listener is attached, [record] short-circuits with a single empty check so hot
     * transfer and protocol paths incur zero extra allocations or thread wakeups.
     */
    fun addChangeListener(listener: () -> Unit): Closeable {
        changeListeners.add(listener)
        val closed = AtomicBoolean(false)
        return Closeable {
            if (closed.compareAndSet(false, true)) {
                changeListeners.remove(listener)
            }
        }
    }

    private fun notifyChangeListeners() {
        if (changeListeners.isEmpty()) return
        for (listener in changeListeners) {
            runCatching { listener() }
        }
    }

    fun nextOperationId(): String = idGenerator.nextOperationId()

    fun startOperation(
        stage: DiagnosticStage,
        event: String = "op.start",
        opId: String? = null,
        sessionId: String? = null,
        deviceId: String? = null,
        fields: Map<String, String> = emptyMap(),
    ): OperationTrace {
        val resolvedOpId = opId?.takeIf { it.isNotBlank() } ?: idGenerator.nextOperationId()
        val startNanos = clock.monotonicNanos()
        record(
            level = DiagnosticLevel.INFO,
            stage = stage,
            event = event,
            opId = resolvedOpId,
            sessionId = sessionId,
            deviceId = deviceId,
            fields = fields,
        )
        return OperationTrace(
            recorder = this,
            clock = clock,
            stage = stage,
            opId = resolvedOpId,
            sessionId = sessionId,
            deviceId = deviceId,
            startNanos = startNanos,
        )
    }

    fun recentEvents(
        minLevel: DiagnosticLevel = DiagnosticLevel.TRACE,
        stage: DiagnosticStage? = null,
        query: String = "",
        deviceNameResolver: (String) -> String? = { null },
    ): List<DiagnosticEvent> {
        return filterEvents(
            events = ringBuffer.snapshot(),
            minLevel = minLevel,
            stage = stage,
            query = query,
            deviceNameResolver = deviceNameResolver,
        )
    }

    /**
     * Reads up to [maxEvents] most recent persisted events from the rolling disk JSONL files in
     * chronological order, tolerating truncated/corrupt trailing lines left by abrupt process kills.
     */
    fun readPersistedHistory(maxEvents: Int = DEFAULT_PERSISTED_HISTORY_LIMIT): PersistedEventHistory {
        val sink = fileSink ?: return PersistedEventHistory(
            events = ringBuffer.snapshot().takeLast(maxEvents),
            totalLinesRead = ringBuffer.size(),
            malformedLineCount = 0,
            truncatedToLimit = ringBuffer.size() > maxEvents,
        )
        val tail = sink.readRecentLines(maxEvents)
        val decoded = ArrayList<DiagnosticEvent>(tail.lines.size)
        var malformed = 0
        for (line in tail.lines) {
            val parsed = runCatching { json.decodeFromString<DiagnosticEvent>(line) }.getOrNull()
            if (parsed != null) {
                decoded.add(parsed)
            } else {
                malformed++
            }
        }
        return PersistedEventHistory(
            events = decoded,
            totalLinesRead = tail.totalLinesRead,
            malformedLineCount = malformed,
            truncatedToLimit = tail.truncatedToLimit,
        )
    }

    fun recordedCount(): Long = totalRecorded.get()

    fun stats(): DiagnosticStats {
        val disk = fileSink?.storageStats() ?: DiagnosticStorageStats(fileCount = 0, totalBytes = 0L)
        return DiagnosticStats(
            totalRecorded = totalRecorded.get(),
            droppedCount = fileSink?.droppedCount() ?: 0L,
            inMemoryCount = ringBuffer.size(),
            diskFileCount = disk.fileCount,
            diskTotalBytes = disk.totalBytes,
        )
    }

    fun flush(timeoutMs: Long = RollingJsonlSink.DEFAULT_FLUSH_TIMEOUT_MS): Boolean {
        return fileSink?.flush(timeoutMs) ?: true
    }

    fun clear() {
        ringBuffer.clear()
        fileSink?.clear()
        runCatching { onCleared() }
        notifyChangeListeners()
    }

    /**
     * Produces a self-contained UTF-8 diagnostic bundle (metadata header + stats + JSONL events).
     * Persisted lines are used when a disk sink is attached; otherwise falls back to ring memory.
     */
    fun exportBundleText(
        metadata: Map<String, String> = emptyMap(),
        deviceNamesById: Map<String, String> = emptyMap(),
    ): String {
        val lines = fileSink?.readAllLines()
            ?: ringBuffer.snapshot().map { json.encodeToString(it) }
        val stats = stats()
        val sanitizedMeta = metadata.entries.associate { (k, v) ->
            k to redactor.sanitizeField(k, v)
        }

        return buildString {
            appendLine("# WindSend Diagnostic Bundle")
            appendLine("exportedAtEpochMs=${clock.epochMillis()}")
            appendLine("minLevel=${minLevel.name}")
            appendLine("totalRecorded=${stats.totalRecorded}")
            appendLine("droppedCount=${stats.droppedCount}")
            appendLine("diskFileCount=${stats.diskFileCount}")
            appendLine("diskTotalBytes=${stats.diskTotalBytes}")
            for ((k, v) in sanitizedMeta) {
                appendLine("meta.$k=$v")
            }
            appendDeviceLegend(deviceNamesById)
            appendLine("--- JSONL EVENTS ---")
            for (line in lines) {
                appendLine(line)
            }
        }
    }

    fun writeExportBundle(
        targetFile: File,
        metadata: Map<String, String> = emptyMap(),
        deviceNamesById: Map<String, String> = emptyMap(),
    ): File {
        targetFile.parentFile?.mkdirs()
        targetFile.writeText(
            exportBundleText(metadata = metadata, deviceNamesById = deviceNamesById),
            StandardCharsets.UTF_8,
        )
        return targetFile
    }

    /**
     * Produces a self-contained UTF-8 bundle containing only the caller-selected [events]
     * (expected in chronological order), ideal for sharing a single `opId` or `sessionId` trace.
     */
    fun exportFilteredBundleText(
        events: List<DiagnosticEvent>,
        metadata: Map<String, String> = emptyMap(),
        filterSummary: String = "",
        deviceNamesById: Map<String, String> = emptyMap(),
    ): String {
        val sanitizedMeta = metadata.entries.associate { (k, v) ->
            k to redactor.sanitizeField(k, v)
        }
        val referencedDevices = LinkedHashMap<String, String>()
        for (event in events) {
            val id = event.deviceId ?: continue
            if (id !in referencedDevices) {
                val name = deviceNamesById[id]?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                referencedDevices[id] = name
            }
        }

        return buildString {
            appendLine("# WindSend Diagnostic Bundle (Filtered)")
            appendLine("exportedAtEpochMs=${clock.epochMillis()}")
            appendLine("minLevel=${minLevel.name}")
            appendLine("exportedEventCount=${events.size}")
            val trimmedFilter = filterSummary.trim()
            if (trimmedFilter.isNotEmpty()) {
                appendLine("filter=${redactor.sanitizeField("filter", trimmedFilter)}")
            }
            for ((k, v) in sanitizedMeta) {
                appendLine("meta.$k=$v")
            }
            appendDeviceLegend(referencedDevices)
            appendLine("--- JSONL EVENTS ---")
            for (event in events) {
                appendLine(json.encodeToString(event))
            }
        }
    }

    fun writeFilteredExportBundle(
        targetFile: File,
        events: List<DiagnosticEvent>,
        metadata: Map<String, String> = emptyMap(),
        filterSummary: String = "",
        deviceNamesById: Map<String, String> = emptyMap(),
    ): File {
        targetFile.parentFile?.mkdirs()
        targetFile.writeText(
            exportFilteredBundleText(
                events = events,
                metadata = metadata,
                filterSummary = filterSummary,
                deviceNamesById = deviceNamesById,
            ),
            StandardCharsets.UTF_8,
        )
        return targetFile
    }

    private fun StringBuilder.appendDeviceLegend(deviceNamesById: Map<String, String>) {
        for ((deviceId, rawName) in deviceNamesById) {
            val cleanName = rawName.trim()
            if (deviceId.isBlank() || cleanName.isEmpty()) continue
            appendLine("device.$deviceId=${redactor.sanitizeField("deviceName", cleanName)}")
        }
    }

    override fun close() {
        fileSink?.close()
    }

    companion object {
        const val DEFAULT_PERSISTED_HISTORY_LIMIT: Int = 1_000

        fun filterEvents(
            events: List<DiagnosticEvent>,
            minLevel: DiagnosticLevel = DiagnosticLevel.TRACE,
            stage: DiagnosticStage? = null,
            query: String = "",
            deviceNameResolver: (String) -> String? = { null },
        ): List<DiagnosticEvent> {
            val trimmedQuery = query.trim().lowercase()
            return events.filter { event ->
                if (event.level.priority < minLevel.priority) return@filter false
                if (stage != null && event.stage != stage) return@filter false
                if (trimmedQuery.isEmpty()) return@filter true
                event.event.lowercase().contains(trimmedQuery) ||
                    (event.opId?.lowercase()?.contains(trimmedQuery) == true) ||
                    (event.sessionId?.lowercase()?.contains(trimmedQuery) == true) ||
                    (event.deviceId?.lowercase()?.contains(trimmedQuery) == true) ||
                    (event.deviceId?.let(deviceNameResolver)?.lowercase()?.contains(trimmedQuery) == true) ||
                    (event.errorKind?.name?.lowercase()?.contains(trimmedQuery) == true) ||
                    event.fields.any { (k, v) ->
                        k.lowercase().contains(trimmedQuery) || v.lowercase().contains(trimmedQuery)
                    }
            }
        }

        fun formatEventForClipboard(
            event: DiagnosticEvent,
            deviceNameResolver: (String) -> String? = { null },
        ): String {
            return buildString {
                append("${java.time.Instant.ofEpochMilli(event.tsEpochMs)} ")
                append("[${event.level.name}/${event.stage.name}] ${event.event}")
                event.opId?.let { append(" op=$it") }
                event.sessionId?.let { append(" session=$it") }
                event.deviceId?.let { id ->
                    val resolvedName = deviceNameResolver(id)?.trim()?.takeIf { it.isNotEmpty() }
                    if (resolvedName != null) {
                        append(" device=$resolvedName ($id)")
                    } else {
                        append(" device=$id")
                    }
                }
                event.durationMs?.let { append(" durationMs=$it") }
                event.errorKind?.let { append(" errorKind=${it.name}") }
                if (event.fields.isNotEmpty()) {
                    for ((k, v) in event.fields) {
                        append('\n')
                        append("  $k=$v")
                    }
                }
            }
        }
    }
}

class OperationTrace internal constructor(
    private val recorder: DiagnosticRecorder,
    private val clock: DiagnosticClock,
    val stage: DiagnosticStage,
    val opId: String,
    val sessionId: String?,
    val deviceId: String?,
    private val startNanos: Long,
) {
    fun elapsedMillis(): Long {
        val delta = (clock.monotonicNanos() - startNanos).coerceAtLeast(0L)
        return TimeUnit.NANOSECONDS.toMillis(delta)
    }

    fun milestone(
        event: String,
        level: DiagnosticLevel = DiagnosticLevel.DEBUG,
        fields: Map<String, String> = emptyMap(),
    ) {
        recorder.record(
            level = level,
            stage = stage,
            event = event,
            opId = opId,
            sessionId = sessionId,
            deviceId = deviceId,
            durationMs = elapsedMillis(),
            fields = fields,
        )
    }

    fun complete(
        event: String = "op.complete",
        fields: Map<String, String> = emptyMap(),
    ) {
        recorder.record(
            level = DiagnosticLevel.INFO,
            stage = stage,
            event = event,
            opId = opId,
            sessionId = sessionId,
            deviceId = deviceId,
            durationMs = elapsedMillis(),
            fields = fields,
        )
    }

    fun fail(
        errorKind: DiagnosticErrorKind,
        event: String = "op.failed",
        throwable: Throwable? = null,
        fields: Map<String, String> = emptyMap(),
    ) {
        val merged = LinkedHashMap<String, String>(fields.size + 2).apply {
            putAll(fields)
            if (throwable != null) {
                put("errorType", throwable::class.java.simpleName)
                put("errorMessage", throwable.message ?: "no message")
                throwable.cause?.let { cause ->
                    put("causeType", cause::class.java.name)
                    put("causeMessage", cause.message ?: "no message")
                }
            }
        }
        recorder.record(
            level = DiagnosticLevel.ERROR,
            stage = stage,
            event = event,
            opId = opId,
            sessionId = sessionId,
            deviceId = deviceId,
            durationMs = elapsedMillis(),
            errorKind = errorKind,
            fields = merged,
        )
    }
}

private object UuidPrefixIdGenerator : DiagnosticIdGenerator {
    override fun nextOperationId(): String = UUID.randomUUID().toString().substring(0, 12)
}
