package com.doraemon.windsend.platform

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
import androidx.test.core.app.ActivityScenario
import com.doraemon.windsend.MainActivity
import com.doraemon.windsend.WindSendApplication
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test

class RemoteClipboardFocusTest {
    @Test
    fun visibleHomeRegainsFocusWhilePublishingRemoteText() =
        checkFocusRecovery(ClipboardWriteResult.WRITTEN)

    @Test
    fun localCopyMadeWhileWaitingSurvivesFocusRecovery() =
        checkFocusRecovery(ClipboardWriteResult.NEWER_CLIP, newerText = "local ${UUID.randomUUID()}")

    private fun checkFocusRecovery(expected: ClipboardWriteResult, newerText: String? = null) = runBlocking {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var home: MainActivity
            scenario.onActivity { home = it }
            withContext(Dispatchers.Main.immediate) {
                val bridge = (home.application as WindSendApplication).appGraph.clipboardBridge
                val clipboard = checkNotNull(home.getSystemService(ClipboardManager::class.java))
                home.awaitFocus(true)
                val previous = clipboard.primaryClip
                val reply = RemoteClip.Text("reply ${UUID.randomUUID()}")
                val requestedAt = System.currentTimeMillis()
                try {
                    // Keep the home activity resumed while another window owns input.
                    home.window.addFlags(FLAG_NOT_FOCUSABLE)
                    home.awaitFocus(false)
                    assertNull(clipboard.primaryClipDescription)
                    val delivery = async(start = CoroutineStart.UNDISPATCHED) {
                        bridge.publish(reply, requestedAt)
                    }
                    assertFalse(delivery.isCompleted)
                    if (newerText != null) {
                        clipboard.setPrimaryClip(ClipData.newPlainText("local", newerText))
                    }
                    home.window.clearFlags(FLAG_NOT_FOCUSABLE)
                    home.awaitFocus(true)
                    assertEquals(expected, delivery.await())
                    assertEquals(newerText ?: reply.value, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                } finally {
                    home.window.clearFlags(FLAG_NOT_FOCUSABLE)
                    val current = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
                    if (current != null && (current == reply.value || current == newerText)) {
                        if (previous == null) clipboard.clearPrimaryClip() else clipboard.setPrimaryClip(previous)
                    }
                }
            }
        }
    }

    private suspend fun MainActivity.awaitFocus(expected: Boolean) = withTimeout(FOCUS_TIMEOUT_MS) {
        while (hasWindowFocus() != expected) awaitFrame()
    }

    private companion object {
        const val FOCUS_TIMEOUT_MS = 5_000L
    }
}
