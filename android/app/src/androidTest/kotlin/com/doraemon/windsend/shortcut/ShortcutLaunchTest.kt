package com.doraemon.windsend.shortcut

import android.app.PendingIntent
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import com.doraemon.windsend.protocol.RouteAction
import com.doraemon.windsend.transfer.TransferDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ShortcutLaunchTest {
    @Test
    fun incompleteTileIntentsCannotTriggerAutomaticTransfers() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val click = ShortcutLaunch.TileClick(TransferDirection.UPLOAD, "click")
        assertNull(ShortcutLaunch.parse(click.intent(context).setData(null)))
        assertNull(ShortcutLaunch.parse(click.intent(context).setData(Uri.parse("other:click"))))
        val missingCategory = click.intent(context)
        missingCategory.removeCategory(checkNotNull(missingCategory.categories).single())
        assertNull(ShortcutLaunch.parse(missingCategory))
        assertNull(ShortcutLaunch.parse(click.intent(context).apply { action = "${click.shortcut.id}:device" }))
    }

    @Test
    fun pendingTileClicksAreIndependentAndCannotBeReplayed() = withShortcutDevice {
        val direction = TransferDirection.UPLOAD
        // Keep both tokens alive before either fires. A shared PendingIntent would reuse or overwrite the first ID.
        val clicks = listOf("first-click", "second-click").associateWith { id ->
            checkNotNull(ShortcutLaunch.TileClick(direction, id).activity(context).pendingIntent)
        }
        assertEquals(2, clicks.values.distinct().size)
        for ((id, pendingIntent) in clicks) {
            copyText("Send $id")
            pendingIntent.send()
            assertEquals("quick_settings_tile", event(id, "shortcut.resolve").fields["source"])
            assertEquals("QUICK_SETTINGS", event(id, "first_frame.pre_draw").fields["entry"])
            finished(id, "pushed")
            awaitHome()
            assertThrows(PendingIntent.CanceledException::class.java) { pendingIntent.send() }
        }
        assertEquals(2, peer.receivedActions.count { it == RouteAction.PASTE_TEXT })
    }
}
