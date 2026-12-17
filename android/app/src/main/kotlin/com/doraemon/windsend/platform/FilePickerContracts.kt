package com.doraemon.windsend.platform

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import androidx.activity.result.contract.ActivityResultContract
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel

/**
 * Phone-level preference controlling which Android picker handles the Home card's one-tap
 * "Files" action.
 *
 * Modeled as a sealed hierarchy so invalid combinations (such as `CustomApp` without a valid
 * package name) are unrepresentable at compile time and persist atomically in [AppUiSettings].
 */
sealed interface FilePickerPreference {
    val wireMode: String

    /** Standard SAF document picker (`ACTION_OPEN_DOCUMENT`) with zero-copy `content://` reads. */
    data object SystemDocument : FilePickerPreference {
        override val wireMode: String = WIRE_SYSTEM_DOCUMENT
    }

    /**
     * System content picker (`ACTION_GET_CONTENT` without a pinned package), allowing OEM ROMs
     * such as MIUI/HyperOS/ColorOS to surface their native file manager or picker chooser.
     */
    data object SystemContent : FilePickerPreference {
        override val wireMode: String = WIRE_SYSTEM_CONTENT
    }

    /**
     * Direct one-tap launch into a user-selected third-party file manager (`ACTION_GET_CONTENT`
     * with `Intent.setPackage`).
     */
    data class CustomApp(val packageName: String) : FilePickerPreference {
        init {
            require(packageName == packageName.trim() && isValidPackageName(packageName)) {
                "Custom file picker packageName must be a trimmed, valid Android application ID: '$packageName'"
            }
        }

        override val wireMode: String = WIRE_CUSTOM_APP
    }

    companion object {
        const val WIRE_SYSTEM_DOCUMENT: String = "SYSTEM_DOCUMENT"
        const val WIRE_SYSTEM_CONTENT: String = "SYSTEM_CONTENT"
        const val WIRE_CUSTOM_APP: String = "CUSTOM_APP"

        private const val MAX_PACKAGE_NAME_LENGTH: Int = 255
        private val PACKAGE_NAME_REGEX: Regex =
            Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")

        fun isValidPackageName(raw: String): Boolean {
            val trimmed = raw.trim()
            return trimmed.length in 3..MAX_PACKAGE_NAME_LENGTH && PACKAGE_NAME_REGEX.matches(trimmed)
        }

        fun customAppOrNull(rawPackageName: String?): CustomApp? {
            val trimmed = rawPackageName?.trim() ?: return null
            return if (isValidPackageName(trimmed)) CustomApp(trimmed) else null
        }

        fun fromPersisted(modeWire: String?, packageName: String?): FilePickerPreference {
            return when (modeWire) {
                WIRE_SYSTEM_CONTENT -> SystemContent
                WIRE_CUSTOM_APP -> customAppOrNull(packageName) ?: SystemDocument
                else -> SystemDocument
            }
        }
    }
}

data class InstalledFilePickerApp(
    val packageName: String,
    val label: String,
)

data class ContentPickerRequest(
    val packageName: String? = null,
    val mimeTypes: List<String> = emptyList(),
)

data class PickerDiagnosticEvent(
    val level: DiagnosticLevel,
    val event: String,
    val opId: String? = null,
    val deviceId: String? = null,
    val errorKind: DiagnosticErrorKind? = null,
    val fields: Map<String, String> = emptyMap(),
)

sealed interface FilePickerAttemptOutcome {
    data class Launched(
        val modeUsed: FilePickerPreference,
        val fallbackFrom: FilePickerPreference? = null,
        val fallbackError: Throwable? = null,
    ) : FilePickerAttemptOutcome

    data class Failed(
        val configuredPreference: FilePickerPreference,
        val error: Throwable,
        val fallbackAttempted: Boolean,
    ) : FilePickerAttemptOutcome
}

sealed interface GuardedPickerAttemptOutcome {
    data class Launched(
        val usedFallback: Boolean = false,
        val fallbackError: Throwable? = null,
    ) : GuardedPickerAttemptOutcome

    data class Failed(
        val error: Throwable,
        val fallbackAttempted: Boolean,
    ) : GuardedPickerAttemptOutcome
}

/**
 * Pure launch & ROM-fallback policy separated from Compose launchers so every fallback branch can
 * be unit-tested on JVM without Android instrumentation.
 */
object FilePickerLaunchCoordinator {
    /**
     * Launches the configured general file picker, transparently rescuing stripped ROMs where
     * `DocumentsUI` (`ACTION_OPEN_DOCUMENT`) is disabled by falling back to `ACTION_GET_CONTENT`
     * (and vice versa).
     *
     * [FilePickerPreference.CustomApp] intentionally does not silently fall back to a different
     * picker: if the user's pinned file manager was uninstalled or misconfigured, surfacing a
     * specific error immediately lets them update Settings without violating expectations.
     */
    fun launchFilePicker(
        preference: FilePickerPreference,
        launchSystemDocument: () -> Unit,
        launchSystemContent: () -> Unit,
        launchCustomApp: (String) -> Unit,
    ): FilePickerAttemptOutcome {
        return when (preference) {
            FilePickerPreference.SystemDocument -> launchWithAlternateMode(
                primaryPreference = FilePickerPreference.SystemDocument,
                fallbackPreference = FilePickerPreference.SystemContent,
                primary = launchSystemDocument,
                fallback = launchSystemContent,
            )

            FilePickerPreference.SystemContent -> launchWithAlternateMode(
                primaryPreference = FilePickerPreference.SystemContent,
                fallbackPreference = FilePickerPreference.SystemDocument,
                primary = launchSystemContent,
                fallback = launchSystemDocument,
            )

            is FilePickerPreference.CustomApp -> {
                val failure = runCatchingPickerLaunch { launchCustomApp(preference.packageName) }
                if (failure == null) {
                    FilePickerAttemptOutcome.Launched(modeUsed = preference)
                } else {
                    FilePickerAttemptOutcome.Failed(
                        configuredPreference = preference,
                        error = failure,
                        fallbackAttempted = false,
                    )
                }
            }
        }
    }

    /**
     * Guards single-purpose system pickers (Photo Picker, SAF folder tree, permission dialog)
     * against `ActivityNotFoundException` and `SecurityException` on stripped ROMs, with an
     * optional fallback launcher.
     */
    fun launchGuarded(
        primary: () -> Unit,
        fallback: (() -> Unit)? = null,
    ): GuardedPickerAttemptOutcome {
        val primaryError = runCatchingPickerLaunch(primary)
            ?: return GuardedPickerAttemptOutcome.Launched(usedFallback = false)
        if (fallback == null) {
            return GuardedPickerAttemptOutcome.Failed(
                error = primaryError,
                fallbackAttempted = false,
            )
        }
        val fallbackError = runCatchingPickerLaunch(fallback)
            ?: return GuardedPickerAttemptOutcome.Launched(
                usedFallback = true,
                fallbackError = primaryError,
            )
        return GuardedPickerAttemptOutcome.Failed(
            error = fallbackError,
            fallbackAttempted = true,
        )
    }

    fun classifyLaunchError(err: Throwable): DiagnosticErrorKind {
        return when (err) {
            is SecurityException -> DiagnosticErrorKind.STORAGE_PERMISSION
            else -> DiagnosticErrorKind.IO_SOURCE
        }
    }

    private fun launchWithAlternateMode(
        primaryPreference: FilePickerPreference,
        fallbackPreference: FilePickerPreference,
        primary: () -> Unit,
        fallback: () -> Unit,
    ): FilePickerAttemptOutcome {
        val primaryError = runCatchingPickerLaunch(primary)
            ?: return FilePickerAttemptOutcome.Launched(modeUsed = primaryPreference)
        val fallbackError = runCatchingPickerLaunch(fallback)
            ?: return FilePickerAttemptOutcome.Launched(
                modeUsed = fallbackPreference,
                fallbackFrom = primaryPreference,
                fallbackError = primaryError,
            )
        return FilePickerAttemptOutcome.Failed(
            configuredPreference = primaryPreference,
            error = fallbackError,
            fallbackAttempted = true,
        )
    }

    private inline fun runCatchingPickerLaunch(block: () -> Unit): Throwable? {
        return try {
            block()
            null
        } catch (err: ActivityNotFoundException) {
            err
        } catch (err: SecurityException) {
            err
        }
    }
}

object FilePickerIntentFactory {
    val VISUAL_MEDIA_MIME_TYPES: List<String> = listOf("image/*", "video/*")

    fun createGetContentIntent(request: ContentPickerRequest): Intent {
        return Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            when (request.mimeTypes.size) {
                0 -> type = "*/*"
                1 -> type = request.mimeTypes.first()
                else -> {
                    type = "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, request.mimeTypes.toTypedArray())
                }
            }
            request.packageName?.trim()?.takeIf { it.isNotEmpty() }?.let(::setPackage)
        }
    }

    fun extractPickedUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val clipUris = buildList {
            val clipData = intent.clipData ?: return@buildList
            for (index in 0 until clipData.itemCount) {
                add(clipData.getItemAt(index)?.uri)
            }
        }
        return deduplicatePickedItems(primaryData = intent.data, clipItems = clipUris)
    }

    internal fun <T> deduplicatePickedItems(primaryData: T?, clipItems: List<T?>): List<T> {
        val result = LinkedHashSet<T>()
        if (primaryData != null) {
            result.add(primaryData)
        }
        for (item in clipItems) {
            if (item != null) {
                result.add(item)
            }
        }
        return result.toList()
    }
}

/**
 * Multi-file `ACTION_GET_CONTENT` contract supporting both system content chooser (`packageName =
 * null`) and direct launch into a user-configured third-party file manager.
 */
class OpenContentDocumentsContract : ActivityResultContract<ContentPickerRequest, List<Uri>>() {
    override fun createIntent(context: Context, input: ContentPickerRequest): Intent {
        return FilePickerIntentFactory.createGetContentIntent(input)
    }

    override fun parseResult(resultCode: Int, intent: Intent?): List<Uri> {
        if (resultCode != Activity.RESULT_OK) return emptyList()
        return FilePickerIntentFactory.extractPickedUris(intent)
    }
}

/**
 * Lazy PackageManager discovery for Settings' Custom File Manager selector.
 *
 * Must only be called off the main thread from Settings UI — never during cold start or Home
 * rendering.
 */
object FilePickerAppDiscovery {
    fun queryInstalledApps(context: Context): List<InstalledFilePickerApp> {
        val pm = context.packageManager
        val probeIntent = FilePickerIntentFactory.createGetContentIntent(ContentPickerRequest())
        val resolved = runCatching { queryActivitiesCompat(pm, probeIntent) }.getOrDefault(emptyList())
        val rawCandidates = buildList {
            for (info in resolved) {
                val activityInfo = info.activityInfo ?: continue
                if (!activityInfo.exported) continue
                val pkg = activityInfo.packageName?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                if (pkg == context.packageName || pkg == ANDROID_FRAMEWORK_PACKAGE) continue
                add(
                    InstalledFilePickerApp(
                        packageName = pkg,
                        label = extractResolvedLabel(pm, info, fallbackPackageName = pkg),
                    ),
                )
            }
        }
        return deduplicateAndSortApps(rawCandidates)
    }

    fun resolveAppLabel(context: Context, packageName: String): String? {
        val trimmed = packageName.trim()
        if (trimmed.isEmpty()) return null
        val pm = context.packageManager
        return runCatching {
            val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(trimmed, PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(trimmed, 0)
            }
            pm.getApplicationLabel(appInfo).toString().trim().takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    /**
     * Resolves an available custom file picker in a single PackageManager query so callers obtain
     * availability and display label atomically, preventing an installed non-picker app from
     * showing a resolved name alongside a missing-picker warning.
     */
    fun resolveAvailableCustomPicker(
        context: Context,
        packageName: String,
    ): InstalledFilePickerApp? {
        val trimmed = packageName.trim()
        val pm = context.packageManager
        val match = findMatchingPickerActivity(pm, trimmed) ?: return null
        return InstalledFilePickerApp(
            packageName = trimmed,
            label = extractResolvedLabel(pm, match, fallbackPackageName = trimmed),
        )
    }

    fun isCustomPickerAvailable(context: Context, packageName: String): Boolean =
        findMatchingPickerActivity(context.packageManager, packageName.trim()) != null

    internal fun pickDisplayLabel(
        appLabel: String?,
        activityLabel: String?,
        packageName: String,
    ): String =
        appLabel?.trim()?.takeIf { it.isNotEmpty() }
            ?: activityLabel?.trim()?.takeIf { it.isNotEmpty() }
            ?: packageName

    internal fun deduplicateAndSortApps(
        candidates: List<InstalledFilePickerApp>,
    ): List<InstalledFilePickerApp> {
        val uniqueByPkg = LinkedHashMap<String, InstalledFilePickerApp>()
        for (app in candidates) {
            if (app.packageName.isNotBlank() && app.packageName !in uniqueByPkg) {
                uniqueByPkg[app.packageName] = app.copy(
                    label = app.label.trim().ifEmpty { app.packageName },
                )
            }
        }
        return uniqueByPkg.values.sortedWith(
            compareBy<InstalledFilePickerApp>(
                { it.label.lowercase() },
                { it.packageName.lowercase() },
            ),
        )
    }

    private const val ANDROID_FRAMEWORK_PACKAGE: String = "android"

    private fun findMatchingPickerActivity(
        pm: PackageManager,
        trimmedPackageName: String,
    ): ResolveInfo? {
        if (!FilePickerPreference.isValidPackageName(trimmedPackageName)) return null
        val probeIntent = FilePickerIntentFactory.createGetContentIntent(
            ContentPickerRequest(packageName = trimmedPackageName),
        )
        val resolved = runCatching { queryActivitiesCompat(pm, probeIntent) }
            .getOrDefault(emptyList())
        return resolved.firstOrNull { info ->
            val activityInfo = info.activityInfo
            activityInfo != null && activityInfo.exported && activityInfo.packageName == trimmedPackageName
        }
    }

    private fun extractResolvedLabel(
        pm: PackageManager,
        info: ResolveInfo,
        fallbackPackageName: String,
    ): String {
        val appLabel = runCatching {
            info.activityInfo?.applicationInfo?.let { pm.getApplicationLabel(it).toString() }
        }.getOrNull()
        val activityLabel = runCatching { info.loadLabel(pm).toString() }.getOrNull()
        return pickDisplayLabel(
            appLabel = appLabel,
            activityLabel = activityLabel,
            packageName = fallbackPackageName,
        )
    }

    private fun queryActivitiesCompat(pm: PackageManager, intent: Intent) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(
                intent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
        }
}
