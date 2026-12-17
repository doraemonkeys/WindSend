package com.doraemon.windsend.shortcut

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.app.Instrumentation
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.IntentCompat
import androidx.core.net.toUri
import androidx.test.platform.app.InstrumentationRegistry
import com.doraemon.windsend.MainActivity
import com.doraemon.windsend.R
import com.doraemon.windsend.WindSendApplication
import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.history.HistoryTextContent
import com.doraemon.windsend.protocol.PathType
import com.doraemon.windsend.protocol.RouteAction
import com.doraemon.windsend.protocol.RouteTransferInfo
import com.doraemon.windsend.sync.SelectionDevice
import com.doraemon.windsend.transfer.TransferDirection.DOWNLOAD
import com.doraemon.windsend.transfer.TransferDirection.UPLOAD
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortcutTransferTest {
    @Test
    fun textRoundTripPreservesUnicodeAndReturnsWithoutInteraction() = withShortcutDevice {
        val text = "WindSend 快捷方式 🖋\nline two"
        peer.clipboardText.set(text)
        val fetch = launch(DOWNLOAD)
        finished(fetch, "received", "WRITTEN")
        awaitHome()
        assertEquals(text, clipboardItem().text.toString())
        assertEquals(HistoryTextContent.Complete(text), textContent(fetch))

        // A stale remote clipboard must not satisfy the push assertion.
        peer.clipboardText.set("")
        val push = launch(UPLOAD)
        finished(push, "pushed")
        awaitHome()
        assertEquals(text, peer.clipboardText.get())
        assertEquals(1, peer.receivedActions.count { it == RouteAction.COPY })
        assertEquals(1, peer.receivedActions.count { it == RouteAction.PASTE_TEXT })
        assertEquals(HistoryDirection.OUTGOING, history(push).direction)
        assertEquals(HistoryTextContent.Complete(text), textContent(push))
    }

    @Test
    fun pngRoundTripOpensTheSavedImage() = withShortcutDevice {
        val png = ByteArrayOutputStream().use { bytes ->
            val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.CYAN)
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes))
            bytes.toByteArray()
        }
        peer.clipboardImage.set("shortcut.png" to png)
        val fetch = launch(DOWNLOAD)
        finished(fetch, "received", "WRITTEN")
        val saved = verifySaved(fetch, png)
        val bitmap = context.contentResolver.openInputStream(saved).use { BitmapFactory.decodeStream(it) }
        assertEquals(Color.CYAN, checkNotNull(bitmap).getPixel(0, 0))
        val open = fileAction(ClipboardShortcutActivity::class.java, R.string.feedback_action_open)
        assertEquals(saved, clipboardItem().uri)
        assertEquals(Intent.ACTION_VIEW, open.action)
        assertEquals("image/png", open.type)
        assertEquals(saved, open.data)
        pushSaved(png)
    }

    @Test
    fun fileRoundTripSharesTheSavedFile() = withShortcutDevice {
        offerFile()
        val fetch = launch(DOWNLOAD)
        finished(fetch, "downloaded", "FILE")
        val saved = verifySaved(fetch, fileBytes)
        val share = fileAction(ClipboardShortcutActivity::class.java, R.string.feedback_action_share)
        assertEquals(saved, clipboardItem().uri)
        assertEquals(Intent.ACTION_SEND, share.action)
        assertEquals(saved, IntentCompat.getParcelableExtra(share, Intent.EXTRA_STREAM, Uri::class.java))
        assertEquals(saved, share.clipData?.getItemAt(0)?.uri)
        pushSaved(fileBytes)
    }

    @Test
    fun newerCopySurvivesDownloadAndExplicitRecoveryReusesLocalBytes() = withShortcutDevice {
        val newer = "copied during download"
        val fetch = pausedDownload { copyText(newer) }
        finished(fetch, "downloaded", "NEWER_CLIP")
        assertEquals(newer, clipboardItem().text.toString())
        val saved = verifySaved(fetch, fileBytes)
        val requests = peer.downloadRequests.toList()
        click(ClipboardShortcutActivity::class.java, R.string.history_action_copy)
        awaitHome()
        assertEquals(saved, clipboardItem().uri)
        assertEquals(requests, peer.downloadRequests)
        assertEquals(1, peer.receivedActions.count { it == RouteAction.COPY })
    }

    @Test
    fun homeDuringFileTransferDeliversExactlyOneBackgroundResult() = withBackgroundFile { fetch, saved ->
        val graph = (context.applicationContext as WindSendApplication).appGraph
        assertTrue(graph.transferHistory.deleteEntry(history(fetch).id))
        assertTrue(graph.copyRecovery.items.none { it.target.opId == fetch })
        val bytes = checkNotNull(context.contentResolver.openInputStream(saved)).use { it.readBytes() }
        assertArrayEquals(fileBytes, bytes)
    }

    @Test
    fun backgroundFileRecoversFromHomeWithoutAnotherTransfer() = withBackgroundFile { fetch, saved ->
        val app = context.applicationContext as WindSendApplication
        val original = history(fetch)
        val recovery = app.appGraph.copyRecovery
        val ui = SelectionDevice(app, instrumentation.uiAutomation)
        val home = Intent.makeMainActivity(ComponentName(context, MainActivity::class.java))
        context.startActivity(home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        awaitHome()
        // Without notifications the current bar owns the action directly; with notifications
        // the unseen background download is recovered via the Home overflow menu.
        if (event(fetch, "completion.routed").fields["destination"] == "foreground_queue") {
            awaitHomeFileActions(copyAvailable = true)
            assertEquals(PROTECTED_TEXT, clipboardItem().text.toString())
            click(MainActivity::class.java, R.string.history_action_copy, R.string.feedback_action_open)
            await("local download on clipboard") { clipboardItem().uri?.takeIf { it == saved } }
            assertEquals("feedback", event(fetch, "clipboard.recovery.started").fields["entry"])
        } else {
            val count = recovery.items.size
            ui.tap(ui.awaitDescription(context.getString(R.string.home_more_options)))
            ui.tap(ui.awaitText(context.resources.getQuantityString(R.plurals.feedback_review_copies, count, count)))
            val title = context.getString(R.string.feedback_earlier_copies)
            ui.awaitText(checkNotNull(original.standaloneDownload).displayName, title)
            val copy = ui.awaitText(context.getString(R.string.history_action_copy), title)
            assertEquals(PROTECTED_TEXT, clipboardItem().text.toString())
            ui.tap(copy)
            await("local download on clipboard") { clipboardItem().uri?.takeIf { it == saved } }
            assertEquals("review", event(fetch, "clipboard.recovery.started").fields["entry"])
        }
        assertEquals("FILE", event(fetch, "clipboard.recovery.publish").fields["outcome"])
        assertEquals(1, events(fetch, "clipboard.recovery.publish").size)
        assertTrue(recovery.items.none { it.target.opId == fetch })
        assertEquals(original.id, history(fetch).id)
    }

    @Test
    fun backgroundFileRecoversFromHistoryWithoutAnotherTransfer() = withBackgroundFile { fetch, saved ->
        val app = context.applicationContext as WindSendApplication
        val original = history(fetch)
        // Keep the launcher action and category so ActivityScenario tracks this singleTask
        // window after onNewIntent replaces its intent.
        context.startActivity(MainActivity.createHistoryIntent(context, fetch).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
        })
        val ui = SelectionDevice(app, instrumentation.uiAutomation)
        suspend fun copyFromDetail(expectedText: String) {
            val button = ui.awaitText(context.getString(R.string.history_action_copy), context.getString(R.string.history_detail_content))
            assertEquals(expectedText, clipboardItem().text.toString())
            val node = generateSequence(button) { it.parent }.first { it.isClickable }
            check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            await("local download on clipboard") { clipboardItem().uri?.takeIf { it == saved } }
            ui.awaitText(context.getString(R.string.history_copied_file))
        }
        copyFromDetail(PROTECTED_TEXT)
        assertTrue(app.appGraph.copyRecovery.items.none { it.target.opId == fetch })
        assertDialogLabelFits(R.string.history_action_resend)
        // A successful recovery retires the offer, but history must remain reusable.
        val replacement = "another local copy"
        copyText(replacement)
        copyFromDetail(replacement)
        assertEquals(original.id, history(fetch).id)
        assertEquals(2, events(fetch, "clipboard.recovery.publish").size)
    }

    private fun withBackgroundFile(verify: suspend ShortcutDevice.(opId: String, saved: Uri) -> Unit) = withShortcutDevice {
        val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
        val enabled = InstrumentationRegistry.getArguments().getString("notificationsEnabled", "true").toBooleanStrict()
        assertEquals("Check POST_NOTIFICATIONS before starting instrumentation", enabled, manager.areNotificationsEnabled())
        val existing = manager.activeNotifications.associate { it.key to it.postTime }
        fun newResults() = manager.activeNotifications.filter {
            it.notification.category == Notification.CATEGORY_STATUS && existing[it.key] != it.postTime
        }
        val fetch = pausedDownload { opId ->
            copyText(PROTECTED_TEXT)
            check(instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
            event(opId, "shortcut.handed_off")
        }
        try {
            val route = event(fetch, "completion.routed")
            val transferId = checkNotNull(event(fetch, "shortcut.transfer").fields["transferId"])
            assertEquals("PROTECTED", event(fetch, "shortcut.background").fields["result"])
            assertEquals(transferId, route.fields["transferId"])
            assertEquals(if (enabled) "notification" else "foreground_queue", route.fields["destination"])
            assertEquals(if (enabled) "posted" else "notifications_disabled", route.fields["reason"])
            if (enabled) {
                val result = await("completion notification") { newResults().firstOrNull() }
                assertEquals(1, newResults().size)
                val tap = checkNotNull(result.notification.contentIntent)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) assertTrue(tap.isActivity)
                assertTrue(result.notification.actions.isNullOrEmpty())
            } else {
                assertTrue(newResults().isEmpty())
            }
            assertEquals(1, events(fetch, "completion.routed").size)
            assertTrue(events(fetch, "shortcut.finished").isEmpty())
            val graph = (context.applicationContext as WindSendApplication).appGraph
            assertEquals(!enabled, graph.completions.pendingForegroundEvents.value.any { it.opId == fetch })
            assertEquals(1, graph.copyRecovery.items.count { it.target.opId == fetch })
            val saved = verifySaved(fetch, fileBytes)
            val original = history(fetch)
            assertEquals(saved.toString(), original.standaloneDownload?.locationUri)
            val requests = peer.downloadRequests.toList()
            verify(fetch, saved)
            assertEquals(requests, peer.downloadRequests)
            assertEquals(1, peer.receivedActions.count { it == RouteAction.COPY })
        } finally {
            newResults().forEach { manager.cancel(it.tag, it.id) }
        }
    }

    @Test
    fun deletedDownloadKeepsShortcutRetryLocal() = withShortcutDevice {
        val newer = "keep this clipboard"
        val fetch = pausedDownload { copyText(newer) }
        finished(fetch, "downloaded", "NEWER_CLIP")
        val saved = verifySaved(fetch, fileBytes)
        val name = checkNotNull(history(fetch).standaloneDownload).displayName
        val requests = peer.downloadRequests.toList()
        assertEquals(1, context.contentResolver.delete(saved, null, null))

        val ui = SelectionDevice(context.applicationContext as WindSendApplication, instrumentation.uiAutomation)
        click(ClipboardShortcutActivity::class.java, R.string.history_action_copy)
        ui.awaitText(context.getString(R.string.download_copy_unavailable, name))
        click(ClipboardShortcutActivity::class.java, R.string.history_action_copy)
        await("local retry") { events(fetch, "clipboard.recovery.publish").takeIf { it.size == 2 } }
        assertEquals(newer, clipboardItem().text.toString())
        assertEquals(requests, peer.downloadRequests)
        assertEquals(1, peer.receivedActions.count { it == RouteAction.COPY })
        click(ClipboardShortcutActivity::class.java, R.string.common_close)
        awaitHome()
    }

    @Test
    fun deletedDownloadExplainsLocalFailureAtHomeAndInHistoryWithoutAnotherTransfer() = withShortcutDevice {
        val app = context.applicationContext as WindSendApplication
        val newer = "keep this clipboard"
        val fetch = pausedDownload {
            copyText(newer)
            click(ClipboardShortcutActivity::class.java, R.string.share_continue_background)
            awaitHome()
        }
        val saved = verifySaved(fetch, fileBytes)
        val original = history(fetch)
        val requests = peer.downloadRequests.toList()
        val name = checkNotNull(original.standaloneDownload).displayName
        val message = context.getString(R.string.download_copy_unavailable, name)
        val ui = SelectionDevice(app, instrumentation.uiAutomation)
        assertEquals(1, context.contentResolver.delete(saved, null, null))

        click(MainActivity::class.java, R.string.history_action_copy, R.string.feedback_action_open)
        ui.awaitText(message)
        assertEquals(newer, clipboardItem().text.toString())
        context.startActivity(MainActivity.createHistoryIntent(context, fetch).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
        })
        val title = context.getString(R.string.history_detail_content)
        val button = ui.awaitText(context.getString(R.string.history_action_copy), title)
        val node = generateSequence(button) { it.parent }.first { it.isClickable }
        check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        ui.awaitText(message, title)
        assertEquals(
            listOf("SOURCE_UNAVAILABLE", "SOURCE_UNAVAILABLE"),
            events(fetch, "clipboard.recovery.publish").map { it.fields["outcome"] },
        )
        assertEquals(newer, clipboardItem().text.toString())
        assertEquals(original.id, history(fetch).id)
        assertEquals(requests, peer.downloadRequests)
        assertEquals(1, peer.receivedActions.count { it == RouteAction.COPY })
    }

    @Test
    fun openingOrSharingFromHomeDismissesWithoutLeavingPendingCopy() = withShortcutDevice {
        val recovery = (context.applicationContext as WindSendApplication).appGraph.copyRecovery
        val newer = "keep this clipboard"
        for ((label, action) in listOf(
            R.string.feedback_action_open to Intent.ACTION_VIEW,
            R.string.feedback_action_share to Intent.ACTION_SEND,
        )) {
            val fetch = pausedDownload { opId ->
                copyText(newer)
                click(ClipboardShortcutActivity::class.java, R.string.share_continue_background)
                event(opId, "shortcut.handed_off")
                awaitHome()
            }
            assertEquals("foreground_queue", event(fetch, "completion.routed").fields["destination"])
            val saved = verifySaved(fetch, fileBytes)
            val intent = fileAction(MainActivity::class.java, label)
            assertEquals(action, intent.action)
            assertEquals(saved, intent.data ?: intent.clipData?.getItemAt(0)?.uri)
            assertEquals(newer, clipboardItem().text.toString())
            assertTrue(recovery.items.none { it.target.opId == fetch })
        }
    }

    @Test
    fun deletingHistoryWithdrawsOnlyCopyFromAnActiveDownloadBar() = withShortcutDevice {
        val graph = (context.applicationContext as WindSendApplication).appGraph
        val newer = "keep this clipboard"
        val fetch = pausedDownload { opId ->
            copyText(newer)
            click(ClipboardShortcutActivity::class.java, R.string.share_continue_background)
            event(opId, "shortcut.handed_off")
            awaitHome()
        }
        val saved = verifySaved(fetch, fileBytes)
        awaitHomeFileActions(copyAvailable = true)
        assertTrue(graph.transferHistory.deleteEntry(history(fetch).id))
        awaitHomeFileActions(copyAvailable = false)
        val intent = fileAction(MainActivity::class.java, R.string.feedback_action_open)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(saved, intent.data)
        assertEquals(newer, clipboardItem().text.toString())
        assertTrue(graph.copyRecovery.items.none { it.target.opId == fetch })
    }

    private fun ShortcutDevice.offerFile() {
        peer.downloadableFiles[FILE_PATH] = fileBytes
        peer.clipboardFiles.set(listOf(RouteTransferInfo(FILE_PATH, fileBytes.size.toLong(), PathType.FILE)))
    }

    // Hold the actual TLS response while the user acts. Network timing and emulator speed must
    // not decide which side of the clipboard write or ownership change the test exercises.
    private suspend fun ShortcutDevice.pausedDownload(during: suspend (String) -> Unit): String {
        offerFile()
        val requested = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        peer.beforeNextFilePart.set {
            requested.complete(Unit)
            check(release.await(ShortcutDevice.TIMEOUT_MS, TimeUnit.MILLISECONDS))
        }
        try {
            val opId = launch(DOWNLOAD)
            withTimeout(ShortcutDevice.TIMEOUT_MS) { requested.await() }
            event(opId, "shortcut.transfer")
            during(opId)
            return opId
        } finally {
            release.countDown()
        }
    }

    private suspend fun ShortcutDevice.verifySaved(opId: String, expected: ByteArray): Uri {
        val entry = history(opId)
        assertEquals(HistoryDirection.INCOMING, entry.direction)
        val uri = checkNotNull(entry.filesPayload.items.single().locationUri).toUri()
        val bytes = checkNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }
        assertArrayEquals(expected, bytes)
        return uri
    }

    // Intercept only at the boundary to the external viewer/chooser. Test the actual button,
    // URI and permission grant without depending on another installed app or sending a share.
    private suspend fun ShortcutDevice.fileAction(host: Class<out Activity>, label: Int): Intent {
        val started = CompletableDeferred<Intent>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_VIEW && intent.action != Intent.ACTION_CHOOSER) return null
                started.complete(intent)
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            click(host, label, R.string.feedback_action_open, R.string.feedback_action_share)
            val intent = withTimeout(ShortcutDevice.TIMEOUT_MS) { started.await() }
            val target = if (intent.action == Intent.ACTION_CHOOSER) {
                checkNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java))
            } else intent
            assertTrue(target.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            awaitHome()
            return target
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    private suspend fun ShortcutDevice.pushSaved(expected: ByteArray) {
        val push = launch(UPLOAD)
        finished(push, "uploaded")
        awaitHome()
        assertEquals(1, peer.receivedOpInfos.size)
        assertArrayEquals(expected, peer.receivedUploads.values.single().bytes)
        assertEquals(HistoryDirection.OUTGOING, history(push).direction)
    }

    private companion object {
        const val PROTECTED_TEXT = "protected during background download"
        const val FILE_PATH = "/desktop/shortcut.bin"
        // An unaligned binary payload exposes truncation and text conversion.
        val fileBytes = ByteArray(32 * 1024 + 1) { it.toByte() }
    }
}
