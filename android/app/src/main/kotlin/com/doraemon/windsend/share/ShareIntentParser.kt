package com.doraemon.windsend.share

import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat
import androidx.core.content.pm.ShortcutManagerCompat

sealed interface SharedPayload {
    data object Empty : SharedPayload

    data class TextOnly(val text: String) : SharedPayload

    data class Files(
        val uris: List<Uri>,
        val companionText: String? = null,
    ) : SharedPayload
}

/**
 * Extracts shared files and/or plain text from Android `ACTION_SEND` / `ACTION_SEND_MULTIPLE`
 * intents, merging `EXTRA_STREAM` with `ClipData` URIs while preserving selection order.
 */
object ShareIntentParser {
    fun extractDirectShareDeviceId(intent: Intent?): String? {
        if (intent == null) return null
        val shortcutId = intent.getStringExtra(ShortcutManagerCompat.EXTRA_SHORTCUT_ID)
        return ShareShortcutPlanner.deviceIdFromShortcutId(shortcutId)
    }

    fun parse(intent: Intent?): SharedPayload {
        if (intent == null) return SharedPayload.Empty
        val action = intent.action
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) {
            return SharedPayload.Empty
        }

        val uris = LinkedHashSet<Uri>()
        if (action == Intent.ACTION_SEND) {
            IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let {
                uris.add(it)
            }
        } else {
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                ?.forEach { uri -> uris.add(uri) }
        }

        val clipData = intent.clipData
        if (clipData != null) {
            for (i in 0 until clipData.itemCount) {
                clipData.getItemAt(i)?.uri?.let { uris.add(it) }
            }
        }

        val rawText = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            ?: clipData?.takeIf { uris.isEmpty() && it.itemCount > 0 }
                ?.getItemAt(0)
                ?.text
                ?.toString()
        val nonBlankText = rawText?.takeIf { it.isNotBlank() }

        return when {
            uris.isNotEmpty() -> SharedPayload.Files(
                uris = uris.toList(),
                companionText = nonBlankText,
            )

            nonBlankText != null -> SharedPayload.TextOnly(nonBlankText)

            else -> SharedPayload.Empty
        }
    }
}
