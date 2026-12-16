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

internal fun Context.shortcutLabel(
    shortcut: ClipboardShortcut,
    deviceName: String?,
    appearance: ShortcutAppearance = ShortcutAppearance.default(shortcut.direction),
): String {
    if (appearance.customName != null) return shortcutLongLabel(shortcut, deviceName, appearance)
    val upload = shortcut.direction == TransferDirection.UPLOAD
    return when (shortcut.target) {
        ShortcutTarget.Automatic -> getString(if (upload) R.string.shortcut_auto_send else R.string.shortcut_auto_get)
        ShortcutTarget.Choose -> getString(if (upload) R.string.shortcut_choose_send else R.string.shortcut_choose_get)
        is ShortcutTarget.Device -> shortcut.direction.deviceLabel(requireNotNull(deviceName))
    }
}

private fun Context.shortcutLongLabel(
    shortcut: ClipboardShortcut,
    deviceName: String?,
    appearance: ShortcutAppearance = ShortcutAppearance.default(shortcut.direction),
): String {
    val action = appearance.label(getString(shortcut.direction.label))
    return when (shortcut.target) {
        ShortcutTarget.Automatic -> getString(R.string.shortcut_auto_label, action)
        ShortcutTarget.Choose -> getString(R.string.shortcut_choose_label, action)
        is ShortcutTarget.Device -> appearance.customName ?: getString(R.string.shortcut_device_label, action, requireNotNull(deviceName))
    }
}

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
                fields = mapOf("errorType" to error.javaClass.simpleName),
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
        currentSoleDeviceId: String?,
        pinned: ShortcutAppearance? = null,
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
            val result = publication.withLock {
                val launcher = manager
                val existing = launcher.pinnedShortcuts.find { it.id == shortcut.id }
                // A stale quick-add or editor must not overwrite another pin or recreate a removed one.
                if (existing?.appearance(shortcut.direction) != pinned) return@withLock PublishResult.REJECTED
                // Editing artwork must never authorize a replacement peer, even for an unbound pin.
                val soleId = if (existing == null) currentSoleDeviceId
                else existing.intent?.getStringExtra(ClipboardShortcut.SOLE_DEVICE)
                val info = build(shortcut, deviceName, appearance, soleId)
                if (existing != null) {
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
        confirmedSoleDeviceId: String?,
    ): ShortcutInfo {
        val label = context.shortcutLabel(shortcut, deviceName, appearance)
        val longLabel = context.shortcutLongLabel(shortcut, deviceName, appearance)
        val bitmap = requireNotNull(icons.render(appearance.background, appearance.artwork))
        val intent = Intent(context, ClipboardShortcutActivity::class.java).apply {
            action = shortcut.id
            if (shortcut.target == ShortcutTarget.Automatic && confirmedSoleDeviceId != null) {
                putExtra(ClipboardShortcut.SOLE_DEVICE, confirmedSoleDeviceId)
            }
            // Each tap owns a fresh transient task. Never clear the user's main app stack.
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        return ShortcutInfo.Builder(context, shortcut.id)
            .setIntent(intent)
            .setShortLabel(label)
            .setLongLabel(longLabel)
            .setIcon(Icon.createWithAdaptiveBitmap(bitmap))
            .setExtras(appearance.extras())
            .build()
    }

    suspend fun rememberSoleDevice(shortcut: ClipboardShortcut, previousId: String?, deviceId: String): Boolean {
        require(shortcut.target == ShortcutTarget.Automatic)
        return readLauncher("shortcut.binding.failed") {
            publication.withLock {
                val launcher = manager
                val info = launcher.pinnedShortcuts.find { it.id == shortcut.id } ?: return@withLock false
                val intent = info.intent ?: return@withLock false
                if (intent.getStringExtra(ClipboardShortcut.SOLE_DEVICE) != previousId) return@withLock false
                // Only the binding changes. Keep custom artwork even if the source photo is unavailable.
                val update = ShortcutInfo.Builder(context, shortcut.id)
                    .setIntent(intent.putExtra(ClipboardShortcut.SOLE_DEVICE, deviceId))
                    .build()
                launcher.updateShortcuts(listOf(update))
            }
        } == true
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
                    val name = when (val target = shortcut.target) {
                        ShortcutTarget.Automatic, ShortcutTarget.Choose -> null
                        is ShortcutTarget.Device -> deviceNames[target.id] ?: return@mapNotNull null
                    }
                    val label = context.shortcutLabel(shortcut, name, style)
                    val longLabel = context.shortcutLongLabel(shortcut, name, style)
                    if (info.shortLabel?.toString() == label && info.longLabel?.toString() == longLabel) {
                        return@mapNotNull null
                    }
                    ShortcutInfo.Builder(context, info.id).setShortLabel(label).setLongLabel(longLabel).build()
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
