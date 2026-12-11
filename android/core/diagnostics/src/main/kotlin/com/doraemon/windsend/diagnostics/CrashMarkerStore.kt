package com.doraemon.windsend.diagnostics

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.charset.StandardCharsets

@Serializable
data class CrashMarker(
    val tsEpochMs: Long,
    val exceptionType: String,
    val exceptionMessage: String,
)

/**
 * Tiny O(1) sidecar marker written exclusively by [CrashDiagnosticHandler] after an uncaught crash.
 *
 * Why a marker instead of scanning JSONL logs on startup:
 * - Normal launches (99.9% of cold starts) perform a single post-first-frame `File.exists()` check
 *   on `Dispatchers.IO` instead of reading and decoding megabytes of rotated JSONL history.
 * - Consuming the marker deletes it immediately so a past crash alerts at most once.
 */
class CrashMarkerStore(
    private val markerFile: File,
    private val redactor: DiagnosticRedactor = DiagnosticRedactor(),
) {
    private val json: Json by lazy {
        Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
        }
    }

    fun write(
        tsEpochMs: Long,
        exceptionType: String,
        exceptionMessage: String,
    ): Boolean {
        return runCatching {
            markerFile.parentFile?.mkdirs()
            val marker = CrashMarker(
                tsEpochMs = tsEpochMs,
                exceptionType = redactor.sanitizeField("exceptionType", exceptionType),
                exceptionMessage = redactor.sanitizeField("exceptionMessage", exceptionMessage),
            )
            val encoded = json.encodeToString(marker)
            val tempFile = File(markerFile.parentFile, "${markerFile.name}.tmp")
            tempFile.writeText(encoded, StandardCharsets.UTF_8)
            if (!tempFile.renameTo(markerFile)) {
                markerFile.writeText(encoded, StandardCharsets.UTF_8)
                tempFile.delete()
            }
            true
        }.getOrDefault(false)
    }

    /**
     * Reads and deletes the pending crash marker if present. Returns `null` with zero file reads
     * when no marker exists, and still deletes corrupt/truncated markers to avoid repeat failures.
     */
    fun consume(): CrashMarker? {
        if (!markerFile.exists()) return null
        val parsed = runCatching {
            val content = markerFile.readText(StandardCharsets.UTF_8)
            json.decodeFromString<CrashMarker>(content)
        }.getOrNull()
        runCatching { markerFile.delete() }
        return parsed
    }

    fun clear() {
        runCatching {
            if (markerFile.exists()) {
                markerFile.delete()
            }
        }
    }
}
