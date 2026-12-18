package com.doraemon.windsend.shortcut

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.service.quicksettings.PendingIntentActivityWrapper
import com.doraemon.windsend.runtime.EntryPoint
import com.doraemon.windsend.transfer.TransferDirection

internal sealed class ShortcutLaunch(
    val shortcut: ClipboardShortcut,
    val entryPoint: EntryPoint,
    val requestKind: String,
) {
    class Launcher(shortcut: ClipboardShortcut) :
        ShortcutLaunch(shortcut, EntryPoint.SHORTCUT, "launcher_shortcut")

    // A system tile has no pinned device. Resolve the current device list after gaining focus.
    class TileClick(direction: TransferDirection, val clickOpId: String) :
        ShortcutLaunch(ClipboardShortcut(direction, ShortcutTarget.Automatic), EntryPoint.QUICK_SETTINGS, "quick_settings_tile") {
        init { require(clickOpId.isNotBlank()) }

        fun activity(context: Context) = PendingIntentActivityWrapper(
            context, 0, intent(context), PendingIntent.FLAG_ONE_SHOT, /* isMutable = */ false,
        )
    }

    fun intent(context: Context) = Intent(context, ClipboardShortcutActivity::class.java).apply {
        action = shortcut.id
        if (this@ShortcutLaunch is TileClick) {
            addCategory(TILE_CATEGORY)
            // PendingIntent matching ignores extras. Concurrent taps must keep distinct operation IDs.
            data = Uri.fromParts(CLICK_SCHEME, clickOpId, null)
        }
        // The shortcut has its own task affinity. A new tap must never clear the main app stack.
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
    }

    companion object {
        private const val TILE_CATEGORY = "com.doraemon.windsend.category.QUICK_SETTINGS"
        private const val CLICK_SCHEME = "windsend-tile-click"

        fun parse(intent: Intent): ShortcutLaunch? {
            val shortcut = ClipboardShortcut.parse(intent.action) ?: return null
            if (!intent.hasCategory(TILE_CATEGORY)) {
                if (intent.data != null) return null
                return Launcher(shortcut)
            }
            if (shortcut.target != ShortcutTarget.Automatic) return null
            val click = intent.data?.takeIf { it.scheme == CLICK_SCHEME }?.schemeSpecificPart
            if (click.isNullOrBlank()) return null
            return TileClick(shortcut.direction, click)
        }
    }
}
