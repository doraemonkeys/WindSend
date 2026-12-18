package com.doraemon.windsend.shortcut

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
    sealed class QuickSettings(direction: TransferDirection, val dispatch: String) :
        ShortcutLaunch(ClipboardShortcut(direction, ShortcutTarget.Automatic), EntryPoint.QUICK_SETTINGS, "quick_settings_tile") {
        fun activity(context: Context) = PendingIntentActivityWrapper(context, 0, intent(context), 0, /* isMutable = */ false)

        companion object {
            const val ACTIVITY = "activity"
            const val SERVICE = "service"
        }
    }

    class DirectTile(direction: TransferDirection) : QuickSettings(direction, QuickSettings.ACTIVITY)
    class ServiceTile(direction: TransferDirection, val clickOpId: String) : QuickSettings(direction, QuickSettings.SERVICE)

    fun intent(context: Context) = Intent(context, ClipboardShortcutActivity::class.java).apply {
        action = shortcut.id
        if (this@ShortcutLaunch is QuickSettings) addCategory(TILE_CATEGORY)
        // PendingIntent matching ignores extras. Each service click needs its own identity,
        // while System UI must be able to reuse the direct tile across taps and process death.
        if (this@ShortcutLaunch is ServiceTile) data = Uri.fromParts(CLICK_SCHEME, clickOpId, null)
        // The shortcut has its own task affinity. A new tap must never clear the main app stack.
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
    }

    companion object {
        private const val TILE_CATEGORY = "com.doraemon.windsend.category.QUICK_SETTINGS"
        private const val CLICK_SCHEME = "windsend-tile-click"

        fun parse(intent: Intent): ShortcutLaunch? {
            val shortcut = ClipboardShortcut.parse(intent.action) ?: return null
            if (!intent.hasCategory(TILE_CATEGORY)) return Launcher(shortcut)
            if (shortcut.target != ShortcutTarget.Automatic) return null
            val click = intent.data?.takeIf { it.scheme == CLICK_SCHEME }?.schemeSpecificPart
            return if (click.isNullOrBlank()) DirectTile(shortcut.direction) else ServiceTile(shortcut.direction, click)
        }
    }
}
