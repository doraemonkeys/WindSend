package com.doraemon.windsend.history

import android.media.ExifInterface
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.ui.history.HistoryThumbnailLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class TransferHistoryModelsAndCodecTest {
    @Test
    fun codecRoundTripsPayloadAndCapsStoredItemsWhilePreservingTotals() {
        val rawItems = (1..250).map { idx ->
            HistoryFileItem(
                name = "file_$idx.txt",
                relativePath = "docs/file_$idx.txt",
                sizeBytes = idx * 10L,
                isDirectory = false,
                mimeType = "text/plain",
                locationUri = "content://media/external/downloads/$idx",
                uriAccess = HistoryUriAccess.PERSISTENT,
            )
        } + HistoryFileItem(
            name = "empty_dir",
            relativePath = "docs/empty_dir",
            sizeBytes = 0L,
            isDirectory = true,
            uriAccess = HistoryUriAccess.UNAVAILABLE,
        )

        val payload = HistoryFilesCodec.buildPayload(rawItems, totalBytes = 999_999L)
        assertEquals(HistoryFilesCodec.MAX_STORED_ITEMS, payload.items.size)
        assertEquals(250, payload.totalFileCount)
        assertEquals(1, payload.totalDirectoryCount)
        assertEquals(51, payload.omittedItemCount)

        val encoded = HistoryFilesCodec.encode(payload)
        val decoded = HistoryFilesCodec.decode(encoded)
        assertEquals(payload, decoded)
        assertEquals(HistoryUriAccess.PERSISTENT, decoded.firstItem?.uriAccess)
        assertEquals("docs/file_1.txt", decoded.firstItem?.relativePath)
    }

    @Test
    fun codecToleratesCorruptJsonAndGeneratesCleanSearchTextWithoutJsonKeys() {
        assertEquals(HistoryFilesPayload.EMPTY, HistoryFilesCodec.decode(null))
        assertEquals(HistoryFilesPayload.EMPTY, HistoryFilesCodec.decode("{not-valid-json"))

        val items = listOf(
            HistoryFileItem(
                name = "report.pdf",
                relativePath = "Q4/report.pdf",
                sizeBytes = 4096L,
                mimeType = "application/pdf",
                locationUri = "content://example/1",
                uriAccess = HistoryUriAccess.PERSISTENT,
            ),
        )
        val searchText = HistoryFilesCodec.buildFileSearchText(items, peerDeviceName = "MacBook-Pro")
        assertTrue(searchText.contains("MacBook-Pro"))
        assertTrue(searchText.contains("report.pdf"))
        assertTrue(searchText.contains("Q4/report.pdf"))
        assertFalse("Search text must not contain JSON structure keys", searchText.contains("mimeType"))
        assertFalse("Search text must not contain URI access wire values", searchText.contains("persistent"))
    }

    @Test
    fun classifiesFileTransfersAccuratelyAcrossSingleImageFileFolderAndBatch() {
        val singleImage = listOf(HistoryFileItem(name = "photo.webp", mimeType = "image/webp"))
        val singleFile = listOf(HistoryFileItem(name = "archive.zip", mimeType = "application/zip"))
        val singleDir = listOf(HistoryFileItem(name = "EmptyFolder", isDirectory = true))
        val multiImages = listOf(
            HistoryFileItem(name = "1.png", mimeType = "image/png"),
            HistoryFileItem(name = "2.jpg", mimeType = "image/jpeg"),
        )

        assertEquals(HistoryContentType.IMAGE, HistoryFilesCodec.classifyFileTransferType(singleImage))
        assertEquals(HistoryContentType.FILE, HistoryFilesCodec.classifyFileTransferType(singleFile))
        assertEquals(HistoryContentType.BATCH, HistoryFilesCodec.classifyFileTransferType(singleDir))
        assertEquals(HistoryContentType.BATCH, HistoryFilesCodec.classifyFileTransferType(multiImages))
    }

    @Test
    fun groupsCalendarDatesAcrossTodayYesterdayLast7DaysAndOlderYears() {
        val zone = ZoneId.of("UTC")
        fun epochOf(year: Int, month: Int, day: Int, hour: Int = 12): Long {
            return LocalDateTime.of(year, month, day, hour, 0).atZone(zone).toInstant().toEpochMilli()
        }

        val nowMs = epochOf(2026, 12, 11, 18)
        val entries = listOf(
            sampleEntry(id = 1L, ts = epochOf(2026, 12, 11, 9)),
            sampleEntry(id = 2L, ts = epochOf(2026, 12, 10, 23)),
            sampleEntry(id = 3L, ts = epochOf(2026, 12, 5, 10)),
            sampleEntry(id = 4L, ts = epochOf(2026, 11, 20, 10)),
            sampleEntry(id = 5L, ts = epochOf(2025, 12, 31, 23)),
        )

        val sections = HistoryDateGrouper.group(entries, nowEpochMs = nowMs, zoneId = zone)
        assertEquals(5, sections.size)
        assertEquals(HistoryDateBucket.Today, sections[0].bucket)
        assertEquals(HistoryDateBucket.Yesterday, sections[1].bucket)
        assertEquals(HistoryDateBucket.Last7Days, sections[2].bucket)
        assertEquals(
            HistoryDateBucket.SpecificDate(LocalDate.of(2026, 11, 20), isCurrentYear = true),
            sections[3].bucket,
        )
        assertEquals(
            HistoryDateBucket.SpecificDate(LocalDate.of(2025, 12, 31), isCurrentYear = false),
            sections[4].bucket,
        )
    }

    @Test
    fun resolvesLivePeerNameAndFallsBackToSnapshotWhenDeleted() {
        val entry = sampleEntry(id = 10L, ts = 1000L, peerId = "dev-uuid", peerName = "OldName")
        val renamedProfile = DeviceProfile(
            id = "dev-uuid",
            name = "Workstation",
            ip = "192.168.1.5",
            secretKeyHex = "11".repeat(32),
            trustedCertificatePem = "-----BEGIN CERTIFICATE-----\nA\n-----END CERTIFICATE-----",
        )
        assertEquals("Workstation", entry.resolvePeerDisplayName(mapOf(renamedProfile.id to renamedProfile)))
        assertEquals("OldName", entry.resolvePeerDisplayName(emptyMap()))
    }

    @Test
    fun escapesSqlLikeWildcardsAndComputesThumbnailSampleSizes() {
        assertEquals("""100\%\_a\\b""", SqliteTransferHistoryStore.escapeLikePattern("""100%_a\b"""))
        assertEquals(1, HistoryThumbnailLoader.computeInSampleSize(192, 192, 192))
        assertEquals(2, HistoryThumbnailLoader.computeInSampleSize(400, 400, 192))
        assertEquals(16, HistoryThumbnailLoader.computeInSampleSize(4000, 3000, 200))
    }

    @Test
    fun computesScaledPreviewDimensionsWithoutUpscaling() {
        assertEquals(2048 to 1536, HistoryThumbnailLoader.computeScaledTargetSize(4000, 3000, 2048))
        assertEquals(1536 to 2048, HistoryThumbnailLoader.computeScaledTargetSize(3000, 4000, 2048))
        assertEquals(800 to 600, HistoryThumbnailLoader.computeScaledTargetSize(800, 600, 2048))
        assertEquals(100 to 1, HistoryThumbnailLoader.computeScaledTargetSize(10_000, 10, 100))
        assertEquals(0 to 0, HistoryThumbnailLoader.computeScaledTargetSize(0, 0, 2048))
    }

    @Test
    fun mapsAllEightExifOrientationsToExact2DTransforms() {
        fun applyTransform(orientation: Int, x: Int, y: Int): Pair<Int, Int> {
            val t = HistoryThumbnailLoader.resolveExifTransform(orientation)
            val fx = if (t.flipHorizontal) -x else x
            val fy = y
            return when (t.rotationDegrees.toInt()) {
                0 -> fx to fy
                90 -> -fy to fx
                180 -> -fx to -fy
                270 -> fy to -fx
                else -> error("Unexpected rotation ${t.rotationDegrees}")
            }
        }

        // Verify all 8 standard EXIF orientations on an asymmetric test point (2, 3).
        assertTrue(HistoryThumbnailLoader.resolveExifTransform(ExifInterface.ORIENTATION_UNDEFINED).isIdentity)
        assertEquals(2 to 3, applyTransform(ExifInterface.ORIENTATION_NORMAL, 2, 3))
        assertEquals(-2 to 3, applyTransform(ExifInterface.ORIENTATION_FLIP_HORIZONTAL, 2, 3))
        assertEquals(-2 to -3, applyTransform(ExifInterface.ORIENTATION_ROTATE_180, 2, 3))
        assertEquals(2 to -3, applyTransform(ExifInterface.ORIENTATION_FLIP_VERTICAL, 2, 3))
        assertEquals(3 to 2, applyTransform(ExifInterface.ORIENTATION_TRANSPOSE, 2, 3))
        assertEquals(-3 to 2, applyTransform(ExifInterface.ORIENTATION_ROTATE_90, 2, 3))
        assertEquals(-3 to -2, applyTransform(ExifInterface.ORIENTATION_TRANSVERSE, 2, 3))
        assertEquals(3 to -2, applyTransform(ExifInterface.ORIENTATION_ROTATE_270, 2, 3))
    }

    @Test
    fun retentionPolicyDetectsTighteningAcrossFiniteAndUnlimitedBounds() {
        val defaultPolicy = HistoryRetentionPolicy(maxDays = 30, maxCount = 1_000)
        val unlimited = HistoryRetentionPolicy(maxDays = 0, maxCount = 0)

        assertTrue(HistoryRetentionPolicy(maxDays = 7, maxCount = 1_000).isStricterThan(defaultPolicy))
        assertTrue(HistoryRetentionPolicy(maxDays = 30, maxCount = 100).isStricterThan(defaultPolicy))
        assertTrue(HistoryRetentionPolicy(maxDays = 30, maxCount = 0).isStricterThan(unlimited))
        assertTrue(HistoryRetentionPolicy(maxDays = 0, maxCount = 500).isStricterThan(unlimited))

        assertFalse(defaultPolicy.isStricterThan(defaultPolicy))
        assertFalse(HistoryRetentionPolicy(maxDays = 90, maxCount = 1_000).isStricterThan(defaultPolicy))
        assertFalse(HistoryRetentionPolicy(maxDays = 0, maxCount = 1_000).isStricterThan(defaultPolicy))
        assertFalse(HistoryRetentionPolicy(maxDays = 30, maxCount = 5_000).isStricterThan(defaultPolicy))
        assertFalse(HistoryRetentionPolicy(maxDays = 30, maxCount = 0).isStricterThan(defaultPolicy))
        assertFalse(unlimited.isStricterThan(defaultPolicy))
        assertFalse(unlimited.isStricterThan(unlimited))
    }

    private fun sampleEntry(
        id: Long,
        ts: Long,
        peerId: String = "dev-1",
        peerName: String = "Desktop",
    ): TransferHistoryEntry {
        return TransferHistoryEntry(
            id = id,
            createdAtEpochMs = ts,
            direction = HistoryDirection.OUTGOING,
            contentType = HistoryContentType.TEXT,
            peerDeviceId = peerId,
            peerDeviceName = peerName,
            dataSizeBytes = 5L,
            isPinned = false,
            textPreview = "hello",
            textCharCount = 5,
        )
    }
}
