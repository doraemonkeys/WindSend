package com.doraemon.windsend.shortcut

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.os.Build
import android.os.ParcelFileDescriptor
import android.view.accessibility.AccessibilityNodeInfo
import com.doraemon.windsend.WindSendApplication
import com.doraemon.windsend.protocol.RouteAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardTileTest {
    @Test
    fun systemTilesTransferTheClipboardOnceInEachDirection() = withShortcutDevice {
        val ui = instrumentation.uiAutomation
        val graph = (context.applicationContext as WindSendApplication).appGraph
        val diagnostics = graph.diagnostics
        val tiles = graph.clipboardTiles
        val original = checkNotNull(tiles.load())

        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command))
            .bufferedReader().use { it.readText().trim() }

        suspend fun tap(label: String): String {
            val previous = diagnostics.recentEvents().map { it.opId }.toSet()
            assertTrue(ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS))
            val tile = await(label) { ui.rootInActiveWindow?.findTile(label) }
            assertTrue(tile.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            val opId = await("Quick Settings launch for $label") {
                diagnostics.recentEvents().firstOrNull {
                    it.event == "shortcut.resolve" && it.fields["source"] == "quick_settings_tile" && it.opId !in previous
                }?.opId
            }
            // A warm service can hide a regression back to waiting for a rebind on every cold tap.
            val usedService = diagnostics.recentEvents().any { it.event == "tiles.service_click" && it.opId !in previous }
            assertEquals("Dispatch for $label", Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE, usedService)
            return opId
        }

        // Only change the disposable emulator's layout for the duration of this test.
        val existing = shell("settings get secure sysui_qs_tiles").split(',')
        val added = listOf(UploadTileService::class.java, DownloadTileService::class.java)
            .map { ComponentName(context, it).flattenToShortString() }
            .filterNot { "custom($it)" in existing }
        try {
            // The first appearance must also apply to a tile that hasn't been added yet.
            val send = TileAppearance("Send to PC", TilePreset.CLOUD)
            val receive = TileAppearance("Get from PC", TilePreset.DEVICE)
            val styles = TileAppearances(upload = send)
            assertTrue(tiles.save(styles))
            added.forEach { shell("cmd statusbar add-tile $it") }
            val local = "WindSend 手机"
            val remote = "WindSend 电脑"
            copyText(local)
            finished(tap(send.name), "pushed")
            awaitHome()
            assertEquals(local, peer.clipboardText.get())

            // Updating a live tile must not require another pin or a tap with its previous label.
            val updated = styles.copy(download = receive)
            assertTrue(tiles.save(updated))
            assertEquals(updated, tiles.load())
            peer.clipboardText.set(remote)
            finished(tap(receive.name), "received", "WRITTEN")
            awaitHome()
            assertEquals(remote, clipboardItem().text.toString())
            assertEquals(1, peer.receivedActions.count { it == RouteAction.PASTE_TEXT })
            assertEquals(1, peer.receivedActions.count { it == RouteAction.COPY })
        } finally {
            shell("cmd statusbar collapse")
            added.forEach { shell("cmd statusbar remove-tile $it") }
            assertTrue(tiles.save(original))
        }
    }

    // System UI exposes compact tiles as icons and expanded tiles as text inside the button.
    private fun AccessibilityNodeInfo.findTile(label: String): AccessibilityNodeInfo? {
        if (isVisibleToUser && (text?.toString() == label || contentDescription?.toString() == label)) {
            return generateSequence(this) { it.parent }.firstOrNull { it.isClickable }
        }
        return (0 until childCount).firstNotNullOfOrNull { getChild(it)?.findTile(label) }
    }
}
