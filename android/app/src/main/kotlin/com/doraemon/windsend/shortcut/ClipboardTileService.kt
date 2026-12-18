package com.doraemon.windsend.shortcut

import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.TileService
import androidx.core.service.quicksettings.PendingIntentActivityWrapper
import androidx.core.service.quicksettings.TileServiceCompat
import com.doraemon.windsend.WindSendApplication
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.platform.AppLocaleManager
import com.doraemon.windsend.transfer.TransferDirection
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class UploadTileService : ClipboardTileService(TransferDirection.UPLOAD)

class DownloadTileService : ClipboardTileService(TransferDirection.DOWNLOAD)

abstract class ClipboardTileService(private val direction: TransferDirection) : TileService() {
    private val graph get() = (application as WindSendApplication).appGraph
    private var publication: Job? = null

    final override fun onTileAdded() {
        // The user may have edited this tile before adding it to the panel.
        graph.clipboardTiles.refresh(direction)
    }

    final override fun onStartListening() {
        publication?.cancel()
        publication = graph.shortcutScope.launch {
            val appearance = graph.clipboardTiles.load()?.get(direction) ?: return@launch
            graph.settingsStore.awaitHydrated()
            val config = AppLocaleManager.localizedConfiguration(resources.configuration, graph.settings.value.appLanguage)
            val localized = if (config == resources.configuration) resources else createConfigurationContext(config).resources
            val label = appearance.label(localized.getString(direction.clipboardLabel))
            val tile = qsTile ?: return@launch
            tile.label = label
            tile.contentDescription = label
            tile.icon = Icon.createWithResource(this@ClipboardTileService, appearance.preset.icon(direction))
            // System UI can start the focused window even while a dead TileService is waiting to rebind.
            val directLaunch = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                tile.activityLaunchForClick = shortcutActivity().pendingIntent
                tile.activityLaunchForClick != null
            } else {
                false
            }
            tile.updateTile()
            graph.diagnostics.record(
                level = DiagnosticLevel.DEBUG, stage = DiagnosticStage.UI, event = "tiles.published",
                fields = mapOf(
                    "direction" to direction.name, "preset" to appearance.preset.key,
                    "dispatch" to if (directLaunch) "activity" else "service",
                ),
            )
        }
    }

    final override fun onStopListening() {
        publication?.cancel()
        publication = null
    }

    // Older releases and tiles restored without their PendingIntent still deliver onClick.
    final override fun onClick() {
        val locked = isLocked
        graph.diagnostics.record(
            level = DiagnosticLevel.INFO, stage = DiagnosticStage.UI, event = "tiles.service_click",
            opId = graph.diagnostics.nextOperationId(),
            fields = mapOf("direction" to direction.name, "locked" to locked.toString()),
        )
        if (locked) unlockAndRun(::openShortcut) else openShortcut()
    }

    private fun openShortcut() = TileServiceCompat.startActivityAndCollapse(this, shortcutActivity())

    private fun shortcutActivity(): PendingIntentActivityWrapper {
        // The action distinguishes directions. Neither a device nor clipboard data is cached by System UI.
        val intent = ShortcutLaunch.QuickSettings(direction).intent(this)
        return PendingIntentActivityWrapper(this, 0, intent, 0, /* isMutable = */ false)
    }
}
