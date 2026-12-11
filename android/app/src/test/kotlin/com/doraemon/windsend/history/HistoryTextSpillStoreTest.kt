package com.doraemon.windsend.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.StandardCharsets

class HistoryTextSpillStoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun storesSmallTextInlineAndSpillsLargeTextToDisk() {
        val spillDir = tempFolder.newFolder("spill")
        val store = HistoryTextSpillStore(
            spillDir = spillDir,
            inlineMaxBytes = 64,
            maxStoredBytes = 256,
            previewMaxChars = 20,
            searchMaxChars = 30,
        )

        val small = store.prepareForStorage("Hello WindSend", peerDeviceName = "Desktop")
        assertEquals("Hello WindSend", small.inlineText)
        assertNull(small.payloadFileName)
        assertEquals("Hello WindSend", small.preview)
        assertEquals(14, small.charCount)
        assertTrue(small.searchText.contains("Desktop"))

        val largeText = "A".repeat(120)
        val spilled = store.prepareForStorage(largeText, peerDeviceName = "Desktop")
        assertNull("Spilled text must not populate inline SQLite column", spilled.inlineText)
        assertNotNull(spilled.payloadFileName)
        assertEquals(20, spilled.preview.length)
        assertEquals(120, spilled.charCount)
        assertEquals(largeText, store.readSpilledText(spilled.payloadFileName))

        // Delete removes the spill file cleanly.
        assertTrue(store.deleteSpilledFile(spilled.payloadFileName))
        assertNull(store.readSpilledText(spilled.payloadFileName))
    }

    @Test
    fun truncatesUtf8CleanlyOnCodePointBoundariesAndRejectsPathTraversal() {
        val spillDir = tempFolder.newFolder("utf8")
        val store = HistoryTextSpillStore(spillDir = spillDir, inlineMaxBytes = 8, maxStoredBytes = 10)

        // Each emoji is 4 UTF-8 bytes; 10-byte cap must fit exactly 2 emojis (8 bytes) without broken surrogates.
        val emojis = "\uD83D\uDE80\uD83D\uDE80\uD83D\uDE80\uD83D\uDE80"
        val prepared = store.prepareForStorage(emojis, peerDeviceName = "Peer")
        val stored = store.readSpilledText(prepared.payloadFileName)
        assertNotNull(stored)
        assertEquals("\uD83D\uDE80\uD83D\uDE80", stored)
        assertTrue(stored!!.toByteArray(StandardCharsets.UTF_8).size <= 10)

        // Reject traversal file names.
        assertNull(store.readSpilledText("../escape.txt"))
        assertNull(store.readSpilledText("nested/file.txt"))
        assertFalse(store.deleteSpilledFile("../escape.txt"))
    }

    @Test
    fun cleansOrphanedAndTempSpillFilesWhilePreservingReferencedOnes() {
        val spillDir = tempFolder.newFolder("orphans")
        val store = HistoryTextSpillStore(spillDir = spillDir, inlineMaxBytes = 4)

        val kept = store.prepareForStorage("keep-this-payload", peerDeviceName = "PC")
        val orphan = store.prepareForStorage("orphan-payload", peerDeviceName = "PC")
        val staleTmp = File(spillDir, "text-stale.txt.tmp").apply { writeText("partial") }
        val unrelated = File(spillDir, "user-note.txt").apply { writeText("untouched") }

        val removed = store.deleteOrphanFiles(setOfNotNull(kept.payloadFileName))
        assertEquals(2, removed)
        assertNotNull(store.readSpilledText(kept.payloadFileName))
        assertNull(store.readSpilledText(orphan.payloadFileName))
        assertFalse(staleTmp.exists())
        assertTrue(unrelated.exists())
    }
}
