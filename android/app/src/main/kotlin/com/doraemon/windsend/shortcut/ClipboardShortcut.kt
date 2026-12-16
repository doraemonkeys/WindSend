package com.doraemon.windsend.shortcut

import com.doraemon.windsend.transfer.TransferDirection

internal sealed interface ShortcutTarget {
    data object Automatic : ShortcutTarget
    data class Device(val id: String) : ShortcutTarget {
        init { require(id.isNotBlank()) }
    }
}

// The launcher can retain a shortcut across renames, removals and process death. Keep only
// a stable reference, and never reinterpret a damaged direct launch as permission to auto-send.
internal data class ClipboardShortcut(val direction: TransferDirection, val target: ShortcutTarget) {
    val id: String
        get() {
            val action = when (direction) {
                TransferDirection.UPLOAD -> UPLOAD
                TransferDirection.DOWNLOAD -> DOWNLOAD
            }
            return when (target) {
                ShortcutTarget.Automatic -> action
                is ShortcutTarget.Device -> "$action:${target.id}"
            }
        }

    companion object {
        private const val UPLOAD = "com.doraemon.windsend.clipboard.UPLOAD"
        private const val DOWNLOAD = "com.doraemon.windsend.clipboard.DOWNLOAD"

        fun parse(id: String?): ClipboardShortcut? {
            if (id == null) return null
            val direction = when (id.substringBefore(':')) {
                UPLOAD -> TransferDirection.UPLOAD
                DOWNLOAD -> TransferDirection.DOWNLOAD
                else -> return null
            }
            val target = if (':' in id) {
                val deviceId = id.substringAfter(':').takeUnless { it.isBlank() } ?: return null
                ShortcutTarget.Device(deviceId)
            } else ShortcutTarget.Automatic
            return ClipboardShortcut(direction, target)
        }
    }
}
