package com.doraemon.windsend.io

import android.provider.DocumentsContract.Document
import com.doraemon.windsend.history.HistoryFileItem
import com.doraemon.windsend.history.HistoryUriAccess
import com.doraemon.windsend.io.FolderScanException.Reason
import com.doraemon.windsend.protocol.transfer.BatchPathDeduplicator
import com.doraemon.windsend.protocol.transfer.TransferPathSanitizer
import com.doraemon.windsend.protocol.transfer.UploadPlan
import com.doraemon.windsend.protocol.transfer.UploadSourceEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import java.io.Closeable
import java.io.IOException
import kotlin.coroutines.coroutineContext

internal interface SafDirectoryCursor : Closeable {
    val rowCount: Int
    val totalCount: Int?
    val listingFailure: Reason?

    fun moveToNext(): Boolean
    val documentId: String?
    val mimeType: String?
    val displayName: String?
    val sizeBytes: Long?
    val flags: Int
}

internal class FolderScanException(
    val reason: Reason,
    val directoryIndex: Int,
    val rowsRead: Int,
    cause: Throwable? = null,
) : IOException("Folder scan failed: ${reason.name}", cause) {
    enum class Reason {
        NO_CURSOR, PROVIDER_ERROR, LOADING, INCOMPLETE_LISTING, MISSING_ID, MISSING_MIME_TYPE,
        PARTIAL_DOCUMENT, DIRECTORY_CYCLE, PERMISSION_DENIED, READ_FAILED,
    }
}

internal data class ScannedFolder(
    val plan: UploadPlan,
    val historyItems: List<HistoryFileItem>,
    val duplicateRenamedCount: Int,
)

internal data class SafFile(
    val documentId: String,
    val displayName: String?,
    val mimeType: String,
    val sizeBytes: Long?,
    val isVirtual: Boolean,
) {
    // Some pipe providers report zero for an unknown length. Only regular, positive sizes
    // are safe to pass straight through to the lazy upload source.
    val needsProbe: Boolean get() = isVirtual || sizeBytes == null || sizeBytes <= 0L
}

internal data class ResolvedSafFile(val entry: UploadSourceEntry, val locationUri: String)

/** Consume one cursor at a time. Only a fully enumerated tree can escape as an upload plan. */
internal class SafTreeScanner(
    private val queryChildren: (documentId: String) -> SafDirectoryCursor?,
    private val resolveFile: suspend (file: SafFile, parentPath: String, index: Int) -> ResolvedSafFile,
) {
    private class Directory(val id: String, val path: String, val parent: Directory?) {
        // Providers can expose the same document under different parents. Only an ancestor
        // reference is a cycle, and using a global visited set would silently omit valid paths.
        fun hasAncestorOrSelf(documentId: String): Boolean {
            var current: Directory? = this
            while (current != null) {
                if (current.id == documentId) return true
                current = current.parent
            }
            return false
        }
    }

    suspend fun scan(rootId: String, rootName: String): ScannedFolder {
        val name = TransferPathSanitizer.sanitizeFileName(rootName, fallback = "Folder")
        return Scan().run(Directory(rootId, name, null))
    }

    private inner class Scan {
        private val entries = mutableListOf<UploadSourceEntry>()
        private val history = mutableListOf<HistoryFileItem>()
        private val emptyDirs = mutableListOf<String>()
        private val paths = BatchPathDeduplicator()
        private val queue = ArrayDeque<Directory>()
        private var renamed = 0
        private var directoryIndex = 0
        private var rowsRead = 0

        suspend fun run(root: Directory): ScannedFolder {
            queue.addLast(root)
            while (queue.isNotEmpty()) {
                coroutineContext.ensureActive()
                readDirectory(queue.removeFirst())
            }
            coroutineContext.ensureActive()
            return ScannedFolder(UploadPlan(entries, emptyDirs), history, renamed)
        }

        private suspend fun readDirectory(directory: Directory) {
            directoryIndex++
            rowsRead = 0
            try {
                val children = queryChildren(directory.id) ?: fail(Reason.NO_CURSOR)
                children.use {
                    coroutineContext.ensureActive()
                    children.listingFailure?.let { fail(it) }
                    val expected = children.rowCount
                    val total = children.totalCount
                    if (expected < 0 || (total != null && total != expected)) fail(Reason.INCOMPLETE_LISTING)
                    while (children.moveToNext()) {
                        coroutineContext.ensureActive()
                        rowsRead++
                        if (rowsRead > expected) fail(Reason.INCOMPLETE_LISTING)
                        readChild(directory, children)
                    }
                    // A remote cursor can return false on a failed window fetch as well as at EOF.
                    if (rowsRead != expected) fail(Reason.INCOMPLETE_LISTING)
                }
            } catch (err: CancellationException) {
                throw err
            } catch (err: FolderScanException) {
                throw err
            } catch (err: SecurityException) {
                fail(Reason.PERMISSION_DENIED, err)
            } catch (err: Exception) {
                fail(Reason.READ_FAILED, err)
            }
            if (rowsRead == 0) {
                emptyDirs.add(directory.path)
                history.add(
                    HistoryFileItem(
                        name = directory.path.substringAfterLast('/'),
                        relativePath = directory.path,
                        isDirectory = true,
                    ),
                )
            }
        }

        private suspend fun readChild(parent: Directory, row: SafDirectoryCursor) {
            val id = row.documentId?.takeIf { it.isNotBlank() } ?: fail(Reason.MISSING_ID)
            val mime = row.mimeType?.takeIf { it.isNotBlank() } ?: fail(Reason.MISSING_MIME_TYPE)
            val flags = row.flags
            if (flags and Document.FLAG_PARTIAL != 0) fail(Reason.PARTIAL_DOCUMENT)
            if (mime == Document.MIME_TYPE_DIR) {
                if (parent.hasAncestorOrSelf(id)) fail(Reason.DIRECTORY_CYCLE)
                val name = TransferPathSanitizer.sanitizeFileName(row.displayName, "folder_$rowsRead")
                val reserved = paths.reserveDirectoryPath("${parent.path}/$name")
                if (reserved.wasRenamed) renamed++
                queue.addLast(Directory(id, reserved.relativePath, parent))
                return
            }

            val file = SafFile(
                documentId = id,
                displayName = row.displayName,
                mimeType = mime,
                sizeBytes = row.sizeBytes,
                isVirtual = flags and Document.FLAG_VIRTUAL_DOCUMENT != 0,
            )
            val (raw, uri) = resolveFile(file, parent.path, entries.size + 1)
            // Virtual exports may acquire an extension, so reserve the final path.
            val reserved = paths.reserveFilePath(raw.relativePath)
            val entry = if (reserved.wasRenamed) {
                renamed++
                raw.copy(relativePath = reserved.relativePath, displayName = reserved.displayName)
            } else {
                raw
            }
            entries.add(entry)
            history.add(
                HistoryFileItem(
                    name = entry.displayName,
                    relativePath = entry.relativePath,
                    sizeBytes = entry.sizeBytes,
                    mimeType = mime,
                    locationUri = uri,
                    uriAccess = HistoryUriAccess.TEMPORARY,
                ),
            )
        }

        private fun fail(reason: Reason, cause: Throwable? = null): Nothing =
            throw FolderScanException(reason, directoryIndex, rowsRead, cause)
    }
}
