package com.doraemon.windsend.io

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.doraemon.windsend.io.FolderScanException.Reason

internal class AndroidSafDirectoryCursor private constructor(private val cursor: Cursor) : SafDirectoryCursor {
    // Reading extras can cross a process boundary. Fetch once, never inside the row loop.
    private val extras = cursor.extras
    override val totalCount = extras.getInt(ContentResolver.EXTRA_TOTAL_COUNT, -1).takeIf { it >= 0 }
    override val rowCount get() = cursor.count

    private val idColumn = cursor.getColumnIndex(Document.COLUMN_DOCUMENT_ID)
    private val mimeColumn = cursor.getColumnIndex(Document.COLUMN_MIME_TYPE)
    private val nameColumn = cursor.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
    private val sizeColumn = cursor.getColumnIndex(Document.COLUMN_SIZE)
    private val flagsColumn = cursor.getColumnIndex(Document.COLUMN_FLAGS)

    // A provider can return a placeholder without the requested columns while loading.
    override val listingFailure = when {
        extras.getString(DocumentsContract.EXTRA_ERROR) != null -> Reason.PROVIDER_ERROR
        extras.getBoolean(DocumentsContract.EXTRA_LOADING) -> Reason.LOADING
        idColumn < 0 -> Reason.MISSING_ID
        mimeColumn < 0 -> Reason.MISSING_MIME_TYPE
        else -> null
    }

    override fun moveToNext() = cursor.moveToNext()
    override val documentId: String? get() = cursor.getString(idColumn)
    override val mimeType: String? get() = cursor.getString(mimeColumn)
    override val displayName: String? get() = if (nameColumn >= 0) cursor.getString(nameColumn) else null
    override val sizeBytes: Long?
        get() = if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) cursor.getLong(sizeColumn) else null
    override val flags: Int
        get() = if (flagsColumn >= 0 && !cursor.isNull(flagsColumn)) cursor.getInt(flagsColumn) else 0

    override fun close() = cursor.close()

    companion object {
        private val PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_FLAGS,
        )

        fun query(resolver: ContentResolver, treeUri: Uri, parentId: String): SafDirectoryCursor? {
            val uri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
            val cursor = resolver.query(uri, PROJECTION, null, null, null) ?: return null
            return try {
                AndroidSafDirectoryCursor(cursor)
            } catch (err: Throwable) {
                cursor.close()
                throw err
            }
        }
    }
}
