package com.doraemon.windsend.shortcut

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.doraemon.windsend.R
import com.doraemon.windsend.transfer.TransferDirection
import java.util.UUID

private const val OPAQUE = 0xFF000000.toInt()
private const val RGB_MASK = 0xFFFFFF
private val hexRgb = Regex("[0-9a-fA-F]{6}")

internal fun parseShortcutColor(input: String): Int? {
    val rgb = input.trim().removePrefix("#")
    return if (hexRgb.matches(rgb)) rgb.toInt(16) or OPAQUE else null
}

internal fun Int.rgbHex() = (this and RGB_MASK).toString(16).padStart(6, '0').uppercase()

// Only stable keys go into launcher metadata. APK resource IDs can change between builds.
internal sealed interface ShortcutArtwork {
    val key: String

    enum class Symbol(
        override val key: String,
        @param:DrawableRes val glyph: Int,
        @param:StringRes val description: Int,
    ) : ShortcutArtwork {
        UP("up", R.drawable.ic_arrow_upward, R.string.shortcut_symbol_up),
        DOWN("down", R.drawable.ic_arrow_downward, R.string.shortcut_symbol_down),
        SEND("send", R.drawable.ic_send, R.string.common_send),
        COPY("copy", R.drawable.ic_content_copy, R.string.device_action_copy),
        PASTE("paste", R.drawable.ic_content_paste, R.string.text_composer_paste),
        COMPUTER("computer", R.drawable.ic_computer, R.string.shortcut_symbol_computer),
        CLOUD("cloud", R.drawable.ic_cloud, R.string.shortcut_symbol_cloud),
        FOLDER("folder", R.drawable.ic_folder, R.string.shortcut_symbol_folder),
        STAR("star", R.drawable.ic_star, R.string.shortcut_symbol_star),
        HEART("heart", R.drawable.ic_favorite, R.string.shortcut_symbol_heart),
    }

    data class Photo(val id: UUID) : ShortcutArtwork {
        override val key: String get() = "$PHOTO_PREFIX$id"
    }

    companion object {
        private const val PHOTO_PREFIX = "photo:"

        fun parse(key: String?): ShortcutArtwork? {
            if (key == null) return null
            if (!key.startsWith(PHOTO_PREFIX)) return Symbol.entries.find { it.key == key }
            val uuid = runCatching { UUID.fromString(key.removePrefix(PHOTO_PREFIX)) }.getOrNull() ?: return null
            return Photo(uuid).takeIf { it.key == key }
        }
    }
}

internal data class ShortcutAppearance(
    val customName: String?,
    val background: Int,
    val artwork: ShortcutArtwork,
) {
    fun label(defaultLabel: String): String = customName ?: defaultLabel

    companion object {
        fun default(direction: TransferDirection) = when (direction) {
            TransferDirection.UPLOAD -> ShortcutAppearance(null, 0xFF355AC5.toInt(), ShortcutArtwork.Symbol.UP)
            TransferDirection.DOWNLOAD -> ShortcutAppearance(null, 0xFF00796B.toInt(), ShortcutArtwork.Symbol.DOWN)
        }

        fun restore(
            direction: TransferDirection,
            name: String?,
            rgb: String?,
            artworkKey: String?,
        ): ShortcutAppearance {
            val fallback = default(direction)
            return ShortcutAppearance(
                customName = name?.trim()?.takeIf { it.isNotEmpty() },
                background = rgb?.let(::parseShortcutColor) ?: fallback.background,
                artwork = ShortcutArtwork.parse(artworkKey) ?: fallback.artwork,
            )
        }
    }
}

// Launchers truncate at the end. The recipient must survive even on a narrow grid.
internal fun TransferDirection.deviceLabel(name: String): String = when (this) {
    TransferDirection.UPLOAD -> "$name \u2191"
    TransferDirection.DOWNLOAD -> "$name \u2193"
}

internal val TransferDirection.glyph: Int
    get() = if (this == TransferDirection.UPLOAD) R.drawable.ic_arrow_upward else R.drawable.ic_arrow_downward

internal val TransferDirection.clipboardLabel: Int
    get() = if (this == TransferDirection.UPLOAD) R.string.shortcut_auto_send else R.string.shortcut_auto_get

internal val TransferDirection.label: Int
    get() = if (this == TransferDirection.UPLOAD) R.string.shortcut_upload else R.string.shortcut_download
