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
        val clipTexts = if (clipData != null) {
            ArrayList<CharSequence?>(clipData.itemCount).apply {
                for (i in 0 until clipData.itemCount) {
                    val item = clipData.getItemAt(i)
                    item?.uri?.let { uris.add(it) }
                    add(item?.text)
                }
            }
        } else {
            emptyList()
        }

        val extraTextList = if (action == Intent.ACTION_SEND_MULTIPLE) {
            runCatching { intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT) }.getOrNull()
        } else {
            null
        }
        val extraText = runCatching { intent.getCharSequenceExtra(Intent.EXTRA_TEXT) }.getOrNull()
        val nonBlankText = extractSharedText(
            action = action,
            extraText = extraText,
            extraTextList = extraTextList,
            clipTexts = clipTexts,
            hasUris = uris.isNotEmpty(),
        )

        return when {
            uris.isNotEmpty() -> SharedPayload.Files(
                uris = uris.toList(),
                companionText = nonBlankText,
            )

            nonBlankText != null -> SharedPayload.TextOnly(nonBlankText)

            else -> SharedPayload.Empty
        }
    }

    /**
     * Pure-JVM text extraction shared across `ACTION_SEND` and `ACTION_SEND_MULTIPLE`.
     *
     * `ACTION_SEND_MULTIPLE` callers commonly pack multi-segment text into
     * `ArrayList<CharSequence>` (`EXTRA_TEXT`) or multiple `ClipData` text items; joining non-blank
     * items with newlines preserves every shared snippet without altering single-text fast paths.
     */
    internal fun extractSharedText(
        action: String?,
        extraText: CharSequence?,
        extraTextList: List<CharSequence>?,
        clipTexts: List<CharSequence?>,
        hasUris: Boolean,
    ): String? {
        if (action == Intent.ACTION_SEND_MULTIPLE && !extraTextList.isNullOrEmpty()) {
            val joined = joinNonBlank(extraTextList)
            if (joined != null) return joined
        }
        val single = extraText?.toString()?.takeIf { it.isNotBlank() }
        if (single != null) return single
        if (!hasUris && clipTexts.isNotEmpty()) {
            return joinNonBlank(clipTexts)
        }
        return null
    }

    private fun joinNonBlank(items: List<CharSequence?>): String? {
        val parts = items.mapNotNull { item ->
            item?.toString()?.takeIf { it.isNotBlank() }
        }
        return if (parts.isEmpty()) null else parts.joinToString("\n")
    }
}
