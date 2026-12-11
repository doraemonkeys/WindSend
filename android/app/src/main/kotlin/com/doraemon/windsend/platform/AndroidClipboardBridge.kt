package com.doraemon.windsend.platform

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context

interface ClipboardBridge {
    fun readText(): String?

    fun writeText(label: String, text: String)
}

class AndroidClipboardBridge(
    private val context: Context,
) : ClipboardBridge {
    private val clipboardManager: ClipboardManager?
        get() = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager

    override fun readText(): String? {
        val manager = clipboardManager ?: return null
        val clip = manager.primaryClip ?: return null
        if (clip.itemCount <= 0) return null
        val text = clip.getItemAt(0)?.coerceToText(context)?.toString()
        return text?.takeIf { it.isNotEmpty() }
    }

    override fun writeText(label: String, text: String) {
        val manager = clipboardManager ?: return
        manager.setPrimaryClip(ClipData.newPlainText(label, text))
    }
}
