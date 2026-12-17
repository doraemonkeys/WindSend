package com.doraemon.windsend.shortcut

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.PersistableBundle
import com.doraemon.windsend.R
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.putFailureDetails
import com.doraemon.windsend.transfer.TransferDirection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class PublishResult { REQUESTED, UPDATED, REJECTED }

private const val CUSTOM_NAME = "customName"
private const val BACKGROUND = "background"
private const val ARTWORK = "artwork"

private fun ShortcutAppearance.extras() = PersistableBundle().also {
    it.putString(CUSTOM_NAME, customName.orEmpty())
    it.putString(BACKGROUND, background.rgbHex())
    it.putString(ARTWORK, artwork.key)
}

private fun ShortcutInfo.appearance(direction: TransferDirection) = ShortcutAppearance.restore(
    direction, extras?.getString(CUSTOM_NAME), extras?.getString(BACKGROUND), extras?.getString(ARTWORK),
)

internal data class ResolvedShortcutLabels(val shortLabel: String, val longLabel: String)

internal fun resolveShortcutLabels(
    shortcut: ClipboardShortcut,
    deviceName: String?,
    appearance: ShortcutAppearance,
    directionLabel: String,
    autoLongLabel: String,
    deviceLongLabel: (String, String) -> String,
): ResolvedShortcutLabels {
    appearance.customName?.let { return ResolvedShortcutLabels(it, it) }
    return when (shortcut.target) {
        ShortcutTarget.Automatic -> ResolvedShortcutLabels(directionLabel, autoLongLabel)
        is ShortcutTarget.Device -> {
            val name = requireNotNull(deviceName)
            ResolvedShortcutLabels(shortcut.direction.deviceLabel(name), deviceLongLabel(directionLabel, name))
        }
    }
}

internal fun Context.shortcutLabels(
    shortcut: ClipboardShortcut,
    deviceName: String?,
    appearance: ShortcutAppearance = ShortcutAppearance.default(shortcut.direction),
): ResolvedShortcutLabels {
    val upload = shortcut.direction == TransferDirection.UPLOAD
    return resolveShortcutLabels(
        shortcut = shortcut,
        deviceName = deviceName,
        appearance = appearance,
        directionLabel = getString(shortcut.direction.label),
        autoLongLabel = getString(if (upload) R.string.shortcut_auto_send else R.string.shortcut_auto_get),
        deviceLongLabel = { action, name -> getString(R.string.shortcut_device_label, action, name) },
    )
}

internal fun resolveShortcutLabelUpdate(
    shortcut: ClipboardShortcut,
    appearance: ShortcutAppearance,
    currentShortLabel: String?,
    currentLongLabel: String?,
    deviceNames: Map<String, String>,
    resolveLabels: (ClipboardShortcut, String?, ShortcutAppearance) -> ResolvedShortcutLabels,
): ResolvedShortcutLabels? {
    // Custom names do not depend on peer names, so stale prefixed labels from older builds
    // self-heal on startup even if the peer was renamed or removed.
    val deviceName = if (appearance.customName != null) null else when (val target = shortcut.target) {
        ShortcutTarget.Automatic -> null
        is ShortcutTarget.Device -> deviceNames[target.id] ?: return null
    }
    val expected = resolveLabels(shortcut, deviceName, appearance)
    return expected.takeIf { currentShortLabel != it.shortLabel || currentLongLabel != it.longLabel }
}

internal fun Context.shortcutLabel(
    shortcut: ClipboardShortcut,
    deviceName: String?,
    appearance: ShortcutAppearance = ShortcutAppearance.default(shortcut.direction),
): String = shortcutLabels(shortcut, deviceName, appearance).shortLabel

internal class LauncherShortcuts(
    private val context: Context,
    private val diagnostics: DiagnosticRecorder,
) {
    private val manager get() = requireNotNull(context.getSystemService(ShortcutManager::class.java))
    private val icons = ShortcutIcons(context)
    // The editor and a launcher tap can live in different tasks. Serialize partial
    // intent updates with full icon edits so neither restores a stale binding.
    private companion object {
        val publication = Mutex()
    }

    // Picker permissions, cached files and launcher availability can all change between
    // screens. A failed lookup must not be mistaken for an empty set of pinned shortcuts.
    private suspend fun <T> readLauncher(event: String, read: suspend () -> T): T? = withContext(Dispatchers.IO) {
        try {
            read()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            diagnostics.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.UI,
                event = event,
                opId = diagnostics.nextOperationId(),
                fields = buildMap { putFailureDetails(error) },
            )
            null
        }
    }

    suspend fun load() = readLauncher("shortcut.load.failed") {
        publication.withLock {
            manager.pinnedShortcuts.mapNotNull { info ->
                val shortcut = ClipboardShortcut.parse(info.id) ?: return@mapNotNull null
                shortcut to info.appearance(shortcut.direction)
            }.toMap()
        }
    }

    suspend fun importPhoto(uri: Uri) = readLauncher("shortcut.import.failed") { icons.importPhoto(uri) }

    suspend fun preview(background: Int, artwork: ShortcutArtwork) = readLauncher("shortcut.preview.failed") {
        requireNotNull(icons.render(background, artwork))
    }

    suspend fun publish(
        shortcut: ClipboardShortcut,
        deviceName: String?,
        appearance: ShortcutAppearance,
    ): PublishResult = withContext(Dispatchers.IO) {
        val trace = diagnostics.startOperation(
            stage = DiagnosticStage.UI,
            event = "shortcut.publish.start",
            deviceId = (shortcut.target as? ShortcutTarget.Device)?.id,
            fields = mapOf(
                "direction" to shortcut.direction.name,
                "customName" to (appearance.customName != null).toString(),
                "photo" to (appearance.artwork is ShortcutArtwork.Photo).toString(),
            ),
        )
        try {
            val info = build(shortcut, deviceName, appearance)
            val result = publication.withLock {
                val launcher = manager
                // Re-read at save time. The launcher may have removed the shortcut during editing.
                if (launcher.pinnedShortcuts.any { it.id == info.id }) {
                    if (launcher.updateShortcuts(listOf(info))) PublishResult.UPDATED else PublishResult.REJECTED
                } else if (launcher.isRequestPinShortcutSupported && launcher.requestPinShortcut(info, null)) {
                    PublishResult.REQUESTED
                } else PublishResult.REJECTED
            }
            trace.complete("shortcut.publish.result", mapOf("result" to result.name))
            result
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: RuntimeException) {
            trace.fail(
                DiagnosticErrorKind.UNKNOWN, "shortcut.publish.failed",
                throwable = error,
            )
            PublishResult.REJECTED
        }
    }

    private fun build(
        shortcut: ClipboardShortcut,
        deviceName: String?,
        appearance: ShortcutAppearance,
    ): ShortcutInfo {
        val labels = context.shortcutLabels(shortcut, deviceName, appearance)
        val bitmap = requireNotNull(icons.render(appearance.background, appearance.artwork))
        val intent = Intent(context, ClipboardShortcutActivity::class.java).apply {
            action = shortcut.id
            // Each tap owns a fresh transient task. Never clear the user's main app stack.
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        return ShortcutInfo.Builder(context, shortcut.id)
            .setIntent(intent)
            .setShortLabel(labels.shortLabel)
            .setLongLabel(labels.longLabel)
            .setIcon(Icon.createWithAdaptiveBitmap(bitmap))
            .setExtras(appearance.extras())
            .build()
    }

    suspend fun refreshLabels(deviceNames: Map<String, String>) = withContext(Dispatchers.IO) {
        try {
            publication.withLock {
                val launcher = manager
                val used = mutableListOf<ShortcutArtwork>()
                val updates = launcher.pinnedShortcuts.mapNotNull { info ->
                    val shortcut = ClipboardShortcut.parse(info.id) ?: return@mapNotNull null
                    val style = info.appearance(shortcut.direction)
                    used += style.artwork
                    val labels = resolveShortcutLabelUpdate(
                        shortcut = shortcut,
                        appearance = style,
                        currentShortLabel = info.shortLabel?.toString(),
                        currentLongLabel = info.longLabel?.toString(),
                        deviceNames = deviceNames,
                        resolveLabels = context::shortcutLabels,
                    ) ?: return@mapNotNull null
                    ShortcutInfo.Builder(context, info.id)
                        .setShortLabel(labels.shortLabel)
                        .setLongLabel(labels.longLabel)
                        .build()
                }
                icons.prune(used)
                if (updates.isEmpty()) return@withLock
                val accepted = launcher.updateShortcuts(updates)
                diagnostics.record(
                    level = if (accepted) DiagnosticLevel.DEBUG else DiagnosticLevel.WARN,
                    stage = DiagnosticStage.UI,
                    event = "shortcut.labels.refresh",
                    fields = mapOf("count" to updates.size.toString(), "accepted" to accepted.toString()),
                )
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: RuntimeException) {
            diagnostics.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.UI,
                event = "shortcut.labels.failed",
                fields = buildMap { putFailureDetails(error) },
            )
        }
    }
}
