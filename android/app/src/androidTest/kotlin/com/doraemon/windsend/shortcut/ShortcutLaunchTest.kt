package com.doraemon.windsend.shortcut

import com.doraemon.windsend.protocol.RouteAction
import com.doraemon.windsend.transfer.TransferDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ShortcutLaunchTest {
    @Test
    fun pendingServiceClicksStayDistinctFromEachOtherAndThePublishedTile() = withShortcutDevice {
        val direction = TransferDirection.UPLOAD
        val direct = ShortcutLaunch.DirectTile(direction).activity(context).pendingIntent
        // Keep both tokens alive before either fires. A shared PendingIntent would reuse or overwrite the first ID.
        val clicks = listOf("first-click", "second-click").associateWith { id ->
            checkNotNull(ShortcutLaunch.ServiceTile(direction, id).activity(context).pendingIntent)
        }
        assertEquals(2, clicks.values.distinct().size)
        assertEquals(direct, ShortcutLaunch.DirectTile(direction).activity(context).pendingIntent)
        for ((id, pendingIntent) in clicks) {
            assertNotEquals(direct, pendingIntent)
            copyText("Send $id")
            pendingIntent.send()
            assertEquals("service", event(id, "shortcut.resolve").fields["dispatch"])
            assertEquals("QUICK_SETTINGS", event(id, "first_frame.pre_draw").fields["entry"])
            finished(id, "pushed")
            awaitHome()
        }
        assertEquals(2, peer.receivedActions.count { it == RouteAction.PASTE_TEXT })
    }
}
