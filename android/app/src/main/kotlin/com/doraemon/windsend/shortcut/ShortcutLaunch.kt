package com.doraemon.windsend.shortcut

import android.content.Context
import android.content.Intent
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
    class QuickSettings(direction: TransferDirection) :
        ShortcutLaunch(ClipboardShortcut(direction, ShortcutTarget.Automatic), EntryPoint.QUICK_SETTINGS, "quick_settings_tile")

    fun intent(context: Context) = Intent(context, ClipboardShortcutActivity::class.java).apply {
        action = shortcut.id
        if (this@ShortcutLaunch is QuickSettings) addCategory(TILE_CATEGORY)
        // The shortcut has its own task affinity. A new tap must never clear the main app stack.
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
    }

    companion object {
        private const val TILE_CATEGORY = "com.doraemon.windsend.category.QUICK_SETTINGS"

        fun parse(intent: Intent): ShortcutLaunch? {
            val shortcut = ClipboardShortcut.parse(intent.action) ?: return null
            if (!intent.hasCategory(TILE_CATEGORY)) return Launcher(shortcut)
            if (shortcut.target != ShortcutTarget.Automatic) return null
            return QuickSettings(shortcut.direction)
        }
    }
}
