package com.doraemon.windsend.shortcut

import com.doraemon.windsend.transfer.TransferDirection.DOWNLOAD
import com.doraemon.windsend.transfer.TransferDirection.UPLOAD
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShortcutAppearanceTest {
    @Test
    fun defaultLabelsLeadWithTheRecipientOnNarrowLaunchers() {
        assertEquals("Office ↑", UPLOAD.deviceLabel("Office"))
        assertEquals("书房 ↓", DOWNLOAD.deviceLabel("书房"))
        assertNotEquals(UPLOAD.deviceLabel("Laptop").take(6), UPLOAD.deviceLabel("Office").take(6))
    }

    @Test
    fun uncustomizedShortcutsUseDirectionDefaultsAndFollowDeviceRenames() {
        val upload = ShortcutAppearance.restore(UPLOAD, null, null, null)
        val download = ShortcutAppearance.restore(DOWNLOAD, "  ", null, null)
        assertEquals(ShortcutArtwork.Symbol.UP, upload.artwork)
        assertEquals(ShortcutArtwork.Symbol.DOWN, download.artwork)
        assertNotEquals(upload.background, download.background)
        assertEquals("Download · Home", download.label("Download · Home"))
        assertEquals("下载 · 书房", download.label("下载 · 书房"))
    }

    @Test
    fun explicitNameIsPreservedAcrossDeviceRenameAndLocaleChanges() {
        val style = ShortcutAppearance.restore(UPLOAD, "  办公室 📋 ", "#0044fe", "star")
        assertEquals("办公室 📋", style.label("Upload · Office"))
        assertEquals("办公室 📋", style.label("上传 · 电脑"))
        assertEquals(0xff0044fe.toInt(), style.background)
        assertEquals(ShortcutArtwork.Symbol.STAR, style.artwork)
    }

    @Test
    fun colorKeepsLeadingZerosAndIsAlwaysOpaque() {
        assertEquals("00000A", parseShortcutColor("  #00000a ")?.rgbHex())
        assertEquals(0xff000000.toInt(), parseShortcutColor("000000"))
        assertEquals(-1, parseShortcutColor("FFFFFF"))
        listOf("", "abc", "FF112233", "##aabbcc", "z12345", "+12345").forEach {
            assertNull(parseShortcutColor(it))
        }
    }

    @Test
    fun launcherMetadataRoundTripsSymbolsAndPhotoWithoutResourceIds() {
        val icons = ShortcutArtwork.Symbol.entries + ShortcutArtwork.Photo(UUID.randomUUID())
        for (icon in icons) {
            val style = ShortcutAppearance("Home", 0xff000080.toInt(), icon)
            assertEquals(style, ShortcutAppearance.restore(DOWNLOAD, style.customName, style.background.rgbHex(), icon.key))
        }
    }

    @Test
    fun unknownMetadataFallsBackIndependentlyForEachField() {
        val defaults = ShortcutAppearance.default(DOWNLOAD)
        val style = ShortcutAppearance.restore(DOWNLOAD, "Desk", "???", "unknown")
        assertEquals(defaults.copy(customName = "Desk"), style)
        assertEquals(ShortcutArtwork.Symbol.CLOUD, ShortcutAppearance.restore(DOWNLOAD, null, null, "cloud").artwork)
        for (key in listOf("photo:", "photo:../test", "photo:1-2-3-4-5")) {
            assertNull(ShortcutArtwork.parse(key))
        }
    }

    @Test
    fun customShortcutNamesNeverReceiveAutomaticOrDirectionPrefixes() {
        val custom = ShortcutAppearance.restore(UPLOAD, "发给主力机", null, null)
        val autoShortcut = ClipboardShortcut(UPLOAD, ShortcutTarget.Automatic)
        val deviceShortcut = ClipboardShortcut(UPLOAD, ShortcutTarget.Device("dev-1"))
        val formatDevice = { action: String, name: String -> "$action · $name" }

        assertEquals(
            ResolvedShortcutLabels("发给主力机", "发给主力机"),
            resolveShortcutLabels(autoShortcut, null, custom, "推送", "推送剪贴板", formatDevice),
        )
        assertEquals(
            ResolvedShortcutLabels("发给主力机", "发给主力机"),
            resolveShortcutLabels(deviceShortcut, "电脑", custom, "推送", "推送剪贴板", formatDevice),
        )

        val defaultStyle = ShortcutAppearance.default(UPLOAD)
        assertEquals(
            ResolvedShortcutLabels("推送", "推送剪贴板"),
            resolveShortcutLabels(autoShortcut, null, defaultStyle, "推送", "推送剪贴板", formatDevice),
        )
        assertEquals(
            ResolvedShortcutLabels("电脑 ↑", "推送 · 电脑"),
            resolveShortcutLabels(deviceShortcut, "电脑", defaultStyle, "推送", "推送剪贴板", formatDevice),
        )
    }

    @Test
    fun refreshLabelsSelfHealsPrefixedCustomNamesAndPreservesCleanShortcuts() {
        val autoShortcut = ClipboardShortcut(UPLOAD, ShortcutTarget.Automatic)
        val deviceShortcut = ClipboardShortcut(UPLOAD, ShortcutTarget.Device("dev-1"))
        val resolver = { shortcut: ClipboardShortcut, name: String?, style: ShortcutAppearance ->
            resolveShortcutLabels(shortcut, name, style, "推送", "推送剪贴板") { action, peer -> "$action · $peer" }
        }
        val custom = ShortcutAppearance.restore(UPLOAD, "发给主力机", null, null)

        assertEquals(
            ResolvedShortcutLabels("发给主力机", "发给主力机"),
            resolveShortcutLabelUpdate(autoShortcut, custom, "自动 · 发给主力机", "自动 · 发给主力机", emptyMap(), resolver),
        )
        assertNull(
            resolveShortcutLabelUpdate(autoShortcut, custom, "发给主力机", "发给主力机", emptyMap(), resolver),
        )
        // Even if the peer was removed, stale prefixed custom labels still self-heal.
        assertEquals(
            ResolvedShortcutLabels("发给主力机", "发给主力机"),
            resolveShortcutLabelUpdate(deviceShortcut, custom, "自动 · 发给主力机", "发给主力机", emptyMap(), resolver),
        )

        val defaultStyle = ShortcutAppearance.default(UPLOAD)
        assertEquals(
            ResolvedShortcutLabels("新电脑 ↑", "推送 · 新电脑"),
            resolveShortcutLabelUpdate(deviceShortcut, defaultStyle, "旧电脑 ↑", "推送 · 旧电脑", mapOf("dev-1" to "新电脑"), resolver),
        )
        assertNull(
            resolveShortcutLabelUpdate(deviceShortcut, defaultStyle, "新电脑 ↑", "推送 · 新电脑", mapOf("dev-1" to "新电脑"), resolver),
        )
        assertNull(
            resolveShortcutLabelUpdate(deviceShortcut, defaultStyle, "旧电脑 ↑", "推送 · 旧电脑", emptyMap(), resolver),
        )
    }
}
