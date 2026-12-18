package com.doraemon.windsend.shortcut

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.service.quicksettings.TileService
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.doraemon.windsend.R
import com.doraemon.windsend.WindSendApplication
import com.doraemon.windsend.protocol.RouteAction
import com.doraemon.windsend.transfer.TransferDirection.DOWNLOAD
import com.doraemon.windsend.transfer.TransferDirection.UPLOAD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardTileTest {
    private val send = TileAppearance("Send to PC", TilePreset.CLOUD)
    private val receive = TileAppearance("Get from PC", TilePreset.DEVICE)
    private val both = TileAppearances(send, receive)

    @Test
    fun systemTilesExchangeTextAndPreserveAnOverlappingDownload() = withSystemTiles(TileAppearances(upload = send)) { tiles ->
        val diagnostics = (context.applicationContext as WindSendApplication).appGraph.diagnostics

        suspend fun tap(label: String): String {
            val previous = diagnostics.recentEvents().map { it.opId }.toSet()
            assertTrue(systemTile(label).performAction(AccessibilityNodeInfo.ACTION_CLICK))
            val opId = await("Quick Settings launch for $label") {
                diagnostics.recentEvents().firstOrNull {
                    it.event == "shortcut.resolve" && it.fields["source"] == "quick_settings_tile" && it.opId !in previous
                }?.opId
            }
            // Even a warm tap must pass through onClick. A cached activity token breaks after force-stop.
            val serviceClicks = diagnostics.recentEvents().filter { it.event == "tiles.service_click" && it.opId !in previous }
            assertEquals(listOf(opId), serviceClicks.map { it.opId })
            assertEquals("QUICK_SETTINGS", event(opId, "first_frame.pre_draw").fields["entry"])
            return opId
        }

        val local = "WindSend 手机"
        val remote = "WindSend 电脑"
        copyText(local)
        finished(tap(send.name), "pushed")
        awaitHome()
        assertEquals(local, peer.clipboardText.get())

        // Editing must publish the new label without another pin, tap, or clipboard operation.
        editInstalledTiles(tiles)
        peer.clipboardText.set(remote)
        finished(tap(receive.name), "received", "WRITTEN")
        awaitHome()
        assertEquals(remote, clipboardItem().text.toString())
        assertEquals(1, peer.receivedActions.count { it == RouteAction.PASTE_TEXT })
        assertEquals(1, peer.receivedActions.count { it == RouteAction.COPY })

        val fetch = pausedDownload(start = { tap(receive.name) }) { previous ->
            sendWhileDownloading(previous) { tap(send.name) }
        }
        verifyBackgroundDownload(fetch)
    }

    private suspend fun ShortcutDevice.editInstalledTiles(tiles: ClipboardTiles) {
        val previous = peer.receivedActions.toList()
        val get = systemTile(context.getString(R.string.shortcut_auto_get))
        assertTrue(get.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK))
        enterName("", receive.name)
        clickButton(receive.preset.description)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Reuse the installed tile to exercise the system callback without relying on vendor dialog labels.
            val direction = context.getString(R.string.shortcut_download)
            clickButton(context.getString(R.string.tile_add, direction))
            val feedback = context.getString(R.string.tile_already_added, direction)
            await(feedback) {
                instrumentation.uiAutomation.rootInActiveWindow?.findVisible { it.text?.toString() == feedback }
            }
            awaitName(receive.name)
        }
        assertTrue(systemTile(send.name).performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK))
        awaitName(send.name)
        assertEquals(TileAppearances(upload = send), tiles.load())
        clickButton(R.string.shortcut_save)
        awaitHome()
        assertEquals(both, tiles.load())
        assertEquals(previous, peer.receivedActions.toList())
    }

    @Test
    fun tileIntentDuringInAppEditingPreservesTheDraftAndReturnsToSettings() = withShortcutDevice {
        val tiles = (context.applicationContext as WindSendApplication).appGraph.clipboardTiles
        val original = checkNotNull(tiles.load())
        clickButton(R.string.home_more_options)
        clickButton(R.string.home_menu_settings)
        clickButton(R.string.tile_menu)
        enterName(original.upload.name, send.name)
        // System UI can lose an active tile's publication when tests repeatedly unpin and re-add it.
        // Exercise warm delivery through the manifest without mutating the panel again.
        context.startActivity(
            Intent(TileService.ACTION_QS_TILE_PREFERENCES)
                .setPackage(context.packageName)
                .putExtra(Intent.EXTRA_COMPONENT_NAME, ComponentName(context, DownloadTileService::class.java))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        )
        enterName(original.download.name, receive.name)
        recreateEditor()
        awaitName(receive.name)
        clickButton(send.name)
        awaitName(send.name)
        assertTrue(instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
        awaitHome()
        await("original settings page") {
            instrumentation.uiAutomation.rootInActiveWindow?.findButton(context.getString(R.string.tile_menu))
        }
        assertEquals(original, tiles.load())
    }

    // Exercise the production task flags without changing the system tile layout between cases.
    @Test
    fun sendingTextFromATilePreservesALauncherDownload() = withShortcutDevice {
        val fetch = pausedDownload { previous -> sendWhileDownloading(previous) { launchTile(UPLOAD) } }
        verifyBackgroundDownload(fetch)
    }

    @Test
    fun sendingTextFromATilePreservesTheDownloadTileTransfer() = withShortcutDevice {
        val fetch = pausedDownload(start = { launchTile(DOWNLOAD) }) { previous ->
            sendWhileDownloading(previous) { launchTile(UPLOAD) }
        }
        verifyBackgroundDownload(fetch)
    }

    @Test
    fun launchingAShortcutPreservesTheDownloadTileTransfer() = withShortcutDevice {
        val fetch = pausedDownload(start = { launchTile(DOWNLOAD) }) { previous ->
            sendWhileDownloading(previous) { launch(UPLOAD) }
        }
        verifyBackgroundDownload(fetch)
    }

    @Test
    fun repeatingTheDownloadTileExplainsTheConflictWithoutRestartingTheFile() = withShortcutDevice {
        val fetch = pausedDownload(start = { launchTile(DOWNLOAD) }) { previous ->
            val second = launchTile(DOWNLOAD)
            event(previous, "shortcut.handed_off")
            event(second, "transfer.rejected.device_busy")
            click(ClipboardShortcutActivity::class.java, R.string.common_close, R.string.common_retry, R.string.share_open_app)
            awaitHome()
        }
        verifyBackgroundDownload(fetch)
    }

    private suspend fun ShortcutDevice.sendWhileDownloading(previous: String, pushText: suspend () -> String) {
        val pushes = peer.receivedActions.count { it == RouteAction.PASTE_TEXT }
        val text = "Send during a download"
        copyText(text)
        val push = pushText()
        event(previous, "shortcut.handed_off")
        finished(push, "pushed")
        assertEquals(text, peer.clipboardText.get())
        assertEquals(pushes + 1, peer.receivedActions.count { it == RouteAction.PASTE_TEXT })
    }

    private suspend fun ShortcutDevice.verifyBackgroundDownload(fetch: String) {
        val id = checkNotNull(event(fetch, "shortcut.transfer").fields["transferId"])
        assertEquals(id, event(fetch, "completion.routed").fields["transferId"])
        verifySaved(fetch, fileBytes)
        assertEquals(1, peer.receivedActions.count { it == RouteAction.DOWNLOAD })
        assertEquals(1, events(fetch, "completion.routed").size)
        assertTrue(events(fetch, "shortcut.cancelled").isEmpty())
        assertTrue(events(fetch, "shortcut.finished").isEmpty())
    }

    private suspend fun ShortcutDevice.recreateEditor() {
        suspend fun editor() = withContext(Dispatchers.Main) {
            ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<TilePreferencesActivity>().singleOrNull()
        }
        val original = await("resumed editor") { editor() }
        withContext(Dispatchers.Main) { original.recreate() }
        await("recreated editor") { editor()?.takeUnless { it === original } }
    }

    private suspend fun ShortcutDevice.enterName(from: String, to: String) {
        val input = awaitName(from)
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, to) }
        assertTrue(input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
        awaitName(to)
    }

    private suspend fun ShortcutDevice.clickButton(label: Int) = clickButton(context.getString(label))

    private suspend fun ShortcutDevice.clickButton(label: String) {
        val ui = instrumentation.uiAutomation
        val button = await(label) { ui.rootInActiveWindow?.findButton(label)?.takeIf { it.isEnabled } }
        assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private suspend fun ShortcutDevice.systemTile(label: String): AccessibilityNodeInfo {
        val ui = instrumentation.uiAutomation
        fun expand() = assertTrue(ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS))
        ui.waitForIdle(SHADE_IDLE_MS, ShortcutDevice.TIMEOUT_MS)
        expand()
        return await(label) {
            // Compact tiles can change their content description without replacing the cached accessibility node.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ui.clearCache()
            val root = ui.rootInActiveWindow ?: return@await null
            if (root.packageName != context.packageName) return@await root.findButton(label)

            // A previous long-press collapse can finish after System UI accepts expand(). Only
            // reopen the shade if WindSend still has focus. Never retry the actual tile click.
            delay(SHADE_IDLE_MS)
            if (ui.rootInActiveWindow?.packageName == context.packageName) expand()
            null
        }
    }

    private suspend fun ShortcutDevice.awaitName(name: String) = await("editing $name") {
        instrumentation.uiAutomation.rootInActiveWindow?.findVisible { it.isEditable && it.text?.toString().orEmpty() == name }
    }

    private fun withSystemTiles(
        initial: TileAppearances,
        test: suspend ShortcutDevice.(ClipboardTiles) -> Unit,
    ) = withShortcutDevice {
        val ui = instrumentation.uiAutomation
        val tiles = (context.applicationContext as WindSendApplication).appGraph.clipboardTiles
        val original = checkNotNull(tiles.load())
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command))
            .bufferedReader().use { it.readText().trim() }

        // Only change the disposable emulator's layout for the duration of this test.
        val existing = shell("settings get secure sysui_qs_tiles").split(',')
        val added = listOf(UploadTileService::class.java, DownloadTileService::class.java)
            .map { ComponentName(context, it).flattenToShortString() }
            .filterNot { "custom($it)" in existing }
        try {
            // The first appearance must also apply to a tile that hasn't been added yet.
            assertTrue(tiles.save(initial))
            added.forEach { shell("cmd statusbar add-tile $it") }
            test(tiles)
        } finally {
            shell("cmd statusbar collapse")
            added.forEach { shell("cmd statusbar remove-tile $it") }
            assertTrue(tiles.save(original))
        }
    }

    // System UI exposes compact tiles as icons and expanded tiles as text inside the button.
    private fun AccessibilityNodeInfo.findButton(label: String): AccessibilityNodeInfo? {
        val match = findVisible { it.text?.toString() == label || it.contentDescription?.toString() == label }
        return generateSequence(match) { it.parent }.firstOrNull { it.isClickable }
    }

    private fun AccessibilityNodeInfo.findVisible(matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (isVisibleToUser && matches(this)) return this
        return (0 until childCount).firstNotNullOfOrNull { getChild(it)?.findVisible(matches) }
    }

    private companion object {
        const val SHADE_IDLE_MS = 400L
    }
}
