package com.doraemon.windsend.runtime

import android.os.Build
import com.doraemon.windsend.BuildConfig
import com.doraemon.windsend.diagnostics.DiagnosticEvent
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Manages diagnostic bundle export files in `cacheDir/diagnostics-export/`, keeping the cache
 * bounded after each export and sweeping stale bundles on startup without bloating [AppGraph].
 */
internal class DiagnosticExportManager(
    private val exportDir: File,
    private val diagnostics: DiagnosticRecorder,
    private val startupMetricsProvider: () -> StartupMetrics,
    private val deviceNamesByIdProvider: () -> Map<String, String>,
) {
    suspend fun exportFullBundle(): File = withContext(Dispatchers.IO) {
        val fileName = "$DIAGNOSTICS_EXPORT_PREFIX${System.currentTimeMillis()}$DIAGNOSTICS_EXPORT_SUFFIX"
        val target = File(exportDir, fileName)
        val deviceNames = deviceNamesByIdProvider()
        val written = diagnostics.writeExportBundle(
            targetFile = target,
            metadata = buildMetadata(deviceNames.size),
            deviceNamesById = deviceNames,
        )
        pruneAfterWrite(written)
        written
    }

    suspend fun exportFilteredBundle(
        events: List<DiagnosticEvent>,
        filterSummary: String,
        deviceNamesById: Map<String, String>,
    ): File = withContext(Dispatchers.IO) {
        val fileName = "$DIAGNOSTICS_EXPORT_PREFIX${System.currentTimeMillis()}-filtered$DIAGNOSTICS_EXPORT_SUFFIX"
        val target = File(exportDir, fileName)
        val written = diagnostics.writeFilteredExportBundle(
            targetFile = target,
            events = events,
            metadata = buildMetadata(deviceNamesByIdProvider().size),
            filterSummary = filterSummary,
            deviceNamesById = deviceNamesById,
        )
        pruneAfterWrite(written)
        written
    }

    fun cleanupStaleExports() {
        val removed = pruneExports(
            exportDir = exportDir,
            keepFile = null,
            maxRetainedFiles = MAX_EXPORT_BUNDLE_FILES,
            nowEpochMs = System.currentTimeMillis(),
            maxAgeMs = DIAGNOSTICS_EXPORT_MAX_AGE_MS,
        )
        if (removed > 0) {
            diagnostics.record(
                level = DiagnosticLevel.DEBUG,
                stage = DiagnosticStage.STORAGE,
                event = "diagnostics.export.stale_cleaned",
                fields = mapOf("removedCount" to removed.toString()),
            )
        }
    }

    private fun buildMetadata(configuredDeviceCount: Int): Map<String, String> = mapOf(
        "applicationId" to BuildConfig.APPLICATION_ID,
        "versionName" to BuildConfig.VERSION_NAME,
        "versionCode" to BuildConfig.VERSION_CODE.toString(),
        "androidSdk" to Build.VERSION.SDK_INT.toString(),
        "deviceModel" to "${Build.MANUFACTURER} ${Build.MODEL}",
        "mainFirstFrameMs" to (startupMetricsProvider().firstFrameMillis?.toString() ?: "pending"),
        "homeCardsReadyMs" to (startupMetricsProvider().homeReadyMillis?.toString() ?: "unavailable"),
        "configuredDevices" to configuredDeviceCount.toString(),
    )

    private fun pruneAfterWrite(written: File) {
        val removed = pruneExports(exportDir = exportDir, keepFile = written)
        if (removed > 0) {
            diagnostics.record(
                level = DiagnosticLevel.DEBUG,
                stage = DiagnosticStage.STORAGE,
                event = "diagnostics.export.pruned",
                fields = mapOf("removedCount" to removed.toString()),
            )
        }
    }

    companion object {
        internal const val DIAGNOSTICS_EXPORT_PREFIX = "windsend-diagnostics-"
        internal const val DIAGNOSTICS_EXPORT_SUFFIX = ".txt"
        internal const val MAX_EXPORT_BUNDLE_FILES = 3
        internal const val DIAGNOSTICS_EXPORT_MAX_AGE_MS = 24L * 60L * 60L * 1000L

        /**
         * Keeps `cacheDir/diagnostics-export/` bounded to [maxRetainedFiles] newest bundles (and
         * optionally drops bundles older than [maxAgeMs]) while always preserving [keepFile] so an
         * active share-sheet URI remains readable.
         */
        internal fun pruneExports(
            exportDir: File,
            keepFile: File?,
            maxRetainedFiles: Int = MAX_EXPORT_BUNDLE_FILES,
            nowEpochMs: Long? = null,
            maxAgeMs: Long? = null,
        ): Int {
            val candidates = exportDir.listFiles()?.filter { file ->
                file.isFile &&
                    file.name.startsWith(DIAGNOSTICS_EXPORT_PREFIX) &&
                    file.name.endsWith(DIAGNOSTICS_EXPORT_SUFFIX)
            } ?: return 0

            val keepPath = keepFile?.absolutePath
            val ordered = candidates.sortedWith(
                compareByDescending<File> { it.lastModified() }.thenByDescending { it.name },
            )
            var retained = 0
            var removed = 0
            for (file in ordered) {
                val isKeepTarget = keepPath != null && file.absolutePath == keepPath
                val isExpired = nowEpochMs != null &&
                    maxAgeMs != null &&
                    (nowEpochMs - file.lastModified()) > maxAgeMs
                val keep = isKeepTarget || (!isExpired && retained < maxRetainedFiles)
                if (keep) {
                    retained++
                } else if (runCatching { file.delete() }.getOrDefault(false)) {
                    removed++
                }
            }
            return removed
        }
    }
}
