package com.doraemon.windsend.shortcut

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.doraemon.windsend.R
import com.doraemon.windsend.transfer.TransferDirection

// Store the family, never a resource ID or a free-standing arrow that could reverse the action.
internal enum class TilePreset(
    val key: String,
    @param:StringRes val description: Int,
    @param:DrawableRes private val upload: Int,
    @param:DrawableRes private val download: Int,
) {
    CLIPBOARD("clipboard", R.string.tile_clipboard, R.drawable.ic_clipboard_upload, R.drawable.ic_clipboard_download),
    ARROW("arrow", R.string.tile_arrow, R.drawable.ic_arrow_upward, R.drawable.ic_arrow_downward),
    CLOUD("cloud", R.string.shortcut_symbol_cloud, R.drawable.ic_tile_cloud_upload, R.drawable.ic_tile_cloud_download),
    TRAY("tray", R.string.tile_tray, R.drawable.ic_tile_tray_upload, R.drawable.ic_tile_tray_download),
    DEVICE("device", R.string.shortcut_symbol_computer, R.drawable.ic_tile_device_upload, R.drawable.ic_tile_device_download),
    ;

    @DrawableRes
    fun icon(direction: TransferDirection) = when (direction) {
        TransferDirection.UPLOAD -> upload
        TransferDirection.DOWNLOAD -> download
    }
}

internal data class TileAppearance(val name: String = "", val preset: TilePreset = TilePreset.CLIPBOARD) {
    // An empty override follows the localized label even after a change of language.
    fun label(default: String): String = name.trim().ifEmpty { default }

    companion object {
        const val MAX_NAME_LENGTH = 18

        fun restore(name: String?, key: String?): TileAppearance {
            val label = name.orEmpty().replace('\r', ' ').replace('\n', ' ').trim()
            return TileAppearance(
                name = label.takeIf { it.codePointCount(0, it.length) <= MAX_NAME_LENGTH }.orEmpty(),
                preset = TilePreset.entries.find { it.key == key } ?: TilePreset.CLIPBOARD,
            )
        }
    }
}

internal data class TileAppearances(
    val upload: TileAppearance = TileAppearance(),
    val download: TileAppearance = TileAppearance(),
) {
    operator fun get(direction: TransferDirection): TileAppearance = when (direction) {
        TransferDirection.UPLOAD -> upload
        TransferDirection.DOWNLOAD -> download
    }

    fun with(direction: TransferDirection, value: TileAppearance): TileAppearances = when (direction) {
        TransferDirection.UPLOAD -> copy(upload = value)
        TransferDirection.DOWNLOAD -> copy(download = value)
    }
}
