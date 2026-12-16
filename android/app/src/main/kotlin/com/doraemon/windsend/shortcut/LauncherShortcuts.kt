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

internal fun Context.defaultShortcutLabel(direction: TransferDirection, deviceName: String?): String {
    val action = getString(direction.label)
    return if (deviceName == null) action else getString(R.string.shortcut_device_label, action, deviceName)
}

internal class LauncherShortcuts(
    private val context: Context,
    private val diagnostics: DiagnosticRecorder,
) {
    private val manager get() = requireNotNull(context.getSystemService(ShortcutManager::class.java))
    private val icons = ShortcutIcons(context)
    // A rename must not overwrite a custom label being saved in the editor.
    private val publication = Mutex()

    // Picker permissions, cached files and launcher availability can all change between
    // screens. A failed lookup must not be mistaken for an empty set of pinned shortcuts.
    private suspend fun <T> readForEditor(event: String, read: suspend () -> T): T? = withContext(Dispatchers.IO) {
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
                fields = mapOf("errorType" to error.javaClass.simpleName),
            )
            null
        }
    }

    suspend fun load() = readForEditor("shortcut.load.failed") {
        publication.withLock {
            manager.pinnedShortcuts.mapNotNull { info ->
                val shortcut = ClipboardShortcut.parse(info.id) ?: return@mapNotNull null
                shortcut to info.appearance(shortcut.direction)
            }.toMap()
        }
    }

    suspend fun importPhoto(uri: Uri) = readForEditor("shortcut.import.failed") { icons.importPhoto(uri) }

    suspend fun preview(background: Int, artwork: ShortcutArtwork) = readForEditor("shortcut.preview.failed") {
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
                fields = mapOf("errorType" to error.javaClass.simpleName),
            )
            PublishResult.REJECTED
        }
    }

    private fun build(
        shortcut: ClipboardShortcut,
        deviceName: String?,
        appearance: ShortcutAppearance,
    ): ShortcutInfo {
        val label = appearance.label(context.defaultShortcutLabel(shortcut.direction, deviceName))
        val bitmap = requireNotNull(icons.render(appearance.background, appearance.artwork))
        val intent = Intent(context, ClipboardShortcutActivity::class.java).apply {
            action = shortcut.id
            // Each tap owns a fresh transient task. Never clear the user's main app stack.
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        return ShortcutInfo.Builder(context, shortcut.id)
            .setIntent(intent)
            .setShortLabel(label)
            .setLongLabel(label)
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
                    if (style.customName != null) return@mapNotNull null
                    val name = when (val target = shortcut.target) {
                        ShortcutTarget.Automatic -> null
                        is ShortcutTarget.Device -> deviceNames[target.id] ?: return@mapNotNull null
                    }
                    val label = context.defaultShortcutLabel(shortcut.direction, name)
                    if (info.shortLabel?.toString() == label) return@mapNotNull null
                    ShortcutInfo.Builder(context, info.id).setShortLabel(label).setLongLabel(label).build()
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
                fields = mapOf("errorType" to error.javaClass.simpleName),
            )
        }
    }
}
