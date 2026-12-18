package com.doraemon.windsend.shortcut

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.TileService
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
        val tile = qsTile ?: return
        // System UI can retain a canceled launch token after a force-stop. Clear it before
        // loading appearance so even a failed or canceled refresh restores onClick dispatch.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && tile.activityLaunchForClick != null) {
            tile.activityLaunchForClick = null
            tile.updateTile()
            graph.diagnostics.record(
                level = DiagnosticLevel.INFO, stage = DiagnosticStage.UI, event = "tiles.cached_launch_cleared",
                fields = mapOf("direction" to direction.name),
            )
        }
        publication = graph.shortcutScope.launch {
            val appearance = graph.clipboardTiles.load()?.get(direction) ?: return@launch
            graph.settingsStore.awaitHydrated()
            val config = AppLocaleManager.localizedConfiguration(resources.configuration, graph.settings.value.appLanguage)
            val localized = if (config == resources.configuration) resources else createConfigurationContext(config).resources
            val label = appearance.label(localized.getString(direction.clipboardLabel))
            tile.label = label
            tile.contentDescription = label
            tile.icon = Icon.createWithResource(this@ClipboardTileService, appearance.preset.icon(direction))
            tile.updateTile()
            graph.diagnostics.record(
                level = DiagnosticLevel.DEBUG, stage = DiagnosticStage.UI, event = "tiles.published",
                fields = mapOf("direction" to direction.name, "preset" to appearance.preset.key),
            )
        }
    }

    final override fun onStopListening() {
        publication?.cancel()
        publication = null
    }

    final override fun onClick() {
        val locked = isLocked
        val click = ShortcutLaunch.TileClick(direction, graph.diagnostics.nextOperationId())
        graph.diagnostics.record(
            level = DiagnosticLevel.INFO, stage = DiagnosticStage.UI, event = "tiles.service_click",
            opId = click.clickOpId,
            fields = mapOf("direction" to direction.name, "locked" to locked.toString()),
        )
        fun openShortcut() = TileServiceCompat.startActivityAndCollapse(this, click.activity(this))
        if (locked) unlockAndRun(::openShortcut) else openShortcut()
    }
}

// Each active tile has its own System UI cache. After an update an unbound tile can
// consume the first tap with the previous build's launch token before onStartListening.
class TilePackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val graph = (context.applicationContext as WindSendApplication).appGraph
        val opId = graph.diagnostics.nextOperationId()
        graph.diagnostics.record(
            level = DiagnosticLevel.INFO, stage = DiagnosticStage.UI, event = "tiles.package_replaced", opId = opId,
        )
        graph.clipboardTiles.refreshAll(opId)
    }
}
