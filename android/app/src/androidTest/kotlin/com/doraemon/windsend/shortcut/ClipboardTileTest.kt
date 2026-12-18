package com.doraemon.windsend.shortcut

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.doraemon.windsend.R
import com.doraemon.windsend.WindSendApplication
import com.doraemon.windsend.protocol.RouteAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardTileTest {
    private val send = TileAppearance("Send to PC", TilePreset.CLOUD)
    private val receive = TileAppearance("Get from PC", TilePreset.DEVICE)
    private val both = TileAppearances(send, receive)

    @Test
    fun systemTilesTransferTheClipboardOnceInEachDirection() = withSystemTiles(TileAppearances(upload = send)) { tiles ->
        val diagnostics = (context.applicationContext as WindSendApplication).appGraph.diagnostics

        suspend fun tap(label: String): String {
            val previous = diagnostics.recentEvents().map { it.opId }.toSet()
            assertTrue(systemTile(label).performAction(AccessibilityNodeInfo.ACTION_CLICK))
            val opId = await("Quick Settings launch for $label") {
                diagnostics.recentEvents().firstOrNull {
                    it.event == "shortcut.resolve" && it.fields["source"] == "quick_settings_tile" && it.opId !in previous
                }?.opId
            }
            // A warm service can hide a regression back to waiting for a rebind on every cold tap.
            val serviceClicks = diagnostics.recentEvents().filter { it.event == "tiles.service_click" && it.opId !in previous }
            val direct = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
            assertEquals(if (direct) emptyList() else listOf(opId), serviceClicks.map { it.opId })
            assertEquals(if (direct) "activity" else "service", event(opId, "shortcut.resolve").fields["dispatch"])
            assertEquals("QUICK_SETTINGS", event(opId, "first_frame.pre_draw").fields["entry"])
            return opId
        }

        val local = "WindSend 手机"
        val remote = "WindSend 电脑"
        copyText(local)
        finished(tap(send.name), "pushed")
        awaitHome()
        assertEquals(local, peer.clipboardText.get())

        // Updating a live tile must not require another pin or a tap with its previous label.
        assertTrue(tiles.save(both))
        assertEquals(both, tiles.load())
        peer.clipboardText.set(remote)
        finished(tap(receive.name), "received", "WRITTEN")
        awaitHome()
        assertEquals(remote, clipboardItem().text.toString())
        assertEquals(1, peer.receivedActions.count { it == RouteAction.PASTE_TEXT })
        assertEquals(1, peer.receivedActions.count { it == RouteAction.COPY })
    }

    @Test
    fun longPressEditsTheChosenTileWithoutSending() = withSystemTiles(TileAppearances()) { tiles ->
        val previous = peer.receivedActions.toList()
        longPress(R.string.shortcut_auto_get)
        enterName(receive.name)
        longPress(R.string.shortcut_auto_send)
        enterName(send.name)
        assertEquals(TileAppearances(), tiles.load())
        clickButton(R.string.shortcut_save)
        awaitHome()
        assertEquals(TileAppearances(TileAppearance(send.name), TileAppearance(receive.name)), tiles.load())
        assertEquals(previous, peer.receivedActions.toList())
    }

    @Test
    fun longPressDuringInAppEditingPreservesTheDraftAndReturnsToSettings() = withSystemTiles(TileAppearances()) { tiles ->
        clickButton(R.string.home_more_options)
        clickButton(R.string.home_menu_settings)
        clickButton(R.string.tile_menu)
        enterName(send.name)
        longPress(R.string.shortcut_auto_get)
        enterName(receive.name)
        recreateEditor()
        awaitName(receive.name)
        clickButton(send.name)
        awaitName(send.name)
        assertTrue(instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
        awaitHome()
        await("original settings page") {
            instrumentation.uiAutomation.rootInActiveWindow?.findButton(context.getString(R.string.tile_menu))
        }
        assertEquals(TileAppearances(), tiles.load())
    }

    private suspend fun ShortcutDevice.longPress(label: Int) {
        assertTrue(systemTile(context.getString(label)).performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK))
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

    private suspend fun ShortcutDevice.enterName(to: String) {
        val input = awaitName("")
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
        // WindSend regains focus before System UI finishes collapsing the previous shade.
        ui.waitForIdle(SHADE_IDLE_MS, ShortcutDevice.TIMEOUT_MS)
        assertTrue(ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS))
        return await(label) {
            // The open editor also contains clickable previews with the exact same labels.
            ui.rootInActiveWindow?.takeUnless { it.packageName == context.packageName }?.findButton(label)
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
