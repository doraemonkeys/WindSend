package com.doraemon.windsend.history

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteOpenHelper
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import java.io.File

/**
 * Strictly lazy Android `SQLiteOpenHelper` implementation of [TransferHistoryStore].
 *
 * Cold-start contract:
 * - Constructing this class performs zero disk I/O and never touches `SQLiteOpenHelper`.
 * - The SQLite database is only opened when a transfer actually records history or when the user
 *   opens the Transfer History screen, always off the main thread.
 * - Uses WAL mode so background writes never stall UI reads, and excludes `inline_text` from list
 *   projections to keep `CursorWindow` allocation minimal.
 */
class SqliteTransferHistoryStore(
    private val context: Context,
    private val diagnostics: DiagnosticRecorder,
    private val databaseName: String = DATABASE_NAME,
) : TransferHistoryStore {
    private val openLock = Any()

    @Volatile
    private var helper: HistoryOpenHelper? = null

    private fun getOrCreateHelper(): HistoryOpenHelper {
        helper?.let { return it }
        return synchronized(openLock) {
            helper ?: HistoryOpenHelper(
                context = context.applicationContext,
                dbName = databaseName,
                errorHandler = DatabaseErrorHandler { corruptDb ->
                    recoverCorruptedFile(corruptDb.path, reason = "sqlite_error_handler")
                },
            ).also { created ->
                created.setWriteAheadLoggingEnabled(true)
                helper = created
            }
        }
    }

    private fun <T> withWritableDatabase(block: (SQLiteDatabase) -> T): T {
        return try {
            block(getOrCreateHelper().writableDatabase)
        } catch (err: SQLiteDatabaseCorruptException) {
            resetAfterCorruption(err)
            block(getOrCreateHelper().writableDatabase)
        }
    }

    private fun <T> withReadableDatabase(block: (SQLiteDatabase) -> T): T {
        return try {
            block(getOrCreateHelper().readableDatabase)
        } catch (err: SQLiteDatabaseCorruptException) {
            resetAfterCorruption(err)
            block(getOrCreateHelper().readableDatabase)
        }
    }

    private fun resetAfterCorruption(err: Throwable) {
        synchronized(openLock) {
            val dbPath = context.applicationContext.getDatabasePath(databaseName).absolutePath
            runCatching { helper?.close() }
            helper = null
            recoverCorruptedFile(dbPath, reason = err.message ?: err::class.java.simpleName)
        }
    }

    private fun recoverCorruptedFile(dbPath: String, reason: String) {
        val dbFile = File(dbPath)
        val backedUp = if (dbFile.isFile) {
            val backup = File("${dbFile.absolutePath}.corrupt.${System.currentTimeMillis()}")
            runCatching { dbFile.copyTo(backup, overwrite = true); true }.getOrDefault(false)
        } else {
            false
        }
        runCatching { SQLiteDatabase.deleteDatabase(dbFile) }
        diagnostics.record(
            level = DiagnosticLevel.ERROR,
            stage = DiagnosticStage.STORAGE,
            event = "history.db.corrupt_recovered",
            errorKind = DiagnosticErrorKind.IO_SOURCE,
            fields = mapOf(
                "backedUp" to backedUp.toString(),
                "reason" to reason,
            ),
        )
    }

    override fun insert(record: NewHistoryRecord): Long = withWritableDatabase { db ->
        val values = ContentValues().apply {
            put(COL_CREATED_AT_MS, record.createdAtEpochMs)
            put(COL_DIRECTION, record.direction.dbValue)
            put(COL_CONTENT_TYPE, record.contentType.dbValue)
            put(COL_PEER_DEVICE_ID, record.peerDeviceId)
            put(COL_PEER_DEVICE_NAME, record.peerDeviceName)
            put(COL_DATA_SIZE_BYTES, record.dataSizeBytes.coerceAtLeast(0L))
            put(COL_IS_PINNED, 0)
            putNull(COL_PIN_ORDER)
            if (record.textPreview != null) put(COL_TEXT_PREVIEW, record.textPreview) else putNull(COL_TEXT_PREVIEW)
            if (record.inlineText != null) put(COL_INLINE_TEXT, record.inlineText) else putNull(COL_INLINE_TEXT)
            if (record.textCharCount != null) put(COL_TEXT_CHAR_COUNT, record.textCharCount) else putNull(COL_TEXT_CHAR_COUNT)
            if (record.payloadFileName != null) put(COL_PAYLOAD_FILE_NAME, record.payloadFileName) else putNull(COL_PAYLOAD_FILE_NAME)
            if (record.filesJson != null) put(COL_FILES_JSON, record.filesJson) else putNull(COL_FILES_JSON)
            put(COL_SEARCH_TEXT, record.searchText)
            if (record.diagnosticOpId != null) put(COL_DIAGNOSTIC_OP_ID, record.diagnosticOpId) else putNull(COL_DIAGNOSTIC_OP_ID)
        }
        db.insertOrThrow(TABLE_HISTORY, null, values)
    }

    override fun queryPage(query: HistoryQuery): HistoryPageResult = withReadableDatabase { db ->
        val pageSize = query.limit.coerceAtLeast(1)
        val safeOffset = query.offset.coerceAtLeast(0)
        val whereClauses = ArrayList<String>(4)
        val args = ArrayList<String>(6)

        when (query.tab) {
            HistoryTabFilter.ALL -> Unit
            HistoryTabFilter.TEXT -> {
                whereClauses.add("$COL_CONTENT_TYPE = ?")
                args.add(HistoryContentType.TEXT.dbValue.toString())
            }

            HistoryTabFilter.FILES -> {
                whereClauses.add("$COL_CONTENT_TYPE IN (?, ?, ?)")
                args.add(HistoryContentType.FILE.dbValue.toString())
                args.add(HistoryContentType.IMAGE.dbValue.toString())
                args.add(HistoryContentType.BATCH.dbValue.toString())
            }
        }

        query.direction.toDirectionOrNull()?.let { dir ->
            whereClauses.add("$COL_DIRECTION = ?")
            args.add(dir.dbValue.toString())
        }

        query.peerDeviceId?.takeIf { it.isNotBlank() }?.let { peerId ->
            whereClauses.add("$COL_PEER_DEVICE_ID = ?")
            args.add(peerId)
        }

        val trimmedSearch = query.searchQuery.trim()
        if (trimmedSearch.isNotEmpty()) {
            whereClauses.add("$COL_SEARCH_TEXT LIKE ? ESCAPE '\\'")
            args.add("%${escapeLikePattern(trimmedSearch)}%")
        }

        val whereSql = if (whereClauses.isEmpty()) "" else "WHERE ${whereClauses.joinToString(" AND ")}"
        val sql = """
            SELECT $LIST_COLUMNS
            FROM $TABLE_HISTORY
            $whereSql
            ORDER BY $COL_IS_PINNED DESC, $COL_PIN_ORDER DESC, $COL_CREATED_AT_MS DESC, $COL_ID DESC
            LIMIT ? OFFSET ?
        """.trimIndent()
        args.add((pageSize + 1).toString())
        args.add(safeOffset.toString())

        val rows = ArrayList<TransferHistoryEntry>(pageSize + 1)
        db.rawQuery(sql, args.toTypedArray()).use { cursor ->
            while (cursor.moveToNext()) {
                rows.add(readEntry(cursor, includeInlineText = false))
            }
        }

        val hasMore = rows.size > pageSize
        val pageItems = if (hasMore) rows.subList(0, pageSize).toList() else rows
        HistoryPageResult(items = pageItems, hasMore = hasMore)
    }

    override fun getById(id: Long): TransferHistoryEntry? = withReadableDatabase { db ->
        val sql = """
            SELECT $DETAIL_COLUMNS
            FROM $TABLE_HISTORY
            WHERE $COL_ID = ?
            LIMIT 1
        """.trimIndent()
        db.rawQuery(sql, arrayOf(id.toString())).use { cursor ->
            if (cursor.moveToFirst()) readEntry(cursor, includeInlineText = true) else null
        }
    }

    override fun getIncomingByOperation(opId: String): TransferHistoryEntry? = withReadableDatabase { db ->
        val sql = """
            SELECT $DETAIL_COLUMNS
            FROM $TABLE_HISTORY
            WHERE $COL_DIAGNOSTIC_OP_ID = ? AND $COL_DIRECTION = ?
            ORDER BY $COL_ID DESC
            LIMIT 1
        """.trimIndent()
        db.rawQuery(sql, arrayOf(opId, HistoryDirection.INCOMING.dbValue.toString())).use { cursor ->
            if (cursor.moveToFirst()) readEntry(cursor, includeInlineText = true) else null
        }
    }

    override fun getDistinctPeers(): List<HistoryPeerOption> = withReadableDatabase { db ->
        val sql = """
            SELECT $COL_PEER_DEVICE_ID, $COL_PEER_DEVICE_NAME
            FROM $TABLE_HISTORY
            WHERE $COL_ID IN (
                SELECT MAX($COL_ID) FROM $TABLE_HISTORY GROUP BY $COL_PEER_DEVICE_ID
            )
            ORDER BY $COL_CREATED_AT_MS DESC, $COL_ID DESC
        """.trimIndent()
        val peers = ArrayList<HistoryPeerOption>()
        db.rawQuery(sql, null).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0) ?: continue
                if (id.isBlank()) continue
                val name = cursor.getString(1).orEmpty()
                peers.add(HistoryPeerOption(deviceId = id, snapshotName = name))
            }
        }
        peers
    }

    override fun setPinned(id: Long, pinned: Boolean): Boolean = withWritableDatabase { db ->
        db.beginTransaction()
        try {
            val values = ContentValues()
            var needsRebalance = false
            if (pinned) {
                val maxOrder = queryMaxPinOrder(db)
                val nextOrder = maxOrder + 1.0
                values.put(COL_IS_PINNED, 1)
                values.put(COL_PIN_ORDER, nextOrder)
                needsRebalance = nextOrder > PIN_ORDER_REBALANCE_THRESHOLD
            } else {
                values.put(COL_IS_PINNED, 0)
                values.putNull(COL_PIN_ORDER)
            }
            val updated = db.update(TABLE_HISTORY, values, "$COL_ID = ?", arrayOf(id.toString()))
            if (updated > 0 && needsRebalance) {
                rebalancePinOrdersLocked(db)
            }
            db.setTransactionSuccessful()
            updated > 0
        } finally {
            db.endTransaction()
        }
    }

    override fun deleteById(id: Long): HistoryDeletionBatch =
        deleteRecords("$COL_ID = ?", arrayOf(id.toString()))

    override fun deleteAll(includePinned: Boolean): HistoryDeletionBatch =
        deleteRecords(if (includePinned) null else "$COL_IS_PINNED = 0", null)

    // Read the identities and spill paths under the same write lock as the delete. A pin
    // change or a concurrent insert must not invalidate a result that survived the operation.
    private fun deleteRecords(where: String?, args: Array<String>?): HistoryDeletionBatch = withWritableDatabase { db ->
        db.beginTransaction()
        try {
            val ids = HashSet<Long>()
            val files = ArrayList<String>()
            db.query(TABLE_HISTORY, arrayOf(COL_ID, COL_PAYLOAD_FILE_NAME), where, args, null, null, null).use { cursor ->
                while (cursor.moveToNext()) {
                    ids.add(cursor.getLong(0))
                    cursor.getString(1)?.takeIf { it.isNotBlank() }?.let(files::add)
                }
            }
            val deleted = db.delete(TABLE_HISTORY, where, args)
            db.setTransactionSuccessful()
            HistoryDeletionBatch(deleted, files, ids)
        } finally {
            db.endTransaction()
        }
    }

    override fun deleteExpired(cutoffEpochMs: Long): HistoryDeletionBatch = withWritableDatabase { db ->
        // Probe indexed rows before opening a write transaction so no-op piggybacked auto-cleanups
        // perform zero disk writes on high-frequency hot paths.
        if (!hasExpiredUnpinnedRows(db, cutoffEpochMs)) {
            return@withWritableDatabase HistoryDeletionBatch(0, emptyList())
        }
        db.beginTransaction()
        try {
            val where = "$COL_IS_PINNED = 0 AND $COL_CREATED_AT_MS < ?"
            val args = arrayOf(cutoffEpochMs.toString())
            val payloadFiles = collectPayloadFiles(db, where, args)
            val deleted = db.delete(TABLE_HISTORY, where, args)
            db.setTransactionSuccessful()
            HistoryDeletionBatch(deletedRows = deleted, removedPayloadFiles = payloadFiles)
        } finally {
            db.endTransaction()
        }
    }

    override fun deleteExcess(maxUnpinnedCount: Int): HistoryDeletionBatch = withWritableDatabase { db ->
        val safeLimit = maxUnpinnedCount.coerceAtLeast(0)
        // Skip write transaction entirely when unpinned count is already within retention limits.
        if (queryUnpinnedCount(db) <= safeLimit) {
            return@withWritableDatabase HistoryDeletionBatch(0, emptyList())
        }
        db.beginTransaction()
        try {
            val currentCount = queryUnpinnedCount(db)
            val excess = currentCount - safeLimit
            if (excess <= 0) {
                db.setTransactionSuccessful()
                return@withWritableDatabase HistoryDeletionBatch(0, emptyList())
            }

            val idsToDelete = ArrayList<Long>(excess)
            val payloadFiles = ArrayList<String>()
            val selectSql = """
                SELECT $COL_ID, $COL_PAYLOAD_FILE_NAME
                FROM $TABLE_HISTORY
                WHERE $COL_IS_PINNED = 0
                ORDER BY $COL_CREATED_AT_MS ASC, $COL_ID ASC
                LIMIT ?
            """.trimIndent()
            db.rawQuery(selectSql, arrayOf(excess.toString())).use { cursor ->
                while (cursor.moveToNext()) {
                    idsToDelete.add(cursor.getLong(0))
                    if (!cursor.isNull(1)) {
                        cursor.getString(1)?.takeIf { it.isNotBlank() }?.let(payloadFiles::add)
                    }
                }
            }

            var totalDeleted = 0
            // Delete in chunks well under SQLite's 999 bind-parameter ceiling.
            for (chunk in idsToDelete.chunked(DELETE_CHUNK_SIZE)) {
                val placeholders = chunk.joinToString(",") { "?" }
                val bindArgs = chunk.map(Long::toString).toTypedArray()
                totalDeleted += db.delete(TABLE_HISTORY, "$COL_ID IN ($placeholders)", bindArgs)
            }

            db.setTransactionSuccessful()
            HistoryDeletionBatch(deletedRows = totalDeleted, removedPayloadFiles = payloadFiles)
        } finally {
            db.endTransaction()
        }
    }

    override fun listReferencedPayloadFiles(): Set<String> = withReadableDatabase { db ->
        val result = HashSet<String>()
        val sql = "SELECT DISTINCT $COL_PAYLOAD_FILE_NAME FROM $TABLE_HISTORY WHERE $COL_PAYLOAD_FILE_NAME IS NOT NULL"
        db.rawQuery(sql, null).use { cursor ->
            while (cursor.moveToNext()) {
                cursor.getString(0)?.takeIf { it.isNotBlank() }?.let(result::add)
            }
        }
        result
    }

    private fun queryMaxPinOrder(db: SQLiteDatabase): Double {
        val sql = "SELECT MAX($COL_PIN_ORDER) FROM $TABLE_HISTORY WHERE $COL_IS_PINNED = 1"
        return db.rawQuery(sql, null).use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getDouble(0) else 0.0
        }
    }

    private fun rebalancePinOrdersLocked(db: SQLiteDatabase) {
        val pinnedIds = ArrayList<Long>()
        val sql = """
            SELECT $COL_ID FROM $TABLE_HISTORY
            WHERE $COL_IS_PINNED = 1
            ORDER BY $COL_PIN_ORDER ASC, $COL_CREATED_AT_MS ASC, $COL_ID ASC
        """.trimIndent()
        db.rawQuery(sql, null).use { cursor ->
            while (cursor.moveToNext()) {
                pinnedIds.add(cursor.getLong(0))
            }
        }
        pinnedIds.forEachIndexed { idx, rowId ->
            val values = ContentValues().apply { put(COL_PIN_ORDER, (idx + 1).toDouble()) }
            db.update(TABLE_HISTORY, values, "$COL_ID = ?", arrayOf(rowId.toString()))
        }
    }

    private fun hasExpiredUnpinnedRows(db: SQLiteDatabase, cutoffEpochMs: Long): Boolean {
        val sql = "SELECT 1 FROM $TABLE_HISTORY WHERE $COL_IS_PINNED = 0 AND $COL_CREATED_AT_MS < ? LIMIT 1"
        return db.rawQuery(sql, arrayOf(cutoffEpochMs.toString())).use { cursor ->
            cursor.moveToFirst()
        }
    }

    private fun queryUnpinnedCount(db: SQLiteDatabase): Int {
        val sql = "SELECT COUNT(*) FROM $TABLE_HISTORY WHERE $COL_IS_PINNED = 0"
        return db.rawQuery(sql, null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    private fun collectPayloadFiles(
        db: SQLiteDatabase,
        whereClause: String?,
        whereArgs: Array<String>?,
    ): List<String> {
        val combinedWhere = if (whereClause.isNullOrBlank()) {
            "$COL_PAYLOAD_FILE_NAME IS NOT NULL"
        } else {
            "($whereClause) AND $COL_PAYLOAD_FILE_NAME IS NOT NULL"
        }
        val sql = "SELECT $COL_PAYLOAD_FILE_NAME FROM $TABLE_HISTORY WHERE $combinedWhere"
        val files = ArrayList<String>()
        db.rawQuery(sql, whereArgs).use { cursor ->
            while (cursor.moveToNext()) {
                cursor.getString(0)?.takeIf { it.isNotBlank() }?.let(files::add)
            }
        }
        return files
    }

    private fun readEntry(cursor: Cursor, includeInlineText: Boolean): TransferHistoryEntry {
        val id = cursor.getLong(0)
        val createdAtMs = cursor.getLong(1)
        val direction = HistoryDirection.fromDbValue(cursor.getInt(2))
        val contentType = HistoryContentType.fromDbValue(cursor.getInt(3))
        val peerDeviceId = cursor.getString(4).orEmpty()
        val peerDeviceName = cursor.getString(5).orEmpty()
        val dataSizeBytes = cursor.getLong(6)
        val isPinned = cursor.getInt(7) != 0
        val pinOrder = if (cursor.isNull(8)) null else cursor.getDouble(8)
        val textPreview = if (cursor.isNull(9)) null else cursor.getString(9)
        val textCharCount = if (cursor.isNull(10)) null else cursor.getInt(10)
        val payloadFileName = if (cursor.isNull(11)) null else cursor.getString(11)
        val filesJson = if (cursor.isNull(12)) null else cursor.getString(12)
        val diagnosticOpId = if (cursor.isNull(13)) null else cursor.getString(13)
        val inlineText = if (includeInlineText && !cursor.isNull(14)) cursor.getString(14) else null

        return TransferHistoryEntry(
            id = id,
            createdAtEpochMs = createdAtMs,
            direction = direction,
            contentType = contentType,
            peerDeviceId = peerDeviceId,
            peerDeviceName = peerDeviceName,
            dataSizeBytes = dataSizeBytes,
            isPinned = isPinned,
            pinOrder = pinOrder,
            textPreview = textPreview,
            inlineText = inlineText,
            textCharCount = textCharCount,
            payloadFileName = payloadFileName,
            filesPayload = HistoryFilesCodec.decode(filesJson),
            diagnosticOpId = diagnosticOpId,
        )
    }

    private class HistoryOpenHelper(
        context: Context,
        dbName: String,
        errorHandler: DatabaseErrorHandler,
    ) : SQLiteOpenHelper(context, dbName, null, SCHEMA_VERSION, errorHandler) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.enableWriteAheadLogging()
            db.execSQL("PRAGMA synchronous = NORMAL")
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE $TABLE_HISTORY (
                    $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                    $COL_CREATED_AT_MS INTEGER NOT NULL,
                    $COL_DIRECTION INTEGER NOT NULL,
                    $COL_CONTENT_TYPE INTEGER NOT NULL,
                    $COL_PEER_DEVICE_ID TEXT NOT NULL,
                    $COL_PEER_DEVICE_NAME TEXT NOT NULL,
                    $COL_DATA_SIZE_BYTES INTEGER NOT NULL DEFAULT 0,
                    $COL_IS_PINNED INTEGER NOT NULL DEFAULT 0,
                    $COL_PIN_ORDER REAL,
                    $COL_TEXT_PREVIEW TEXT,
                    $COL_INLINE_TEXT TEXT,
                    $COL_TEXT_CHAR_COUNT INTEGER,
                    $COL_PAYLOAD_FILE_NAME TEXT,
                    $COL_FILES_JSON TEXT,
                    $COL_SEARCH_TEXT TEXT NOT NULL DEFAULT '',
                    $COL_DIAGNOSTIC_OP_ID TEXT
                )
                """.trimIndent(),
            )
            db.execSQL(
                "CREATE INDEX idx_history_sort ON $TABLE_HISTORY ($COL_IS_PINNED DESC, $COL_PIN_ORDER DESC, $COL_CREATED_AT_MS DESC, $COL_ID DESC)",
            )
            db.execSQL(
                "CREATE INDEX idx_history_type_created ON $TABLE_HISTORY ($COL_CONTENT_TYPE, $COL_CREATED_AT_MS DESC)",
            )
            db.execSQL(
                "CREATE INDEX idx_history_peer_created ON $TABLE_HISTORY ($COL_PEER_DEVICE_ID, $COL_CREATED_AT_MS DESC)",
            )
            db.execSQL(
                "CREATE INDEX idx_history_unpinned_created ON $TABLE_HISTORY ($COL_IS_PINNED, $COL_CREATED_AT_MS ASC)",
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    companion object {
        const val DATABASE_NAME: String = "transfer_history.db"
        private const val SCHEMA_VERSION: Int = 1
        private const val TABLE_HISTORY: String = "transfer_history"
        private const val PIN_ORDER_REBALANCE_THRESHOLD: Double = 10_000.0
        private const val DELETE_CHUNK_SIZE: Int = 400

        private const val COL_ID = "id"
        private const val COL_CREATED_AT_MS = "created_at_ms"
        private const val COL_DIRECTION = "direction"
        private const val COL_CONTENT_TYPE = "content_type"
        private const val COL_PEER_DEVICE_ID = "peer_device_id"
        private const val COL_PEER_DEVICE_NAME = "peer_device_name"
        private const val COL_DATA_SIZE_BYTES = "data_size_bytes"
        private const val COL_IS_PINNED = "is_pinned"
        private const val COL_PIN_ORDER = "pin_order"
        private const val COL_TEXT_PREVIEW = "text_preview"
        private const val COL_INLINE_TEXT = "inline_text"
        private const val COL_TEXT_CHAR_COUNT = "text_char_count"
        private const val COL_PAYLOAD_FILE_NAME = "payload_file_name"
        private const val COL_FILES_JSON = "files_json"
        private const val COL_SEARCH_TEXT = "search_text"
        private const val COL_DIAGNOSTIC_OP_ID = "diagnostic_op_id"

        private val LIST_COLUMNS: String = listOf(
            COL_ID,
            COL_CREATED_AT_MS,
            COL_DIRECTION,
            COL_CONTENT_TYPE,
            COL_PEER_DEVICE_ID,
            COL_PEER_DEVICE_NAME,
            COL_DATA_SIZE_BYTES,
            COL_IS_PINNED,
            COL_PIN_ORDER,
            COL_TEXT_PREVIEW,
            COL_TEXT_CHAR_COUNT,
            COL_PAYLOAD_FILE_NAME,
            COL_FILES_JSON,
            COL_DIAGNOSTIC_OP_ID,
        ).joinToString(", ")

        private val DETAIL_COLUMNS: String = "$LIST_COLUMNS, $COL_INLINE_TEXT"

        internal fun escapeLikePattern(raw: String): String {
            val sb = StringBuilder(raw.length + 8)
            for (ch in raw) {
                when (ch) {
                    '\\', '%', '_' -> {
                        sb.append('\\')
                        sb.append(ch)
                    }

                    else -> sb.append(ch)
                }
            }
            return sb.toString()
        }
    }
}
