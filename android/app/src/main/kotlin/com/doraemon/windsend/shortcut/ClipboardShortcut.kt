package com.doraemon.windsend.shortcut

import com.doraemon.windsend.transfer.TransferDirection

internal sealed interface ShortcutTarget {
    data object Automatic : ShortcutTarget
    data object Choose : ShortcutTarget
    data class Device(val id: String) : ShortcutTarget {
        init { require(id.isNotBlank()) }
    }

    val suffix: String
        get() = when (this) {
            Automatic -> ""
            Choose -> CHOOSE_SUFFIX
            is Device -> ":$id"
        }

    companion object {
        private const val CHOOSE_SUFFIX = ".CHOOSE"

        fun parse(suffix: String): ShortcutTarget? = when {
            suffix.isEmpty() -> Automatic
            suffix == CHOOSE_SUFFIX -> Choose
            suffix.startsWith(':') -> suffix.drop(1).takeIf { it.isNotBlank() }?.let(::Device)
            else -> null
        }
    }
}

// The launcher can retain a shortcut across renames, removals and process death. Keep only
// a stable reference, and never reinterpret a damaged direct launch as permission to auto-send.
internal data class ClipboardShortcut(val direction: TransferDirection, val target: ShortcutTarget) {
    val id: String get() = direction.action + target.suffix

    companion object {
        const val SOLE_DEVICE = "com.doraemon.windsend.shortcut.SOLE_DEVICE"
        private val TransferDirection.action: String
            get() = when (this) {
                TransferDirection.UPLOAD -> "com.doraemon.windsend.clipboard.UPLOAD"
                TransferDirection.DOWNLOAD -> "com.doraemon.windsend.clipboard.DOWNLOAD"
            }

        fun parse(id: String?): ClipboardShortcut? {
            if (id == null) return null
            val direction = TransferDirection.entries.find { id.startsWith(it.action) } ?: return null
            val target = ShortcutTarget.parse(id.removePrefix(direction.action)) ?: return null
            return ClipboardShortcut(direction, target)
        }
    }
}
