package com.doraemon.windsend.io

import android.Manifest
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.platform.FileActionLauncher
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.io.FileChannelByteSink
import com.doraemon.windsend.protocol.transfer.DownloadDestinationFactory
import com.doraemon.windsend.protocol.transfer.DownloadFileEntry
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import com.doraemon.windsend.protocol.transfer.OpenedDownloadTarget
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import com.doraemon.windsend.protocol.transfer.TransferPathSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

data class SaveDirectoryConfig(
    val fileTreeUri: String? = null,
    val imageTreeUri: String? = null,
)

data class SavedMediaHandle(
    val uri: Uri,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val bucket: DownloadTargetBucket,
)

/**
 * Storage router for received clipboard images and downloaded files/folders.
 *
 * Design principles:
 * - Zero storage permission popups on Android 10+ (API 29+): default destinations use `MediaStore`
 *   (`Download/WindSend` and `Pictures/WindSend`) with atomic `IS_PENDING = 1 -> 0` visibility and
 *   direct seekable `FileChannel` writes (`pwrite`) for multi-worker downloads.
 * - Optional low-frequency SAF custom folders (`OpenDocumentTree`) stay strictly isolated off cold
 *   start and share a per-batch synchronized subdirectory cache so parallel workers never race to
 *   create duplicate subfolders.
 * - Android 8–9 (API 26–28) writes to public Downloads/Pictures when `WRITE_EXTERNAL_STORAGE` is
 *   granted, or falls back cleanly to app-external storage (`getExternalFilesDir`) exposed via
 *   `FileProvider` so reception never crashes on legacy devices.
 */
class DownloadStorageStore(
    private val context: Context,
    private val diagnostics: DiagnosticRecorder,
    private val configProvider: () -> SaveDirectoryConfig,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val contentResolver: ContentResolver = context.contentResolver

    suspend fun saveClipboardImage(
        rawFileName: String,
        pngBytes: ByteArray,
    ): SavedMediaHandle = withContext(ioDispatcher) {
        val opId = currentDiagnosticOpId()
        val fileName = normalizeImageFileName(rawFileName)
        val mimeType = FileActionLauncher.mimeTypeForFileName(fileName)
        val config = configProvider()
        val customImageTree = config.imageTreeUri?.takeIf { it.isNotBlank() }

        val savedUri = try {
            if (customImageTree != null) {
                writeBytesToSafTree(
                    treeUri = customImageTree.toUri(),
                    fileName = fileName,
                    mimeType = mimeType,
                    bytes = pngBytes,
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                writeBytesToMediaStoreImages(
                    fileName = fileName,
                    mimeType = mimeType,
                    bytes = pngBytes,
                )
            } else {
                writeBytesToLegacyDirectory(
                    bucket = DownloadTargetBucket.IMAGES,
                    relativeParentDir = "",
                    fileName = fileName,
                    bytes = pngBytes,
                )
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Throwable) {
            val errorKind = when (err) {
                is ProtocolException -> err.errorKind
                is SecurityException -> DiagnosticErrorKind.STORAGE_PERMISSION
                else -> DiagnosticErrorKind.IO_SOURCE
            }
            diagnostics.record(
                level = DiagnosticLevel.ERROR,
                stage = DiagnosticStage.STORAGE,
                event = "storage.clipboard_image.failed",
                opId = opId,
                errorKind = errorKind,
                fields = mapOf(
                    "fileName" to fileName,
                    "customSaf" to (customImageTree != null).toString(),
                    "errorType" to err::class.java.simpleName,
                    "errorMessage" to (err.message ?: "no message"),
                ),
            )
            throw err
        }

        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.STORAGE,
            event = "storage.clipboard_image.saved",
            opId = opId,
            fields = mapOf(
                "fileName" to fileName,
                "sizeBytes" to pngBytes.size.toString(),
                "customSaf" to (customImageTree != null).toString(),
            ),
        )
        SavedMediaHandle(
            uri = savedUri,
            displayName = fileName,
            mimeType = mimeType,
            sizeBytes = pngBytes.size.toLong(),
            bucket = DownloadTargetBucket.IMAGES,
        )
    }

    fun createBatchDestinationFactory(): DownloadDestinationFactory {
        val snapshot = configProvider()
        return BatchDestinationFactory(snapshot)
    }

    private inner class BatchDestinationFactory(
        private val config: SaveDirectoryConfig,
    ) : DownloadDestinationFactory {
        private val safDirMutex = Mutex()
        private val safDirCache = HashMap<String, String>()

        override suspend fun createDirectory(relativePath: String): Boolean = withContext(ioDispatcher) {
            val clean = TransferPathSanitizer.joinRelativePath(relativePath)
            if (clean.isEmpty()) return@withContext true

            val customFileTree = config.fileTreeUri?.takeIf { it.isNotBlank() }
            if (customFileTree != null) {
                try {
                    ensureSafSubdirectory(customFileTree.toUri(), clean)
                } catch (err: SecurityException) {
                    throw ProtocolException.StoragePermission(SAF_INACCESSIBLE_DETAIL, err)
                } catch (err: IllegalArgumentException) {
                    throw ProtocolException.StoragePermission(SAF_INACCESSIBLE_DETAIL, err)
                }
                return@withContext true
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // MediaStore represents folder structure via each file's RELATIVE_PATH rather than
                // standalone empty directory rows; return false so completion UI reflects the skip.
                diagnostics.record(
                    level = DiagnosticLevel.DEBUG,
                    stage = DiagnosticStage.STORAGE,
                    event = "storage.mediastore.empty_dir_skipped",
                    opId = currentDiagnosticOpId(),
                    fields = mapOf("relativePath" to clean),
                )
                return@withContext false
            }

            val root = resolveLegacyRootDir(DownloadTargetBucket.FILES)
            val targetDir = File(root, clean)
            if (!targetDir.exists() && !targetDir.mkdirs()) {
                throw IOException("Failed to create directory: ${targetDir.name}")
            }
            true
        }

        override suspend fun openFileSink(entry: DownloadFileEntry): OpenedDownloadTarget =
            withContext(ioDispatcher) {
                val viewerMimeType = FileActionLauncher.mimeTypeForFileName(entry.fileName)
                val storageMimeType = FileActionLauncher.storageMimeTypeForFileName(entry.fileName)
                val customTree = when (entry.bucket) {
                    DownloadTargetBucket.IMAGES -> config.imageTreeUri
                    DownloadTargetBucket.FILES -> config.fileTreeUri
                }?.takeIf { it.isNotBlank() }

                if (customTree != null) {
                    return@withContext openSafFileSink(
                        treeUri = customTree.toUri(),
                        entry = entry,
                        storageMimeType = storageMimeType,
                        viewerMimeType = viewerMimeType,
                    )
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    return@withContext openMediaStoreSink(
                        entry = entry,
                        storageMimeType = storageMimeType,
                        viewerMimeType = viewerMimeType,
                        opId = currentDiagnosticOpId(),
                    )
                }

                openLegacyFileSink(entry = entry, mimeType = viewerMimeType)
            }

        private suspend fun openSafFileSink(
            treeUri: Uri,
            entry: DownloadFileEntry,
            storageMimeType: String,
            viewerMimeType: String,
        ): OpenedDownloadTarget {
            val docUri = try {
                val parentDocId = ensureSafSubdirectory(treeUri, entry.relativeParentDir)
                val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
                DocumentsContract.createDocument(
                    contentResolver,
                    parentDocUri,
                    storageMimeType,
                    entry.fileName,
                ) ?: throw ProtocolException.StoragePermission(SAF_INACCESSIBLE_DETAIL)
            } catch (err: SecurityException) {
                throw ProtocolException.StoragePermission(SAF_INACCESSIBLE_DETAIL, err)
            } catch (err: IllegalArgumentException) {
                throw ProtocolException.StoragePermission(SAF_INACCESSIBLE_DETAIL, err)
            }

            val sink = try {
                ContentUriByteSink.open(
                    contentResolver = contentResolver,
                    uri = docUri,
                    onAbort = {
                        runCatching { DocumentsContract.deleteDocument(contentResolver, docUri) }
                    },
                )
            } catch (err: Throwable) {
                runCatching { DocumentsContract.deleteDocument(contentResolver, docUri) }
                throw err
            }

            return OpenedDownloadTarget(
                sink = sink,
                descriptor = SavedDownloadItem(
                    displayName = entry.fileName,
                    relativePath = entry.relativePath,
                    sizeBytes = entry.sizeBytes,
                    bucket = entry.bucket,
                    locationUri = docUri.toString(),
                    mimeType = viewerMimeType,
                ),
            )
        }

        @RequiresApi(Build.VERSION_CODES.Q)
        private fun openMediaStoreSink(
            entry: DownloadFileEntry,
            storageMimeType: String,
            viewerMimeType: String,
            opId: String?,
        ): OpenedDownloadTarget {
            val downloadsDir = if (entry.relativeParentDir.isEmpty()) {
                DEFAULT_FILES_RELATIVE_DIR
            } else {
                "$DEFAULT_FILES_RELATIVE_DIR/${entry.relativeParentDir}"
            }

            var actualBucket = entry.bucket
            var itemUri: Uri? = null
            if (entry.bucket == DownloadTargetBucket.IMAGES && storageMimeType.startsWith("image/", ignoreCase = true)) {
                val imagesDir = if (entry.relativeParentDir.isEmpty()) {
                    DEFAULT_IMAGES_RELATIVE_DIR
                } else {
                    "$DEFAULT_IMAGES_RELATIVE_DIR/${entry.relativeParentDir}"
                }
                val imageValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, entry.fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, storageMimeType)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, imagesDir)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                itemUri = try {
                    contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, imageValues)
                } catch (err: IllegalArgumentException) {
                    // Android MediaProvider rejects uncommon image MIME types (e.g. SVG/ICO/AVIF on
                    // older API levels) inside MediaStore.Images; degrade cleanly to Downloads.
                    diagnostics.record(
                        level = DiagnosticLevel.DEBUG,
                        stage = DiagnosticStage.STORAGE,
                        event = "storage.mediastore.image_fallback_downloads",
                        opId = opId,
                        fields = mapOf(
                            "fileName" to entry.fileName,
                            "mimeType" to storageMimeType,
                            "reason" to (err.message ?: err::class.java.simpleName),
                        ),
                    )
                    null
                }
                if (itemUri == null) {
                    actualBucket = DownloadTargetBucket.FILES
                }
            } else if (entry.bucket == DownloadTargetBucket.IMAGES) {
                actualBucket = DownloadTargetBucket.FILES
            }

            if (itemUri == null) {
                val downloadValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, entry.fileName)
                    // Omit MIME_TYPE when falling back to generic octet-stream so MediaProvider
                    // preserves exact custom extensions without synthesizing extra suffixes.
                    if (storageMimeType != FileActionLauncher.DEFAULT_MIME_TYPE) {
                        put(MediaStore.MediaColumns.MIME_TYPE, storageMimeType)
                    }
                    put(MediaStore.MediaColumns.RELATIVE_PATH, downloadsDir)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                itemUri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, downloadValues)
                    ?: throw IOException("MediaStore refused to allocate '${entry.fileName}' in '$downloadsDir'")
            }

            val resolvedUri = itemUri
            val sink = try {
                ContentUriByteSink.open(
                    contentResolver = contentResolver,
                    uri = resolvedUri,
                    onCommit = { markMediaStoreReady(resolvedUri) },
                    onAbort = { runCatching { contentResolver.delete(resolvedUri, null, null) } },
                )
            } catch (err: Throwable) {
                runCatching { contentResolver.delete(resolvedUri, null, null) }
                throw err
            }

            return OpenedDownloadTarget(
                sink = sink,
                descriptor = SavedDownloadItem(
                    displayName = entry.fileName,
                    relativePath = entry.relativePath,
                    sizeBytes = entry.sizeBytes,
                    bucket = actualBucket,
                    locationUri = resolvedUri.toString(),
                    mimeType = viewerMimeType,
                ),
            )
        }

        private fun openLegacyFileSink(
            entry: DownloadFileEntry,
            mimeType: String,
        ): OpenedDownloadTarget {
            val root = resolveLegacyRootDir(entry.bucket)
            val parentDir = if (entry.relativeParentDir.isEmpty()) {
                root
            } else {
                File(root, entry.relativeParentDir)
            }
            if (!parentDir.exists() && !parentDir.mkdirs()) {
                throw IOException("Failed to create folder '${parentDir.name}'")
            }
            val targetFile = generateUniqueFile(parentDir, entry.fileName)
            val isAppPrivate = isInsideAppExternalDir(targetFile)
            val shareUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                targetFile,
            )

            val sink = FileChannelByteSink.create(
                path = targetFile.toPath(),
                onCommit = {
                    if (!isAppPrivate && (
                            TransferPathSanitizer.isImageFileName(targetFile.name) ||
                                TransferPathSanitizer.isVideoFileName(targetFile.name)
                        )
                    ) {
                        MediaScannerConnection.scanFile(context, arrayOf(targetFile.absolutePath), null, null)
                    }
                },
                onAbort = { runCatching { targetFile.delete() } },
            )
            return OpenedDownloadTarget(
                sink = sink,
                descriptor = SavedDownloadItem(
                    displayName = targetFile.name,
                    relativePath = entry.relativePath,
                    sizeBytes = entry.sizeBytes,
                    bucket = entry.bucket,
                    locationUri = shareUri.toString(),
                    mimeType = mimeType,
                ),
            )
        }

        private suspend fun ensureSafSubdirectory(treeUri: Uri, relativeDir: String): String {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val clean = TransferPathSanitizer.joinRelativePath(relativeDir)
            if (clean.isEmpty()) return rootDocId

            return safDirMutex.withLock {
                safDirCache[clean]?.let { return@withLock it }
                var currentDocId = rootDocId
                val builtSegments = StringBuilder()
                for (segment in clean.split('/')) {
                    if (builtSegments.isNotEmpty()) builtSegments.append('/')
                    builtSegments.append(segment)
                    val key = builtSegments.toString()
                    val cached = safDirCache[key]
                    if (cached != null) {
                        currentDocId = cached
                        continue
                    }
                    val existing = findSafChildDirectory(treeUri, currentDocId, segment)
                    val nextDocId = if (existing != null) {
                        existing
                    } else {
                        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, currentDocId)
                        val createdUri = DocumentsContract.createDocument(
                            contentResolver,
                            parentUri,
                            DocumentsContract.Document.MIME_TYPE_DIR,
                            segment,
                        ) ?: throw IOException("SAF provider refused to create subfolder '$segment'")
                        DocumentsContract.getDocumentId(createdUri)
                    }
                    safDirCache[key] = nextDocId
                    currentDocId = nextDocId
                }
                currentDocId
            }
        }
    }

    private fun findSafChildDirectory(treeUri: Uri, parentDocId: String, name: String): String? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        return runCatching {
            contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (cursor.moveToNext()) {
                    if (idIdx < 0 || nameIdx < 0 || mimeIdx < 0) continue
                    val mime = cursor.getString(mimeIdx)
                    val childName = cursor.getString(nameIdx)
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR && childName == name) {
                        return@use cursor.getString(idIdx)
                    }
                }
                null
            }
        }.getOrNull()
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun writeBytesToMediaStoreImages(
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
    ): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, DEFAULT_IMAGES_RELATIVE_DIR)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("MediaStore refused to create image '$fileName'")
        try {
            val out = contentResolver.openOutputStream(uri, "w")
                ?: throw IOException("ContentResolver returned null OutputStream for $uri")
            out.use { stream ->
                stream.write(bytes)
                stream.flush()
            }
            markMediaStoreReady(uri)
            return uri
        } catch (err: Throwable) {
            runCatching { contentResolver.delete(uri, null, null) }
            throw err
        }
    }

    private fun writeBytesToSafTree(
        treeUri: Uri,
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
    ): Uri {
        val docUri = try {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
            DocumentsContract.createDocument(contentResolver, rootDocUri, mimeType, fileName)
                ?: throw ProtocolException.StoragePermission(SAF_INACCESSIBLE_DETAIL)
        } catch (err: SecurityException) {
            throw ProtocolException.StoragePermission(SAF_INACCESSIBLE_DETAIL, err)
        } catch (err: IllegalArgumentException) {
            throw ProtocolException.StoragePermission(SAF_INACCESSIBLE_DETAIL, err)
        }
        try {
            val out = contentResolver.openOutputStream(docUri, "w")
                ?: throw IOException("ContentResolver returned null OutputStream for $docUri")
            out.use { stream ->
                stream.write(bytes)
                stream.flush()
            }
            return docUri
        } catch (err: Throwable) {
            runCatching { DocumentsContract.deleteDocument(contentResolver, docUri) }
            throw err
        }
    }

    private fun writeBytesToLegacyDirectory(
        bucket: DownloadTargetBucket,
        relativeParentDir: String,
        fileName: String,
        bytes: ByteArray,
    ): Uri {
        val root = resolveLegacyRootDir(bucket)
        val dir = if (relativeParentDir.isEmpty()) root else File(root, relativeParentDir)
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("Failed to create folder '${dir.name}'")
        }
        val target = generateUniqueFile(dir, fileName)
        try {
            FileOutputStream(target).use { out ->
                out.write(bytes)
                out.flush()
            }
        } catch (err: Throwable) {
            runCatching { target.delete() }
            throw err
        }
        if (!isInsideAppExternalDir(target)) {
            MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), null, null)
        }
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun markMediaStoreReady(uri: Uri) {
        val ready = ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }
        contentResolver.update(uri, ready, null, null)
    }

    @Suppress("DEPRECATION")
    private fun resolveLegacyRootDir(bucket: DownloadTargetBucket): File {
        val envType = when (bucket) {
            DownloadTargetBucket.IMAGES -> Environment.DIRECTORY_PICTURES
            DownloadTargetBucket.FILES -> Environment.DIRECTORY_DOWNLOADS
        }
        val hasLegacyWrite = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_EXTERNAL_STORAGE,
        ) == PackageManager.PERMISSION_GRANTED
        if (hasLegacyWrite) {
            val publicDir = File(Environment.getExternalStoragePublicDirectory(envType), SUBFOLDER_NAME)
            if (publicDir.exists() || publicDir.mkdirs()) {
                return publicDir
            }
        }
        val appExternal = context.getExternalFilesDir(envType) ?: context.filesDir
        return File(appExternal, SUBFOLDER_NAME).apply { mkdirs() }
    }

    private fun isInsideAppExternalDir(file: File): Boolean {
        val appExtRoot = context.getExternalFilesDir(null)?.canonicalPath ?: return false
        return runCatching { file.canonicalPath.startsWith(appExtRoot) }.getOrDefault(false)
    }

    private fun normalizeImageFileName(rawName: String): String {
        val cleaned = TransferPathSanitizer.sanitizeFileName(rawName, fallback = "")
        if (cleaned.isNotEmpty()) {
            return if (TransferPathSanitizer.isImageFileName(cleaned)) cleaned else "$cleaned.png"
        }
        val stamp = IMAGE_TIMESTAMP_FORMAT.format(LocalDateTime.now())
        return "$stamp.png"
    }

    companion object {
        const val SUBFOLDER_NAME: String = "WindSend"
        const val DEFAULT_FILES_RELATIVE_DIR: String = "Download/WindSend"
        const val DEFAULT_IMAGES_RELATIVE_DIR: String = "Pictures/WindSend"

        private val IMAGE_TIMESTAMP_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")

        /**
         * Formats a persisted SAF tree URI into a readable folder path for Settings (pure JVM helper).
         */
        fun formatSafTreeDisplayName(uriString: String?): String? {
            if (uriString.isNullOrBlank()) return null
            val decoded = runCatching {
                URLDecoder.decode(uriString, StandardCharsets.UTF_8.name())
            }.getOrDefault(uriString)
            val afterTree = decoded.substringAfter("/tree/", missingDelimiterValue = decoded)
            val afterVolume = afterTree.substringAfter(':', missingDelimiterValue = afterTree)
                .trim('/')
            if (afterVolume.isNotEmpty()) return afterVolume
            return afterTree.substringBefore(':').ifBlank { null }
        }

        fun generateUniqueFile(parentDir: File, desiredName: String): File {
            val initial = File(parentDir, desiredName)
            if (!initial.exists()) return initial

            val dotIdx = desiredName.lastIndexOf('.')
            val baseName = if (dotIdx > 0) desiredName.substring(0, dotIdx) else desiredName
            val extension = if (dotIdx > 0) desiredName.substring(dotIdx) else ""
            for (suffix in 1..MAX_UNIQUE_NAME_ATTEMPTS) {
                val candidate = File(parentDir, "$baseName($suffix)$extension")
                if (!candidate.exists()) return candidate
            }
            return File(parentDir, "${baseName}_${System.currentTimeMillis()}$extension")
        }

        private const val MAX_UNIQUE_NAME_ATTEMPTS: Int = 999
        private const val SAF_INACCESSIBLE_DETAIL: String = "SAF custom save directory is inaccessible"
    }
}
