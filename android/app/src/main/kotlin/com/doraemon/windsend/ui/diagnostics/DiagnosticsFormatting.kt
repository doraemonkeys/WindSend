package com.doraemon.windsend.ui.diagnostics

import com.doraemon.windsend.diagnostics.DiagnosticEvent
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class DiagnosticLogSource {
    CURRENT_SESSION,
    DISK_HISTORY,
}

internal data class DiagnosticEventRow(
    val key: String,
    val event: DiagnosticEvent,
)

internal sealed interface FormattedTraceClipboardResult {
    data object Empty : FormattedTraceClipboardResult
    data object TooLarge : FormattedTraceClipboardResult
    data class Ready(val text: String, val eventCount: Int) : FormattedTraceClipboardResult
}

internal const val SHORT_DEVICE_ID_LENGTH: Int = 8
internal const val MAX_CLIPBOARD_TRACE_CHARS: Int = 200_000

/**
 * Selects the initial diagnostics source for a deep-linked [initialQuery]:
 * stays on the zero-I/O in-memory buffer when the current process still holds matching events, and
 * automatically falls back to rotated disk JSONL history when a failure notification or crash
 * alert is tapped after process death.
 */
internal fun resolveInitialDiagnosticSource(
    initialQuery: String,
    currentSessionEvents: List<DiagnosticEvent>,
    deviceNameResolver: (String) -> String? = { null },
): DiagnosticLogSource {
    if (initialQuery.isBlank()) return DiagnosticLogSource.CURRENT_SESSION
    val hasInMemoryMatch = DiagnosticRecorder.filterEvents(
        events = currentSessionEvents,
        minLevel = DiagnosticLevel.TRACE,
        stage = null,
        query = initialQuery,
        deviceNameResolver = deviceNameResolver,
    ).isNotEmpty()
    return if (hasInMemoryMatch) {
        DiagnosticLogSource.CURRENT_SESSION
    } else {
        DiagnosticLogSource.DISK_HISTORY
    }
}

internal fun hasActiveDiagnosticFilters(
    searchQuery: String,
    minLevel: DiagnosticLevel,
    stageFilter: DiagnosticStage?,
): Boolean {
    return searchQuery.isNotBlank() || minLevel != DiagnosticLevel.TRACE || stageFilter != null
}

internal fun buildFilterSummary(
    sourceMode: DiagnosticLogSource,
    searchQuery: String,
    minLevel: DiagnosticLevel,
    stageFilter: DiagnosticStage?,
): String {
    return buildList {
        add("source=${sourceMode.name.lowercase(Locale.ROOT)}")
        if (minLevel != DiagnosticLevel.TRACE) {
            add("level>=${minLevel.name}")
        }
        if (stageFilter != null) {
            add("stage=${stageFilter.name}")
        }
        val trimmed = searchQuery.trim()
        if (trimmed.isNotEmpty()) {
            add("query=$trimmed")
        }
    }.joinToString(", ")
}

internal fun formatDeviceLabel(
    deviceId: String,
    deviceNamesById: Map<String, String>,
): String {
    val shortId = if (deviceId.length > SHORT_DEVICE_ID_LENGTH) {
        deviceId.substring(0, SHORT_DEVICE_ID_LENGTH)
    } else {
        deviceId
    }
    val resolvedName = deviceNamesById[deviceId]?.trim()?.takeIf { it.isNotEmpty() }
    return when {
        resolvedName != null -> "$resolvedName ($shortId)"
        deviceId.length > SHORT_DEVICE_ID_LENGTH -> "dev=$shortId…"
        else -> "dev=$deviceId"
    }
}

/**
 * Assigns deterministic item keys in chronological order before reversing for newest-first display.
 * Appending newer events via Live Tail never shifts the keys of existing cards, preserving
 * expanded card state and LazyColumn scroll anchors.
 */
internal fun buildStableEventRowsReversed(
    chronologicalEvents: List<DiagnosticEvent>,
): List<DiagnosticEventRow> {
    if (chronologicalEvents.isEmpty()) return emptyList()
    val occurrenceCounts = HashMap<String, Int>(chronologicalEvents.size)
    val keyed = ArrayList<DiagnosticEventRow>(chronologicalEvents.size)
    for (event in chronologicalEvents) {
        val signature = buildString(64) {
            append(event.tsEpochMs)
            append('|')
            append(event.level.ordinal)
            append('|')
            append(event.stage.ordinal)
            append('|')
            append(event.event)
            append('|')
            append(event.opId.orEmpty())
            append('|')
            append(event.sessionId.orEmpty())
            append('|')
            append(event.deviceId.orEmpty())
        }
        val ordinal = occurrenceCounts[signature] ?: 0
        occurrenceCounts[signature] = ordinal + 1
        keyed.add(DiagnosticEventRow(key = "$signature#$ordinal", event = event))
    }
    keyed.reverse()
    return keyed
}

/**
 * Formats [chronologicalEvents] for clipboard sharing while guarding against Android's Binder
 * transaction size limit (~1 MB) so oversized selections prompt the user to export as a file.
 */
internal fun formatEventsForClipboard(
    chronologicalEvents: List<DiagnosticEvent>,
    deviceNamesById: Map<String, String>,
    maxChars: Int = MAX_CLIPBOARD_TRACE_CHARS,
): FormattedTraceClipboardResult {
    if (chronologicalEvents.isEmpty()) return FormattedTraceClipboardResult.Empty
    val builder = StringBuilder(minOf(chronologicalEvents.size * 160, maxChars))
    for ((index, event) in chronologicalEvents.withIndex()) {
        val formatted = DiagnosticRecorder.formatEventForClipboard(
            event = event,
            deviceNameResolver = deviceNamesById::get,
        )
        val separatorLen = if (index > 0) 2 else 0
        if (builder.length + separatorLen + formatted.length > maxChars) {
            return FormattedTraceClipboardResult.TooLarge
        }
        if (index > 0) {
            builder.append("\n\n")
        }
        builder.append(formatted)
    }
    return FormattedTraceClipboardResult.Ready(
        text = builder.toString(),
        eventCount = chronologicalEvents.size,
    )
}

// Keep pattern formatters unzoned so runtime system timezone switches reflect immediately.
private val TIME_PATTERN_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.ROOT)

private val DATE_TIME_PATTERN_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS", Locale.ROOT)

internal fun formatTimestamp(
    epochMs: Long,
    includeDate: Boolean,
    zoneId: ZoneId = ZoneId.systemDefault(),
): String {
    val zoned = Instant.ofEpochMilli(epochMs).atZone(zoneId)
    return (if (includeDate) DATE_TIME_PATTERN_FORMATTER else TIME_PATTERN_FORMATTER).format(zoned)
}

internal fun formatByteCount(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> "${bytes / 1024L} KB"
    else -> String.format(Locale.US, "%.2f MB", bytes.toDouble() / (1024.0 * 1024.0))
}

internal fun countRecordedCrashes(events: List<DiagnosticEvent>): Int {
    return events.count { it.stage == DiagnosticStage.CRASH && it.level == DiagnosticLevel.ERROR }
}
