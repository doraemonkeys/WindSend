package com.doraemon.windsend.shortcut

import com.doraemon.windsend.R
import com.doraemon.windsend.transfer.TransferDirection.DOWNLOAD
import com.doraemon.windsend.transfer.TransferDirection.UPLOAD
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class TileAppearanceTest {
    @Test
    fun eachPresetRestoresByStableKeyWithDistinctDirectionalIcons() {
        assertEquals(setOf("clipboard", "arrow", "cloud", "tray", "device"), TilePreset.entries.map { it.key }.toSet())
        for (preset in TilePreset.entries) {
            assertEquals(preset, TileAppearance.restore(null, preset.key).preset)
            assertNotEquals(preset.icon(UPLOAD), preset.icon(DOWNLOAD))
        }
        assertEquals(R.drawable.ic_clipboard_upload, TileAppearance().preset.icon(UPLOAD))
        assertEquals(R.drawable.ic_clipboard_download, TileAppearance().preset.icon(DOWNLOAD))
    }

    @Test
    fun emptyLabelsFollowTheLocaleWhileCustomLabelsSurvivePresetChanges() {
        val style = TileAppearance.restore("  \n ", "cloud")
        assertEquals("Send clipboard", style.label("Send clipboard"))
        assertEquals("推送剪贴板", style.label("推送剪贴板"))
        assertEquals(TilePreset.CLOUD, style.preset)
        val custom = TileAppearance.restore("  My\nPC  ", "missing")
        assertEquals(TilePreset.CLIPBOARD, custom.preset)
        assertEquals("My PC", custom.label("获取剪贴板"))
    }

    @Test
    fun invalidLabelsDoNotDiscardTheIconAndSupplementaryCharactersCountOnce() {
        val name = "📎".repeat(TileAppearance.MAX_NAME_LENGTH)
        assertEquals(name, TileAppearance.restore(name, "tray").name)
        assertEquals(TileAppearance(preset = TilePreset.TRAY), TileAppearance.restore(name + "x", "tray"))
    }

    @Test
    fun editingAndResettingOneDirectionLeavesTheOtherUntouched() {
        val upload = TileAppearance("Send", TilePreset.ARROW)
        val download = TileAppearance("Recv", TilePreset.DEVICE)
        val draft = TileAppearances().with(UPLOAD, upload).with(DOWNLOAD, download)
        assertEquals(upload, draft[UPLOAD])
        assertEquals(download, draft[DOWNLOAD])
        assertEquals(TileAppearances(download = download), draft.with(UPLOAD, TileAppearance()))
        assertEquals(TileAppearances(upload = upload), draft.with(DOWNLOAD, TileAppearance()))
    }
}
