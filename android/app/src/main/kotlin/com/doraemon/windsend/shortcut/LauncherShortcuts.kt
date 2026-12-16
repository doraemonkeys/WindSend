package com.doraemon.windsend.shortcut

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import com.doraemon.windsend.R
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.platform.shortcutIcon
import com.doraemon.windsend.transfer.TransferDirection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val TransferDirection.glyph: Int
    get() = if (this == TransferDirection.UPLOAD) R.drawable.ic_arrow_upward else R.drawable.ic_arrow_downward

internal val TransferDirection.label: Int
    get() = if (this == TransferDirection.UPLOAD) R.string.shortcut_upload else R.string.shortcut_download

private const val UPLOAD_COLOR = 0xFF355AC5.toInt()
private const val DOWNLOAD_COLOR = 0xFF00796B.toInt()
internal val TransferDirection.iconColor: Int
    get() = if (this == TransferDirection.UPLOAD) UPLOAD_COLOR else DOWNLOAD_COLOR

internal fun requestPin(
    context: Context,
    shortcut: ClipboardShortcut,
    deviceName: String?,
    diagnostics: DiagnosticRecorder,
): Boolean {
    val direction = shortcut.direction
    val trace = diagnostics.startOperation(
        stage = DiagnosticStage.UI,
        event = "shortcut.pin.request",
        deviceId = (shortcut.target as? ShortcutTarget.Device)?.id,
        fields = mapOf("direction" to direction.name),
    )
    return try {
        val manager = context.getSystemService(ShortcutManager::class.java)
        val label = context.shortcutLabel(direction, deviceName)
        val icon = context.shortcutIcon(direction.glyph, direction.iconColor, android.graphics.Color.WHITE)
        val intent = Intent(context, ClipboardShortcutActivity::class.java).apply {
            this.action = shortcut.id
            // Each tap owns a fresh transient task. Never clear the user's main app stack.
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        val info = ShortcutInfo.Builder(context, shortcut.id)
            .setIntent(intent)
            .setShortLabel(label)
            .setLongLabel(label)
            .setIcon(icon.toIcon(context))
            .build()
        val accepted = manager != null && manager.isRequestPinShortcutSupported && manager.requestPinShortcut(info, null)
        trace.complete(if (accepted) "shortcut.pin.submitted" else "shortcut.pin.unsupported")
        accepted
    } catch (error: RuntimeException) {
        trace.fail(
            DiagnosticErrorKind.UNKNOWN, "shortcut.pin.failed",
            fields = mapOf("errorType" to error.javaClass.simpleName),
        )
        false
    }
}

private fun Context.shortcutLabel(direction: TransferDirection, deviceName: String?): String {
    val action = getString(direction.label)
    return if (deviceName == null) action else getString(R.string.shortcut_device_label, action, deviceName)
}

// Pinned shortcuts outlive the dialog. Refresh only our labels on rename or language change,
// without re-pinning deleted peers, changing their intents, or touching Direct Share targets.
internal suspend fun refreshShortcutLabels(
    context: Context,
    deviceNames: Map<String, String>,
    diagnostics: DiagnosticRecorder,
) = withContext(Dispatchers.IO) {
    val manager = context.getSystemService(ShortcutManager::class.java) ?: return@withContext
    try {
        val updates = manager.pinnedShortcuts.mapNotNull { info ->
            val shortcut = ClipboardShortcut.parse(info.id) ?: return@mapNotNull null
            val name = when (val target = shortcut.target) {
                ShortcutTarget.Automatic -> null
                is ShortcutTarget.Device -> deviceNames[target.id] ?: return@mapNotNull null
            }
            val label = context.shortcutLabel(shortcut.direction, name)
            if (info.shortLabel?.toString() == label) return@mapNotNull null
            ShortcutInfo.Builder(context, info.id).setShortLabel(label).setLongLabel(label).build()
        }
        if (updates.isEmpty()) return@withContext
        val accepted = manager.updateShortcuts(updates)
        diagnostics.record(
            level = if (accepted) DiagnosticLevel.DEBUG else DiagnosticLevel.WARN,
            stage = DiagnosticStage.UI,
            event = "shortcut.labels.refresh",
            fields = mapOf("count" to updates.size.toString(), "accepted" to accepted.toString()),
        )
    } catch (error: RuntimeException) {
        diagnostics.record(
            level = DiagnosticLevel.WARN,
            stage = DiagnosticStage.UI,
            event = "shortcut.labels.failed",
            fields = mapOf("errorType" to error.javaClass.simpleName),
        )
    }
}
