package com.doraemon.windsend.history

import android.media.ExifInterface
import com.doraemon.windsend.protocol.PathType
import com.doraemon.windsend.protocol.RouteTransferInfo
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transfer.DownloadPlan
import com.doraemon.windsend.protocol.transfer.DownloadResult
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import com.doraemon.windsend.transfer.TransferHistoryMapper
import com.doraemon.windsend.platform.SampledImageDecoder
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
        assertEquals(1, SampledImageDecoder.computeInSampleSize(192, 192, 192))
        assertEquals(2, SampledImageDecoder.computeInSampleSize(400, 400, 192))
        assertEquals(16, SampledImageDecoder.computeInSampleSize(4000, 3000, 200))
    }

    @Test
    fun computesScaledPreviewDimensionsWithoutUpscaling() {
        assertEquals(2048 to 1536, SampledImageDecoder.computeScaledTargetSize(4000, 3000, 2048))
        assertEquals(1536 to 2048, SampledImageDecoder.computeScaledTargetSize(3000, 4000, 2048))
        assertEquals(800 to 600, SampledImageDecoder.computeScaledTargetSize(800, 600, 2048))
        assertEquals(100 to 1, SampledImageDecoder.computeScaledTargetSize(10_000, 10, 100))
        assertEquals(0 to 0, SampledImageDecoder.computeScaledTargetSize(0, 0, 2048))
    }

    @Test
    fun mapsAllEightExifOrientationsToExact2DTransforms() {
        fun applyTransform(orientation: Int, x: Int, y: Int): Pair<Int, Int> {
            val t = SampledImageDecoder.resolveExifTransform(orientation)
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
        assertTrue(SampledImageDecoder.resolveExifTransform(ExifInterface.ORIENTATION_UNDEFINED).isIdentity)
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

    @Test
    fun onlyOriginalStandaloneDownloadsSurviveAsLocalCopyTargets() {
        for ((name, mime) in listOf("note.txt" to "text/plain", "data.bin" to "application/octet-stream", "a.png" to "image/png")) {
            val plan = DownloadPlan.fromServerItems(listOf(RouteTransferInfo("/desktop/$name", 10L, PathType.FILE)))
            val item = SavedDownloadItem(name, name, 10L, plan.files.single().bucket, "content://saved/$name", mime)
            val result = DownloadResult(
                fileCount = 1, createdDirectoryCount = 0, totalBytes = 10L, elapsedMs = 1L,
                averageBytesPerSecond = 10L, peakConnections = 1, reusedSessions = 0,
                connectionMode = ConnectionMode.DIRECT, savedItems = listOf(item),
            )
            fun entry(request: DownloadPlan): TransferHistoryEntry {
                val mapped = TransferHistoryMapper.fromDownloadResult(request, result)
                val payload = HistoryFilesCodec.buildPayload(mapped.items, result.totalBytes)
                return TransferHistoryEntry(
                    1, 0, HistoryDirection.INCOMING, HistoryFilesCodec.classifyFileTransferType(payload),
                    "dev", "Laptop", result.totalBytes, false,
                    filesPayload = HistoryFilesCodec.decode(HistoryFilesCodec.encode(payload)),
                )
            }

            val standalone = entry(plan)
            assertEquals(item, standalone.standaloneDownload)
            assertEquals(null, standalone.copy(direction = HistoryDirection.OUTGOING).standaloneDownload)
            // MediaStore may omit every directory even though the original request was a folder.
            assertEquals(null, entry(plan.copy(directories = listOf("folder"))).standaloneDownload)
            val nested = plan.files.single().copy(relativeParentDir = "folder")
            assertEquals(null, entry(DownloadPlan(listOf(nested))).standaloneDownload)
            val encoded = HistoryFilesCodec.encode(standalone.filesPayload)
            val unknown = HistoryFilesCodec.decode(encoded.replace(item.bucket.name, "UNKNOWN_BUCKET"))
            assertEquals(HistoryFileOrigin.Unspecified, unknown.items.single().origin)
            assertEquals(null, standalone.copy(filesPayload = unknown).standaloneDownload)
        }
    }

    @Test
    fun downloadHistoryMapperPreservesExactCountsAndOmittedItemsPastCapAndSkipsMediaStoreEmptyDirs() {
        // 1. Download of 260 files where FileDownloader tracked 200 savedItems -> exact 260 count, 60 omitted.
        val serverItems = (1..260).map { idx ->
            RouteTransferInfo(
                remotePath = "C:/Batch/file_$idx.bin",
                size = 100L,
                type = PathType.FILE,
                savePath = "Batch",
            )
        } + RouteTransferInfo(
            remotePath = "C:/Batch",
            size = 0L,
            type = PathType.DIR,
            savePath = "",
        )
        val plan = DownloadPlan.fromServerItems(serverItems)
        val trackedSaved = plan.files.take(200).mapIndexed { idx, entry ->
            SavedDownloadItem(
                displayName = entry.fileName,
                relativePath = entry.relativePath,
                sizeBytes = entry.sizeBytes,
                bucket = entry.bucket,
                locationUri = "content://media/external/downloads/${idx + 1}",
                mimeType = "application/octet-stream",
            )
        }
        val largeResult = DownloadResult(
            fileCount = 260,
            createdDirectoryCount = 1,
            createdEmptyDirectoryCount = 0,
            skippedEmptyDirectoryCount = 0,
            totalBytes = 26_000L,
            elapsedMs = 1_000L,
            averageBytesPerSecond = 26_000L,
            peakConnections = 4,
            reusedSessions = 256,
            connectionMode = ConnectionMode.DIRECT,
            savedItems = trackedSaved,
        )

        val mappedLarge = TransferHistoryMapper.fromDownloadResult(plan, largeResult)
        val largePayload = HistoryFilesCodec.buildPayload(
            items = mappedLarge.items,
            totalBytes = largeResult.totalBytes,
            totalFileCount = mappedLarge.totalFileCount,
            totalDirectoryCount = mappedLarge.totalDirectoryCount,
        )
        assertEquals(HistoryFilesCodec.MAX_STORED_ITEMS, largePayload.items.size)
        assertEquals(260, largePayload.totalFileCount)
        assertEquals(0, largePayload.totalDirectoryCount)
        assertEquals(60, largePayload.omittedItemCount)
        assertEquals(HistoryContentType.BATCH, HistoryFilesCodec.classifyFileTransferType(largePayload))

        // 2. Backfill when savedItems < MAX_STORED_ITEMS (e.g. 50 tracked out of 80 files).
        val partialResult = largeResult.copy(
            fileCount = 80,
            savedItems = trackedSaved.take(50),
        )
        val plan80 = DownloadPlan(files = plan.files.take(80), directories = listOf("Batch"))
        val mapped80 = TransferHistoryMapper.fromDownloadResult(plan80, partialResult)
        val payload80 = HistoryFilesCodec.buildPayload(
            items = mapped80.items,
            totalBytes = 8_000L,
            totalFileCount = mapped80.totalFileCount,
            totalDirectoryCount = mapped80.totalDirectoryCount,
        )
        assertEquals(80, payload80.items.size)
        assertEquals(80, payload80.totalFileCount)
        assertEquals(0, payload80.omittedItemCount)
        assertEquals(50, payload80.items.count { it.uriAccess == HistoryUriAccess.PERSISTENT })
        assertEquals(30, payload80.items.count { it.uriAccess == HistoryUriAccess.UNAVAILABLE })

        // 3. Mixed folder under MediaStore vs SAF: MediaStore-skipped empty dirs must NOT be recorded.
        val mixedPlan = DownloadPlan.fromServerItems(
            listOf(
                RouteTransferInfo("C:/Proj", 0L, PathType.DIR, ""),
                RouteTransferInfo("C:/Proj/empty_sub", 0L, PathType.DIR, "Proj/empty_sub"),
                RouteTransferInfo("C:/Proj/a.txt", 12L, PathType.FILE, "Proj"),
            ),
        )
        val savedOne = listOf(
            SavedDownloadItem(
                displayName = "a.txt",
                relativePath = "Proj/a.txt",
                sizeBytes = 12L,
                bucket = DownloadTargetBucket.FILES,
                locationUri = "content://media/1",
                mimeType = "text/plain",
            ),
        )
        val mediaStoreMapped = TransferHistoryMapper.fromDownloadResult(
            plan = mixedPlan,
            result = largeResult.copy(
                fileCount = 1,
                createdDirectoryCount = 1,
                createdEmptyDirectoryCount = 0,
                skippedEmptyDirectoryCount = 1,
                savedItems = savedOne,
            ),
        )
        assertEquals(1, mediaStoreMapped.totalFileCount)
        assertEquals(0, mediaStoreMapped.totalDirectoryCount)
        assertFalse(mediaStoreMapped.items.any { it.isDirectory })

        val safMapped = TransferHistoryMapper.fromDownloadResult(
            plan = mixedPlan,
            result = largeResult.copy(
                fileCount = 1,
                createdDirectoryCount = 2,
                createdEmptyDirectoryCount = 1,
                skippedEmptyDirectoryCount = 0,
                savedItems = savedOne,
            ),
        )
        assertEquals(1, safMapped.totalFileCount)
        assertEquals(1, safMapped.totalDirectoryCount)
        assertEquals(listOf("Proj/empty_sub"), safMapped.items.filter { it.isDirectory }.map { it.relativePath })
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
