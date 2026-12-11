package com.doraemon.windsend.io

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.history.HistoryFileItem
import com.doraemon.windsend.history.HistoryUriAccess
import com.doraemon.windsend.platform.AndroidClipboardBridge
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.io.ByteArrayByteSource
import com.doraemon.windsend.protocol.io.FileChannelByteSource
import com.doraemon.windsend.protocol.transfer.BatchPathDeduplicator
import com.doraemon.windsend.protocol.transfer.TransferPathSanitizer
import com.doraemon.windsend.protocol.transfer.UploadPlan
import com.doraemon.windsend.protocol.transfer.UploadReadMode
import com.doraemon.windsend.protocol.transfer.UploadSourceEntry
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * Resolved upload payload plus ownership of any rare temporary spool files created for unknown-size
 * virtual/pipe URIs. Always close after upload (and any retry) completes.
 */
class ResolvedUploadBatch(
    val plan: UploadPlan,
    val historyItems: List<HistoryFileItem> = emptyList(),
    private val tempSpoolFiles: List<File> = emptyList(),
    private val onReleaseTempFile: (File) -> Unit = {},
) : Closeable {
    override fun close() {
        for (file in tempSpoolFiles) {
            runCatching { file.delete() }
            onReleaseTempFile(file)
        }
    }
}

interface UploadBatchResolver {
    suspend fun resolveFiles(
        uris: List<Uri>,
        uriAccess: HistoryUriAccess = HistoryUriAccess.TEMPORARY,
    ): ResolvedUploadBatch

    suspend fun resolveFolder(treeUri: Uri): ResolvedUploadBatch

    suspend fun resolveClipboardImage(
        uri: Uri,
        mimeType: String,
        transcodeFallback: suspend () -> ByteArray,
    ): ResolvedUploadBatch
}

/**
 * Resolves Android `content://`, `file://`, and SAF document tree URIs into lazy [UploadPlan]
 * descriptors without copying regular files to app cache or exhausting file descriptors.
 *
 * Performance note:
 * - SAF folder traversal queries `DocumentsContract.buildChildDocumentsUriUsingTree` directly with
 *   a single 5-column projection (1 Binder IPC per directory), avoiding `DocumentFile.listFiles()`
 *   which issues 4-6 IPCs per file.
 * - Unknown-size pipe/virtual URIs (the <1% cloud-provider edge case) spill explicitly to a
 *   cleaned-up temp file only because `windSend-rs` requires upfront `fileSize`/`dataLen`.
 */
class ContentUriUploadResolver(
    context: Context,
    spoolRootDir: File,
    private val diagnostics: DiagnosticRecorder,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : UploadBatchResolver {
    private val appContext: Context = context.applicationContext
    private val contentResolver: ContentResolver = appContext.contentResolver
    private val spoolStore = UploadSpoolStore(contentResolver, spoolRootDir)

    /**
     * Removes orphaned `spool-*.tmp` files left behind by a previous killed/crashed process without
     * touching any spool file currently owned by an active upload.
     */
    suspend fun cleanupOrphanedSpoolFiles(): Int = withContext(ioDispatcher) {
        val removed = spoolStore.cleanupOrphanedFiles()
        if (removed > 0) {
            diagnostics.record(
                level = DiagnosticLevel.DEBUG,
                stage = DiagnosticStage.STORAGE,
                event = "transfer.spool.orphans_cleaned",
                fields = mapOf("count" to removed.toString()),
            )
        }
        removed
    }

    override suspend fun resolveFiles(
        uris: List<Uri>,
        uriAccess: HistoryUriAccess,
    ): ResolvedUploadBatch = withContext(ioDispatcher) {
        val opId = currentDiagnosticOpId()
        val startNanos = System.nanoTime()
        val entries = ArrayList<UploadSourceEntry>(uris.size)
        val historyItems = ArrayList<HistoryFileItem>(uris.size)
        val tempFiles = mutableListOf<File>()
        val deduplicator = BatchPathDeduplicator()
        var duplicateRenamedCount = 0

        try {
            uris.forEachIndexed { index, uri ->
                coroutineContext.ensureActive()
                val meta = queryFileMetadata(uri, fallbackIndex = index + 1)
                val rawEntry = buildEntryForUri(
                    uri = uri,
                    relativePath = meta.displayName,
                    displayName = meta.displayName,
                    cursorSize = meta.sizeBytes,
                    mimeType = meta.mimeType,
                    isVirtualDocument = null,
                    probeSeekable = true,
                    tempFiles = tempFiles,
                    opId = opId,
                )
                // Deduplicate after buildEntryForUri so virtual-document export extensions are
                // already reflected before checking for same-batch collisions.
                val reserved = deduplicator.reserveFilePath(rawEntry.relativePath)
                val entry = if (reserved.wasRenamed) {
                    duplicateRenamedCount++
                    rawEntry.copy(
                        relativePath = reserved.relativePath,
                        displayName = reserved.displayName,
                    )
                } else {
                    rawEntry
                }
                entries.add(entry)
                historyItems.add(
                    HistoryFileItem(
                        name = entry.displayName,
                        relativePath = entry.relativePath,
                        sizeBytes = entry.sizeBytes,
                        isDirectory = false,
                        mimeType = meta.mimeType,
                        locationUri = uri.toString(),
                        uriAccess = uriAccess,
                    ),
                )
            }
        } catch (err: SecurityException) {
            spoolStore.releaseAll(tempFiles)
            throw ProtocolException.StoragePermission("Read permission denied while resolving upload files", err)
        } catch (err: Throwable) {
            spoolStore.releaseAll(tempFiles)
            throw err
        }

        val plan = UploadPlan(files = entries)
        recordResolveComplete(
            sourceType = "files",
            plan = plan,
            startNanos = startNanos,
            opId = opId,
            duplicateRenamedCount = duplicateRenamedCount,
        )
        ResolvedUploadBatch(
            plan = plan,
            historyItems = historyItems,
            tempSpoolFiles = tempFiles,
            onReleaseTempFile = spoolStore::markReleased,
        )
    }

    override suspend fun resolveClipboardImage(
        uri: Uri,
        mimeType: String,
        transcodeFallback: suspend () -> ByteArray,
    ): ResolvedUploadBatch = withContext(ioDispatcher) {
        val opId = currentDiagnosticOpId()
        val startNanos = System.nanoTime()
        val tempFiles = mutableListOf<File>()
        val normalizedMime = AndroidClipboardBridge.normalizeMime(mimeType)
        val effectiveMime = if (AndroidClipboardBridge.isServerSupportedImageMime(normalizedMime)) {
            normalizedMime
        } else {
            sniffUriImageMime(uri)?.takeIf(AndroidClipboardBridge::isServerSupportedImageMime)
                ?: normalizedMime
        }
        val meta = queryFileMetadata(uri, fallbackIndex = 1)
        val ext = AndroidClipboardBridge.extensionForImageMime(effectiveMime)
        val ensuredName = ensureServerImageExtension(
            candidate = meta.displayName,
            fallbackExtension = ext,
        )

        val entry = if (AndroidClipboardBridge.isServerSupportedImageMime(effectiveMime)) {
            try {
                buildEntryForUri(
                    uri = uri,
                    relativePath = ensuredName,
                    displayName = ensuredName,
                    cursorSize = meta.sizeBytes,
                    mimeType = effectiveMime,
                    isVirtualDocument = null,
                    probeSeekable = true,
                    tempFiles = tempFiles,
                    opId = opId,
                )
            } catch (err: SecurityException) {
                spoolStore.releaseAll(tempFiles)
                throw ProtocolException.StoragePermission("Read permission denied for clipboard image", err)
            } catch (err: Throwable) {
                spoolStore.releaseAll(tempFiles)
                throw err
            }
        } else {
            // Transcode HEIC/HEIF/AVIF clipboard images to PNG so desktop windSend-rs can write
            // them directly into the PC clipboard via `image::load_from_memory`.
            val pngBytes = transcodeFallback()
            val pngName = ensureServerImageExtension(
                candidate = meta.displayName.substringBeforeLast('.'),
                fallbackExtension = "png",
            )
            UploadSourceEntry(
                relativePath = pngName,
                displayName = pngName,
                sizeBytes = pngBytes.size.toLong(),
                readMode = UploadReadMode.MEMORY,
                openSource = { ByteArrayByteSource(pngBytes) },
            )
        }

        val plan = UploadPlan(files = listOf(entry))
        recordResolveComplete(
            sourceType = "clipboard_image",
            plan = plan,
            startNanos = startNanos,
            opId = opId,
        )
        val historyItem = HistoryFileItem(
            name = entry.displayName,
            relativePath = entry.relativePath,
            sizeBytes = entry.sizeBytes,
            isDirectory = false,
            mimeType = if (entry.readMode == UploadReadMode.MEMORY) "image/png" else effectiveMime,
            locationUri = uri.toString(),
            uriAccess = HistoryUriAccess.TEMPORARY,
        )
        ResolvedUploadBatch(
            plan = plan,
            historyItems = listOf(historyItem),
            tempSpoolFiles = tempFiles,
            onReleaseTempFile = spoolStore::markReleased,
        )
    }

    private fun ensureServerImageExtension(candidate: String, fallbackExtension: String): String {
        val clean = TransferPathSanitizer.sanitizeFileName(candidate, fallback = "clipboard_image")
        val existingExt = clean.substringAfterLast('.', missingDelimiterValue = "").lowercase()
        if (existingExt in SERVER_CLIPBOARD_IMAGE_EXTENSIONS) {
            return clean
        }
        val base = clean.substringBeforeLast('.').ifBlank { "clipboard_image" }
        return "$base.$fallbackExtension"
    }

    override suspend fun resolveFolder(treeUri: Uri): ResolvedUploadBatch = withContext(ioDispatcher) {
        val opId = currentDiagnosticOpId()
        val startNanos = System.nanoTime()
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootName = queryRootTreeName(treeUri, rootDocId)
        val entries = mutableListOf<UploadSourceEntry>()
        val historyItems = mutableListOf<HistoryFileItem>()
        val emptyDirs = mutableListOf<String>()
        val tempFiles = mutableListOf<File>()
        val deduplicator = BatchPathDeduplicator()
        var duplicateRenamedCount = 0

        deduplicator.reserveDirectoryPath(rootName)
        val queue = ArrayDeque<DirWork>()
        queue.addLast(DirWork(documentId = rootDocId, relativeDirPath = rootName))

        try {
            while (queue.isNotEmpty()) {
                coroutineContext.ensureActive()
                val current = queue.removeFirst()
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                    treeUri,
                    current.documentId,
                )
                var childCount = 0
                contentResolver.query(childrenUri, TREE_CHILD_PROJECTION, null, null, null)?.use { cursor ->
                    val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                    val flagsIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)

                    while (cursor.moveToNext()) {
                        coroutineContext.ensureActive()
                        if (idIdx < 0) continue
                        val childDocId = cursor.getString(idIdx) ?: continue
                        val rawName = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                        val mimeType = if (mimeIdx >= 0) cursor.getString(mimeIdx) else null
                        val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else null
                        val flags = if (flagsIdx >= 0 && !cursor.isNull(flagsIdx)) cursor.getInt(flagsIdx) else 0

                        childCount++
                        if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                            val dirName = TransferPathSanitizer.sanitizeFileName(
                                rawName,
                                fallback = "folder_$childCount",
                            )
                            val childRelativeDir = TransferPathSanitizer.joinRelativePath(
                                current.relativeDirPath,
                                dirName,
                            )
                            val reservedDir = deduplicator.reserveDirectoryPath(childRelativeDir)
                            if (reservedDir.wasRenamed) {
                                duplicateRenamedCount++
                            }
                            queue.addLast(DirWork(documentId = childDocId, relativeDirPath = reservedDir.relativePath))
                        } else {
                            val displayName = resolveDisplayName(
                                rawName = rawName,
                                uri = null,
                                mimeType = mimeType,
                                fallbackIndex = entries.size + 1,
                            )
                            val relativePath = TransferPathSanitizer.joinRelativePath(
                                current.relativeDirPath,
                                displayName,
                            )
                            val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childDocId)
                            val isVirtual = (flags and DocumentsContract.Document.FLAG_VIRTUAL_DOCUMENT) != 0
                            // Avoid per-file openFileDescriptor Binder IPCs inside large folders when
                            // SAF already reports a non-virtual file with a positive byte size.
                            // Probe 0-byte entries because some cloud/pipe providers use SIZE = 0 to
                            // signal unknown length rather than a genuinely empty file.
                            val needsProbe = isVirtual || size == null || size <= 0L
                            val rawEntry = buildEntryForUri(
                                uri = childUri,
                                relativePath = relativePath,
                                displayName = displayName,
                                cursorSize = size,
                                mimeType = mimeType,
                                isVirtualDocument = isVirtual,
                                probeSeekable = needsProbe,
                                tempFiles = tempFiles,
                                opId = opId,
                            )
                            val reservedFile = deduplicator.reserveFilePath(rawEntry.relativePath)
                            val entry = if (reservedFile.wasRenamed) {
                                duplicateRenamedCount++
                                rawEntry.copy(
                                    relativePath = reservedFile.relativePath,
                                    displayName = reservedFile.displayName,
                                )
                            } else {
                                rawEntry
                            }
                            entries.add(entry)
                            historyItems.add(
                                HistoryFileItem(
                                    name = entry.displayName,
                                    relativePath = entry.relativePath,
                                    sizeBytes = entry.sizeBytes,
                                    isDirectory = false,
                                    mimeType = mimeType,
                                    locationUri = childUri.toString(),
                                    uriAccess = HistoryUriAccess.TEMPORARY,
                                ),
                            )
                        }
                    }
                }
                if (childCount == 0) {
                    emptyDirs.add(current.relativeDirPath)
                    historyItems.add(
                        HistoryFileItem(
                            name = current.relativeDirPath.substringAfterLast('/'),
                            relativePath = current.relativeDirPath,
                            sizeBytes = 0L,
                            isDirectory = true,
                            uriAccess = HistoryUriAccess.UNAVAILABLE,
                        ),
                    )
                }
            }
        } catch (err: SecurityException) {
            spoolStore.releaseAll(tempFiles)
            throw ProtocolException.StoragePermission("Read permission denied while scanning folder", err)
        } catch (err: Throwable) {
            spoolStore.releaseAll(tempFiles)
            throw err
        }

        val plan = UploadPlan(files = entries, emptyDirs = emptyDirs)
        recordResolveComplete(
            sourceType = "folder",
            plan = plan,
            startNanos = startNanos,
            opId = opId,
            duplicateRenamedCount = duplicateRenamedCount,
        )
        ResolvedUploadBatch(
            plan = plan,
            historyItems = historyItems,
            tempSpoolFiles = tempFiles,
            onReleaseTempFile = spoolStore::markReleased,
        )
    }

    private suspend fun buildEntryForUri(
        uri: Uri,
        relativePath: String,
        displayName: String,
        cursorSize: Long?,
        mimeType: String?,
        isVirtualDocument: Boolean?,
        probeSeekable: Boolean,
        tempFiles: MutableList<File>,
        opId: String?,
    ): UploadSourceEntry {
        if (!probeSeekable && isVirtualDocument == false && cursorSize != null && cursorSize > 0L) {
            return UploadSourceEntry(
                relativePath = relativePath,
                displayName = displayName,
                sizeBytes = cursorSize,
                readMode = UploadReadMode.FILE_CHANNEL,
                openSource = { ContentUriByteSource.openForUpload(contentResolver, uri, cursorSize) },
            )
        }

        if (isVirtualDocument != true) {
            val seekableSize = ContentUriByteSource.probeSeekableFileSize(contentResolver, uri)
            if (seekableSize != null) {
                return UploadSourceEntry(
                    relativePath = relativePath,
                    displayName = displayName,
                    sizeBytes = seekableSize,
                    readMode = UploadReadMode.FILE_CHANNEL,
                    openSource = { ContentUriByteSource.openForUpload(contentResolver, uri, seekableSize) },
                )
            }
        }

        // Only inspect DocumentsContract FLAG_VIRTUAL_DOCUMENT on the <1% non-seekable fallback
        // path so high-frequency MediaStore/FileProvider shares pay zero extra IPC and never pass
        // unsupported Document columns to MediaProvider.
        val effectiveVirtual = isVirtualDocument ?: queryIsVirtualDocument(uri)
        if (shouldTrustNonSeekableCursorSize(cursorSize, isVirtualDocument = effectiveVirtual)) {
            val knownSize = cursorSize!!
            return UploadSourceEntry(
                relativePath = relativePath,
                displayName = displayName,
                sizeBytes = knownSize,
                readMode = UploadReadMode.SEQUENTIAL_STREAM,
                openSource = { ContentUriByteSource.openSequential(contentResolver, uri, knownSize) },
            )
        }

        // Low-frequency fallback: non-seekable virtual/pipe document without trustworthy size.
        val spooled = spoolStore.spool(uri, mimeType, effectiveVirtual)
        tempFiles.add(spooled.file)
        val exportedExt = spooled.exportedMimeType?.let {
            MimeTypeMap.getSingleton().getExtensionFromMimeType(it)
        }
        val (resolvedDisplayName, resolvedRelativePath) = if (effectiveVirtual) {
            resolveVirtualExportName(displayName, relativePath, exportedExt)
        } else {
            displayName to relativePath
        }
        diagnostics.record(
            level = DiagnosticLevel.DEBUG,
            stage = DiagnosticStage.STORAGE,
            event = "transfer.uri.spool_fallback",
            opId = opId,
            fields = mapOf(
                "fileName" to resolvedDisplayName,
                "sizeBytes" to spooled.sizeBytes.toString(),
                "virtual" to effectiveVirtual.toString(),
            ),
        )
        return UploadSourceEntry(
            relativePath = resolvedRelativePath,
            displayName = resolvedDisplayName,
            sizeBytes = spooled.sizeBytes,
            readMode = UploadReadMode.TEMP_SPOOL,
            openSource = { FileChannelByteSource.open(spooled.file.toPath()) },
        )
    }

    private fun sniffUriImageMime(uri: Uri): String? {
        return runCatching {
            contentResolver.openInputStream(uri)?.use { stream ->
                val header = ByteArray(IMAGE_MAGIC_HEADER_BYTES)
                var readTotal = 0
                while (readTotal < header.size) {
                    val n = stream.read(header, readTotal, header.size - readTotal)
                    if (n < 0) break
                    readTotal += n
                }
                AndroidClipboardBridge.sniffImageMimeType(header, readTotal)
            }
        }.getOrNull()
    }

    private fun queryIsVirtualDocument(uri: Uri): Boolean {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return false
        if (!runCatching { DocumentsContract.isDocumentUri(appContext, uri) }.getOrDefault(false)) {
            return false
        }
        return runCatching {
            contentResolver.query(uri, VIRTUAL_FLAG_PROJECTION, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use false
                val flagsIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)
                if (flagsIdx < 0 || cursor.isNull(flagsIdx)) return@use false
                (cursor.getInt(flagsIdx) and DocumentsContract.Document.FLAG_VIRTUAL_DOCUMENT) != 0
            } ?: false
        }.getOrDefault(false)
    }

    private fun queryFileMetadata(uri: Uri, fallbackIndex: Int): QueriedFileMeta {
        if (uri.scheme == ContentResolver.SCHEME_FILE) {
            val file = uri.path?.let(::File)
            val name = TransferPathSanitizer.sanitizeFileName(
                file?.name,
                fallback = "file_$fallbackIndex",
            )
            return QueriedFileMeta(
                displayName = name,
                sizeBytes = file?.takeIf { it.isFile }?.length(),
                mimeType = null,
            )
        }

        var rawName: String? = null
        var sizeBytes: Long? = null
        runCatching {
            contentResolver.query(uri, FILE_QUERY_PROJECTION, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) rawName = cursor.getString(nameIdx)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) sizeBytes = cursor.getLong(sizeIdx)
                }
            }
        }
        val mimeType = runCatching { contentResolver.getType(uri) }.getOrNull()
        val displayName = resolveDisplayName(
            rawName = rawName,
            uri = uri,
            mimeType = mimeType,
            fallbackIndex = fallbackIndex,
        )
        return QueriedFileMeta(
            displayName = displayName,
            sizeBytes = sizeBytes,
            mimeType = mimeType,
        )
    }

    private fun queryRootTreeName(treeUri: Uri, rootDocId: String): String {
        val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
        val rawName = runCatching {
            contentResolver.query(
                rootDocUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
        val fallback = rootDocId.substringAfterLast(':').substringAfterLast('/').ifBlank { "Folder" }
        return TransferPathSanitizer.sanitizeFileName(rawName ?: fallback, fallback = "Folder")
    }

    private fun resolveDisplayName(
        rawName: String?,
        uri: Uri?,
        mimeType: String?,
        fallbackIndex: Int,
    ): String {
        val candidate = rawName?.takeIf { it.isNotBlank() }
            ?: uri?.lastPathSegment?.substringAfterLast(':')?.substringAfterLast('/')
        val base = TransferPathSanitizer.sanitizeFileName(
            candidate,
            fallback = "file_$fallbackIndex",
        )
        if (base.contains('.') || mimeType.isNullOrBlank()) {
            return base
        }
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)
        return if (!ext.isNullOrBlank()) "$base.$ext" else base
    }

    private fun recordResolveComplete(
        sourceType: String,
        plan: UploadPlan,
        startNanos: Long,
        opId: String?,
        duplicateRenamedCount: Int = 0,
    ) {
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis((System.nanoTime() - startNanos).coerceAtLeast(0L))
        val fields = LinkedHashMap<String, String>(8).apply {
            put("sourceType", sourceType)
            put("fileCount", plan.totalFiles.toString())
            put("emptyDirCount", plan.emptyDirs.size.toString())
            put("totalBytes", plan.totalBytes.toString())
            put("zeroCopyFiles", plan.zeroCopyFileCount.toString())
            put("spoolFallbackFiles", plan.spoolFallbackFileCount.toString())
            if (duplicateRenamedCount > 0) {
                put("duplicateRenamedCount", duplicateRenamedCount.toString())
            }
        }
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.STORAGE,
            event = "transfer.resolve.complete",
            opId = opId,
            durationMs = elapsedMs,
            fields = fields,
        )
    }

    private data class DirWork(val documentId: String, val relativeDirPath: String)
    private data class QueriedFileMeta(val displayName: String, val sizeBytes: Long?, val mimeType: String?)

    companion object {
        private const val IMAGE_MAGIC_HEADER_BYTES: Int = 16

        /**
         * Many non-seekable Android ContentProviders report `OpenableColumns.SIZE = 0` when length
         * is unknown; trusting `0L` on a non-seekable stream would silently upload an empty file.
         */
        internal fun shouldTrustNonSeekableCursorSize(
            cursorSize: Long?,
            isVirtualDocument: Boolean,
        ): Boolean = !isVirtualDocument && cursorSize != null && cursorSize > 0L

        internal fun resolveVirtualExportName(
            displayName: String,
            relativePath: String,
            exportedExtension: String?,
        ): Pair<String, String> {
            val cleanExt = exportedExtension?.trim()?.trimStart('.')?.takeIf { it.isNotEmpty() }
                ?: return displayName to relativePath
            if (displayName.contains('.')) return displayName to relativePath
            val updatedName = "$displayName.$cleanExt"
            val updatedRelPath = if (relativePath.endsWith("/$displayName")) {
                "${relativePath.removeSuffix(displayName)}$updatedName"
            } else if (relativePath == displayName) {
                updatedName
            } else {
                "$relativePath.$cleanExt"
            }
            return updatedName to updatedRelPath
        }

        internal fun cleanupOrphanedSpoolFiles(
            spoolRootDir: File,
            liveSpoolFiles: Set<File>,
        ): Int = UploadSpoolStore.cleanupOrphanedFiles(spoolRootDir, liveSpoolFiles)

        // Mirrors `windSend-rs/src/utils/util.rs::has_img_ext` so pushed <4 MiB clipboard images
        // trigger automatic desktop clipboard insertion on the server.
        private val SERVER_CLIPBOARD_IMAGE_EXTENSIONS: Set<String> = setOf(
            "jpg", "jpeg", "png", "gif", "bmp", "webp", "ico",
        )

        private val FILE_QUERY_PROJECTION = arrayOf(
            OpenableColumns.DISPLAY_NAME,
            OpenableColumns.SIZE,
        )

        private val VIRTUAL_FLAG_PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_FLAGS,
        )

        private val TREE_CHILD_PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_FLAGS,
        )
    }
}
