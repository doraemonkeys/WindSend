package com.doraemon.windsend.runtime

import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.doraemon.windsend.BuildConfig
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.RollingJsonlSink
import com.doraemon.windsend.ui.theme.AppColorSeed
import com.doraemon.windsend.ui.theme.ThemePreference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class AppUiSettings(
    val themePreference: ThemePreference = ThemePreference.FOLLOW_SYSTEM,
    val colorSeed: AppColorSeed = AppColorSeed.BASELINE,
    val useDynamicColor: Boolean = false,
    val diagnosticMinLevel: DiagnosticLevel = DiagnosticLevel.DEBUG,
)

data class StartupMetrics(
    val firstFrameMillis: Long? = null,
)

/**
 * Lightweight dependency graph created in `Application.onCreate()`.
 *
 * All disk I/O (preference hydration, rolling JSONL sink, export bundles) is strictly deferred off
 * the main thread so cold start to first frame remains unobstructed.
 */
class AppGraph(
    private val applicationContext: Context,
    private val appCreateMonotonicNanos: Long,
) {
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val firstFrameRecorded = AtomicBoolean(false)

    private val diagnosticsDir = File(applicationContext.filesDir, DIAGNOSTICS_DIR)
    private val exportDir = File(applicationContext.cacheDir, DIAGNOSTICS_EXPORT_DIR)

    val diagnostics: DiagnosticRecorder = DiagnosticRecorder(
        fileSink = RollingJsonlSink(directory = diagnosticsDir),
        initialMinLevel = if (BuildConfig.DEBUG) DiagnosticLevel.DEBUG else DiagnosticLevel.INFO,
    )

    private val _settings = MutableStateFlow(
        AppUiSettings(diagnosticMinLevel = diagnostics.minLevel),
    )
    val settings: StateFlow<AppUiSettings> = _settings.asStateFlow()

    private val _startupMetrics = MutableStateFlow(StartupMetrics())
    val startupMetrics: StateFlow<StartupMetrics> = _startupMetrics.asStateFlow()

    init {
        hydrateSettingsAsync()
    }

    fun recordFirstFrameDrawn() {
        if (!firstFrameRecorded.compareAndSet(false, true)) return
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(
            (SystemClock.elapsedRealtimeNanos() - appCreateMonotonicNanos).coerceAtLeast(0L),
        )
        _startupMetrics.value = StartupMetrics(firstFrameMillis = elapsedMs)
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.STARTUP,
            event = "first_frame.drawn",
            durationMs = elapsedMs,
            fields = mapOf(
                "sdkInt" to Build.VERSION.SDK_INT.toString(),
                "model" to Build.MODEL,
            ),
        )
    }

    fun updateThemePreference(preference: ThemePreference) {
        _settings.update { it.copy(themePreference = preference) }
        persistSettingAsync(KEY_THEME_PREF, preference.name)
    }

    fun updateColorSeed(seed: AppColorSeed) {
        _settings.update { it.copy(colorSeed = seed) }
        persistSettingAsync(KEY_COLOR_SEED, seed.name)
    }

    fun updateUseDynamicColor(enabled: Boolean) {
        _settings.update { it.copy(useDynamicColor = enabled) }
        persistSettingAsync(KEY_DYNAMIC_COLOR, enabled.toString())
    }

    fun updateDiagnosticMinLevel(level: DiagnosticLevel) {
        diagnostics.minLevel = level
        _settings.update { it.copy(diagnosticMinLevel = level) }
        persistSettingAsync(KEY_LOG_LEVEL, level.name)
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.UI,
            event = "diagnostics.level.changed",
            fields = mapOf("minLevel" to level.name),
        )
    }

    suspend fun exportDiagnosticBundle(): File = withContext(Dispatchers.IO) {
        val fileName = "windsend-diagnostics-${System.currentTimeMillis()}.txt"
        val target = File(exportDir, fileName)
        diagnostics.writeExportBundle(
            targetFile = target,
            metadata = mapOf(
                "applicationId" to BuildConfig.APPLICATION_ID,
                "versionName" to BuildConfig.VERSION_NAME,
                "versionCode" to BuildConfig.VERSION_CODE.toString(),
                "androidSdk" to Build.VERSION.SDK_INT.toString(),
                "deviceModel" to "${Build.MANUFACTURER} ${Build.MODEL}",
                "firstFrameMs" to (_startupMetrics.value.firstFrameMillis?.toString() ?: "pending"),
            ),
        )
    }

    private fun hydrateSettingsAsync() {
        backgroundScope.launch {
            val prefs = applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val theme = prefs.getString(KEY_THEME_PREF, null)
                ?.let { name -> ThemePreference.entries.firstOrNull { it.name == name } }
                ?: ThemePreference.FOLLOW_SYSTEM
            val seed = prefs.getString(KEY_COLOR_SEED, null)
                ?.let { name -> AppColorSeed.entries.firstOrNull { it.name == name } }
                ?: AppColorSeed.BASELINE
            val dynamic = prefs.getString(KEY_DYNAMIC_COLOR, null)?.toBooleanStrictOrNull() ?: false
            val level = prefs.getString(KEY_LOG_LEVEL, null)
                ?.let { name -> DiagnosticLevel.entries.firstOrNull { it.name == name } }
                ?: diagnostics.minLevel

            diagnostics.minLevel = level
            _settings.value = AppUiSettings(
                themePreference = theme,
                colorSeed = seed,
                useDynamicColor = dynamic,
                diagnosticMinLevel = level,
            )
        }
    }

    private fun persistSettingAsync(key: String, value: String) {
        backgroundScope.launch {
            applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(key, value)
                .apply()
        }
    }

    companion object {
        private const val PREFS_NAME = "windsend_preferences"
        private const val DIAGNOSTICS_DIR = "diagnostics"
        private const val DIAGNOSTICS_EXPORT_DIR = "diagnostics-export"
        private const val KEY_THEME_PREF = "theme_pref"
        private const val KEY_COLOR_SEED = "color_seed"
        private const val KEY_DYNAMIC_COLOR = "dynamic_color"
        private const val KEY_LOG_LEVEL = "diagnostic_min_level"
    }
}
