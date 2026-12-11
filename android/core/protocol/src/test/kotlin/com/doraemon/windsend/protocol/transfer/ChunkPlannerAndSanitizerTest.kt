package com.doraemon.windsend.protocol.transfer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

class ChunkPlannerAndSanitizerTest {
    @Test
    fun `empty file produces single zero-length chunk`() {
        val chunks = ChunkPlanner.plan(
            fileSize = 0L,
            supportsRandomAccess = true,
            maxConcurrency = 10,
            minPartBytes = 1024L,
        )
        assertEquals(listOf(ChunkRange(0L, 0L)), chunks)
    }

    @Test
    fun `small and non-seekable files stay single chunk`() {
        assertEquals(
            listOf(ChunkRange(0L, 1_500L)),
            ChunkPlanner.plan(
                fileSize = 1_500L,
                supportsRandomAccess = true,
                maxConcurrency = 8,
                minPartBytes = 1_000L,
            ),
        )
        assertEquals(
            listOf(ChunkRange(0L, 100_000L)),
            ChunkPlanner.plan(
                fileSize = 100_000L,
                supportsRandomAccess = false,
                maxConcurrency = 8,
                minPartBytes = 1_000L,
            ),
        )
    }

    @Test
    fun `large seekable files split contiguously up to maxConcurrency`() {
        val sizes = listOf(2_000L, 9_999L, 100_003L, 1024L * 1024L * 77 + 13)
        for (size in sizes) {
            val chunks = ChunkPlanner.plan(
                fileSize = size,
                supportsRandomAccess = true,
                maxConcurrency = 6,
                minPartBytes = 1_000L,
            )
            assertTrue(chunks.size in 2..6, "Expected 2..6 chunks for size=$size, got ${chunks.size}")
            assertEquals(0L, chunks.first().start)
            assertEquals(size, chunks.last().end)
            for (i in 0 until chunks.lastIndex) {
                assertEquals(chunks[i].end, chunks[i + 1].start)
                assertTrue(chunks[i].length > 0L)
            }
            assertEquals(size, chunks.sumOf { it.length })
        }
    }

    @Test
    fun `path sanitizer neutralizes traversal, backslashes, and illegal characters`() {
        assertEquals("photo.jpg", TransferPathSanitizer.sanitizeFileName("photo.jpg"))
        assertEquals("a_b_c.txt", TransferPathSanitizer.sanitizeFileName("a:b?c.txt"))
        assertEquals("fallback.bin", TransferPathSanitizer.sanitizeFileName("...", fallback = "fallback.bin"))
        assertEquals("fallback.bin", TransferPathSanitizer.sanitizeFileName("   ", fallback = "fallback.bin"))

        assertEquals(
            "Trip/Day1/photo.jpg",
            TransferPathSanitizer.joinRelativePath("Trip", "../Day1\\./photo.jpg"),
        )
        assertEquals(
            "report.pdf",
            TransferPathSanitizer.joinRelativePath("", "/report.pdf"),
        )
    }

    @Test
    fun `path sanitizer preserves Unix dotfiles while trimming Windows trailing dots`() {
        assertEquals(".gitignore", TransferPathSanitizer.sanitizeFileName(".gitignore"))
        assertEquals(".env", TransferPathSanitizer.sanitizeFileName(".env"))
        assertEquals(".env.local", TransferPathSanitizer.sanitizeFileName(".env.local"))
        assertEquals("report", TransferPathSanitizer.sanitizeFileName("report..."))
        assertEquals("report", TransferPathSanitizer.sanitizeFileName("report. "))
        assertEquals("fallback", TransferPathSanitizer.sanitizeFileName(".", fallback = "fallback"))
        assertEquals("fallback", TransferPathSanitizer.sanitizeFileName("..", fallback = "fallback"))
        assertEquals(
            ".github/workflows/.env",
            TransferPathSanitizer.joinRelativePath(".github", "workflows", ".env"),
        )
        assertFalse(TransferPathSanitizer.isImageFileName(".png"))
        assertFalse(TransferPathSanitizer.isVideoFileName(".ts"))
        assertTrue(TransferPathSanitizer.isImageFileName("shot.avif"))
        assertTrue(TransferPathSanitizer.isImageFileName("icon.ico"))
    }

    @Test
    fun `progress throttler limits emission rate and computes rolling throughput`() {
        val throttler = ProgressThrottler(minIntervalMs = 100L, speedWindowMs = 1_000L)

        val first = throttler.recordAndMaybeEmit(
            nowNanos = msToNanos(0L),
            transferredBytes = 0L,
            totalBytes = 10_000L,
            completedFiles = 0,
            totalFiles = 1,
            currentFileName = "video.mp4",
            activeConnections = 2,
        )
        assertNotNull(first)
        assertEquals(0L, first!!.bytesPerSecond)

        val suppressed = throttler.recordAndMaybeEmit(
            nowNanos = msToNanos(50L),
            transferredBytes = 1_000L,
            totalBytes = 10_000L,
            completedFiles = 0,
            totalFiles = 1,
            currentFileName = "video.mp4",
            activeConnections = 2,
        )
        assertNull(suppressed)

        val emitted = throttler.recordAndMaybeEmit(
            nowNanos = msToNanos(500L),
            transferredBytes = 5_000L,
            totalBytes = 10_000L,
            completedFiles = 0,
            totalFiles = 1,
            currentFileName = "video.mp4",
            activeConnections = 2,
        )
        assertNotNull(emitted)
        assertEquals(10_000L, emitted!!.bytesPerSecond)
        assertEquals(0.5f, emitted.fraction, 0.001f)

        val forced = throttler.recordAndMaybeEmit(
            nowNanos = msToNanos(520L),
            transferredBytes = 10_000L,
            totalBytes = 10_000L,
            completedFiles = 1,
            totalFiles = 1,
            currentFileName = "video.mp4",
            activeConnections = 1,
            force = true,
        )
        assertNotNull(forced)
        assertEquals(1.0f, forced!!.fraction, 0.001f)
    }

    @Test
    fun `batch path deduplicator resolves duplicate files, case collisions, dotfiles, and folders`() {
        val dedup = BatchPathDeduplicator()

        // Flat multi-file collisions follow name(1).ext convention and skip pre-existing numbered names.
        assertEquals(
            DeduplicatedRelativePath("IMG_0001.jpg", "IMG_0001.jpg", wasRenamed = false),
            dedup.reserveFilePath("IMG_0001.jpg"),
        )
        assertEquals(
            DeduplicatedRelativePath("IMG_0001(1).jpg", "IMG_0001(1).jpg", wasRenamed = false),
            dedup.reserveFilePath("IMG_0001(1).jpg"),
        )
        assertEquals(
            DeduplicatedRelativePath("IMG_0001(2).jpg", "IMG_0001(2).jpg", wasRenamed = true),
            dedup.reserveFilePath("IMG_0001.jpg"),
        )
        // Case-insensitive collision (Windows/macOS desktop target).
        assertEquals(
            DeduplicatedRelativePath("img_0001(3).JPG", "img_0001(3).JPG", wasRenamed = true),
            dedup.reserveFilePath("img_0001.JPG"),
        )

        // Extensionless files & Unix dotfiles keep leading dot intact.
        assertEquals(
            DeduplicatedRelativePath(".env", ".env", wasRenamed = false),
            dedup.reserveFilePath(".env"),
        )
        assertEquals(
            DeduplicatedRelativePath(".env(1)", ".env(1)", wasRenamed = true),
            dedup.reserveFilePath(".env"),
        )
        assertEquals(
            DeduplicatedRelativePath(".env.local", ".env.local", wasRenamed = false),
            dedup.reserveFilePath(".env.local"),
        )
        assertEquals(
            DeduplicatedRelativePath(".env(1).local", ".env(1).local", wasRenamed = true),
            dedup.reserveFilePath(".env.local"),
        )
        assertEquals(
            DeduplicatedRelativePath("README", "README", wasRenamed = false),
            dedup.reserveFilePath("README"),
        )
        assertEquals(
            DeduplicatedRelativePath("README(1)", "README(1)", wasRenamed = true),
            dedup.reserveFilePath("README"),
        )

        // Nested folder siblings keep parent path intact; directories do not split dots as extensions.
        assertEquals(
            DeduplicatedRelativePath("Trip/photo.png", "photo.png", wasRenamed = false),
            dedup.reserveFilePath("Trip/photo.png"),
        )
        assertEquals(
            DeduplicatedRelativePath("Trip/photo(1).png", "photo(1).png", wasRenamed = true),
            dedup.reserveFilePath("Trip/photo.png"),
        )
        assertEquals(
            DeduplicatedRelativePath("Backup/v1.0", "v1.0", wasRenamed = false),
            dedup.reserveDirectoryPath("Backup/v1.0"),
        )
        assertEquals(
            DeduplicatedRelativePath("Backup/v1.0(1)", "v1.0(1)", wasRenamed = true),
            dedup.reserveDirectoryPath("Backup/v1.0"),
        )
        // Sibling file with same name as already-reserved directory also avoids collision.
        assertEquals(
            DeduplicatedRelativePath("Backup/v1(1).0", "v1(1).0", wasRenamed = true),
            dedup.reserveFilePath("Backup/v1.0"),
        )
    }

    private fun msToNanos(ms: Long): Long = TimeUnit.MILLISECONDS.toNanos(ms)
}
