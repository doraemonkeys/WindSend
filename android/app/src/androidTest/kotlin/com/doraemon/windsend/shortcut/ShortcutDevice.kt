package com.doraemon.windsend.shortcut

import android.app.Activity
import android.app.Instrumentation
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.os.Build
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.net.toUri
import androidx.core.view.descendants
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.doraemon.windsend.MainActivity
import com.doraemon.windsend.R
import com.doraemon.windsend.WindSendApplication
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.diagnostics.DiagnosticEvent
import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.history.HistoryQuery
import com.doraemon.windsend.protocol.PathType
import com.doraemon.windsend.protocol.RouteTransferInfo
import com.doraemon.windsend.protocol.client.MockWindSendTlsServer
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.tls.TestCertificateAuthority
import com.doraemon.windsend.transfer.TransferDirection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue

// These tests write to MediaStore, history and the system clipboard. Ordinary connected tests
// must never pair a test device or replace the clipboard of a developer's phone.
internal fun withShortcutDevice(test: suspend ShortcutDevice.() -> Unit) = runBlocking {
    assumeTrue(InstrumentationRegistry.getArguments().getString("shortcutTransfers") == "true")
    check(Build.HARDWARE == "ranchu") { "Use a disposable Android emulator" }
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val app = instrumentation.targetContext.applicationContext as WindSendApplication
    val graph = app.appGraph
    graph.awaitUiHydrated()
    check((graph.deviceStoreState.value as DeviceStoreState.Ready).devices.isEmpty()) { "Use an unpaired emulator" }
    MockWindSendTlsServer(TestCertificateAuthority.generateWindSendPair()).use { peer ->
        val operations = graph.deviceOperations
        val match = operations.pairDeviceAt(DeviceEndpoint("127.0.0.1", peer.port))
        val device = operations.saveDevice(operations.createProfileFromMatch(match, autoSelect = false))
        try {
            ActivityScenario.launch(MainActivity::class.java).use { home ->
                val phone = ShortcutDevice(instrumentation, home, peer, device.id)
                phone.awaitHome()
                phone.test()
            }
        } finally {
            operations.deleteDevice(device.id)
        }
    }
}

internal class ShortcutDevice(
    val instrumentation: Instrumentation,
    private val home: ActivityScenario<MainActivity>,
    val peer: MockWindSendTlsServer,
    private val deviceId: String,
) {
    val context = instrumentation.targetContext
    private val graph = (context.applicationContext as WindSendApplication).appGraph
    private val clipboard = checkNotNull(context.getSystemService(ClipboardManager::class.java))

    suspend fun <T : Any> await(description: String, probe: suspend () -> T?): T =
        withTimeoutOrNull(TIMEOUT_MS) {
            var result = probe()
            while (result == null) {
                delay(POLL_MS)
                result = probe()
            }
            result
        } ?: error(
            "Timed out waiting for $description. Recent events: " +
                graph.diagnostics.recentEvents().takeLast(TRACE_TAIL).joinToString { "${it.event}(${it.opId},${it.errorKind})" },
        )

    suspend fun awaitHome() {
        await("home window focus") {
            var focused = false
            home.onActivity { focused = it.hasWindowFocus() }
            Unit.takeIf { focused }
        }
    }

    suspend fun clipboardItem(): ClipData.Item = withContext(Dispatchers.Main) {
        checkNotNull(clipboard.primaryClip).getItemAt(0)
    }

    suspend fun copyText(text: String) = withContext(Dispatchers.Main) {
        clipboard.setPrimaryClip(ClipData.newPlainText("test", text))
    }

    suspend fun launch(direction: TransferDirection) =
        launch(ShortcutLaunch.Launcher(ClipboardShortcut(direction, ShortcutTarget.Device(deviceId))))

    suspend fun launchTile(direction: TransferDirection) =
        launch(ShortcutLaunch.TileClick(direction, graph.diagnostics.nextOperationId()))

    private suspend fun launch(entry: ShortcutLaunch): String {
        val target = (entry.shortcut.target as? ShortcutTarget.Device)?.id
        fun launches() = graph.diagnostics.recentEvents().filter {
            it.event == "shortcut.resolve" && it.deviceId == target && it.fields["source"] == entry.requestKind
        }
        val previous = launches().mapTo(mutableSetOf()) { it.opId }
        context.startActivity(entry.intent(context))
        return await(entry.shortcut.id) { launches().firstOrNull { it.opId !in previous }?.opId }
    }

    fun events(opId: String, name: String) =
        graph.diagnostics.recentEvents().filter { it.opId == opId && it.event == name }

    suspend fun event(opId: String, name: String): DiagnosticEvent =
        await("$name for $opId") { events(opId, name).firstOrNull() }

    suspend fun finished(opId: String, outcome: String, write: String? = null) {
        val result = event(opId, "shortcut.finished")
        assertEquals("shortcut", result.fields["destination"])
        assertEquals(outcome, result.fields["outcome"])
        assertEquals(write, result.fields["localWriteResult"])
    }

    // An unaligned binary payload exposes truncation and text conversion.
    val fileBytes by lazy { ByteArray(32 * 1024 + 1) { it.toByte() } }

    fun offerFile() {
        // MediaStore has a limited number of suffixes for repeated downloads of the same name.
        val path = "/desktop/shortcut-${peer.port}.bin"
        peer.downloadableFiles[path] = fileBytes
        peer.clipboardFiles.set(listOf(RouteTransferInfo(path, fileBytes.size.toLong(), PathType.FILE)))
    }

    suspend fun pausedDownload(during: suspend (String) -> Unit): String =
        pausedDownload({ launch(TransferDirection.DOWNLOAD) }, during)

    // Hold the actual TLS response while the user acts. Network timing and emulator speed must
    // not decide which side of the clipboard write or ownership change the test exercises.
    suspend fun pausedDownload(start: suspend () -> String, during: suspend (String) -> Unit): String {
        offerFile()
        val requested = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        peer.beforeNextFilePart.set {
            requested.complete(Unit)
            check(release.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        }
        try {
            val opId = start()
            withTimeout(TIMEOUT_MS) { requested.await() }
            event(opId, "shortcut.transfer")
            during(opId)
            return opId
        } finally {
            release.countDown()
        }
    }

    suspend fun verifySaved(opId: String, expected: ByteArray): Uri {
        val entry = history(opId)
        assertEquals(HistoryDirection.INCOMING, entry.direction)
        val uri = checkNotNull(entry.filesPayload.items.single().locationUri).toUri()
        val bytes = checkNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }
        assertArrayEquals(expected, bytes)
        return uri
    }

    suspend fun history(opId: String) = await("history for $opId") {
        val entries = graph.transferHistory.queryPage(HistoryQuery(peerDeviceId = deviceId)).items
            .filter { it.diagnosticOpId == opId }
        if (entries.isEmpty()) null else entries.single()
    }

    suspend fun textContent(opId: String) = graph.transferHistory.loadTextContent(history(opId))

    // Resolve and invoke in one main-thread turn so a moving overlay cannot redirect a tap.
    suspend fun click(host: Class<out Activity>, label: Int, vararg alsoVisible: Int) {
        val text = context.getString(label)
        await("${host.simpleName} button $text") {
            withContext(Dispatchers.Main) {
                val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .singleOrNull(host::isInstance) ?: return@withContext null
                val semantics = activity.semanticsRoot() ?: return@withContext null
                // The device card also says "Copy" but starts a new remote request.
                val actions = if (host == MainActivity::class.java) {
                    semantics.feedbackRegion() ?: return@withContext null
                } else semantics
                if (alsoVisible.any { actions.button(context.getString(it)) == null }) return@withContext null
                val click = actions.button(text) ?: return@withContext null
                check(click()) { "Click failed: $text" }
            }
        }
    }

    private fun Activity.semanticsRoot(): SemanticsNode? =
        (window.decorView as ViewGroup).descendants.filterIsInstance<ViewRootForTest>().firstOrNull()
            ?.semanticsOwner?.rootSemanticsNode

    suspend fun awaitHomeFileActions(copyAvailable: Boolean) {
        await("home file actions with copyAvailable=$copyAvailable") {
            var ready = false
            home.onActivity { activity ->
                val region = activity.semanticsRoot()?.feedbackRegion() ?: return@onActivity
                fun hasButton(label: Int) = region.button(context.getString(label)) != null
                ready = hasButton(R.string.feedback_action_open) && hasButton(R.string.feedback_action_share) &&
                    hasButton(R.string.history_action_copy) == copyAvailable
            }
            Unit.takeIf { ready }
        }
    }

    suspend fun assertDialogLabelFits(label: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val text = context.getString(label)
        // Accessibility exposes the full string even when the sheet paints an ellipsis.
        val layout = await("layout of $text") {
            withContext(Dispatchers.Main) {
                WindowInspector.getGlobalWindowViews().filterIsInstance<ViewGroup>()
                    .firstNotNullOfOrNull { window ->
                        window.descendants.filterIsInstance<ViewRootForTest>().firstNotNullOfOrNull {
                            it.semanticsOwner.unmergedRootSemanticsNode.textLayout(text)
                        }
                    }
            }
        }
        // Intrinsic measurement can leave a wider paragraph than the rendered glyphs.
        val fits = (0 until layout.lineCount).all { line ->
            !layout.isLineEllipsized(line) && layout.getLineRight(line) - layout.getLineLeft(line) <= layout.size.width
        }
        check(fits && !layout.didOverflowHeight && layout.getLineEnd(layout.lineCount - 1, visibleEnd = true) == text.length) {
            "History action is clipped: $text at ${layout.size}"
        }
    }

    private fun SemanticsNode.textLayout(text: String): TextLayoutResult? {
        if (config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true) {
            val layouts = mutableListOf<TextLayoutResult>()
            config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
            return layouts.firstOrNull()
        }
        return children.firstNotNullOfOrNull { it.textLayout(text) }
    }

    private fun SemanticsNode.feedbackRegion(): SemanticsNode? =
        if (config.getOrNull(SemanticsProperties.LiveRegion) != null) this
        else children.firstNotNullOfOrNull { it.feedbackRegion() }

    private fun SemanticsNode.button(text: String): (() -> Boolean)? {
        // The home bar uses icon buttons when three labels would no longer fit.
        val matches = config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true ||
            config.getOrNull(SemanticsProperties.ContentDescription)?.contains(text) == true
        if (!boundsInWindow.isEmpty && matches) {
            return config.getOrNull(SemanticsActions.OnClick)?.action
        }
        return children.firstNotNullOfOrNull { it.button(text) }
    }

    companion object {
        const val TIMEOUT_MS = 15_000L
        private const val POLL_MS = 30L
        private const val TRACE_TAIL = 12
    }
}
