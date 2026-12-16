package com.doraemon.windsend.platform

import android.content.ClipData
import android.content.ClipDescription
import android.os.PersistableBundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import com.doraemon.windsend.protocol.sync.ClipboardRevision

private const val EXTRA_WINDSEND_WRITE = "com.doraemon.windsend.extra.CLIPBOARD_WRITE"

// Mark the transaction itself. A read after setPrimaryClip could accidentally claim
// another app's intervening copy. Keep any platform metadata such as sensitive flags.
internal fun ClipData.markAppWrite() {
    description.extras = (description.extras ?: PersistableBundle()).apply {
        putBoolean(EXTRA_WINDSEND_WRITE, true)
    }
}

internal fun ClipDescription.revision(): ClipboardRevision? {
    if (extras?.getBoolean(EXTRA_WINDSEND_WRITE) == true) return ClipboardRevision.AppWrite
    return timestamp.takeIf { it > 0L }?.let(ClipboardRevision::External)
}

// SelectionContainer owns range copying, including keyboard shortcuts and rich spans.
// Keep those behaviors and use the same provenance as explicit clipboard actions.
@Composable
internal fun ProvideAppClipboard(content: @Composable () -> Unit) {
    val platform = LocalClipboard.current
    val clipboard = remember(platform) {
        object : Clipboard by platform {
            override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                clipEntry?.clipData?.markAppWrite()
                platform.setClipEntry(clipEntry)
            }
        }
    }
    CompositionLocalProvider(LocalClipboard provides clipboard, content = content)
}
