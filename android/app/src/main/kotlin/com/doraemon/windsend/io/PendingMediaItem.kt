package com.doraemon.windsend.io

import android.content.ContentResolver
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.provider.MediaStore.MediaColumns.IS_PENDING
import androidx.annotation.RequiresApi
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import kotlinx.coroutines.CancellationException
import java.io.IOException

@RequiresApi(Build.VERSION_CODES.Q)
internal class PendingMediaItem(
    private val resolver: ContentResolver,
    val uri: Uri,
    private val diagnostics: DiagnosticRecorder,
    private val opId: String?,
) {
    private enum class State { PENDING, PUBLISHED, MISSING, UNKNOWN }

    private var state = State.PENDING

    fun publish() {
        val ready = ContentValues().apply { put(IS_PENDING, FLAG_PUBLISHED) }
        val update = providerCall { resolver.update(uri, ready, null, null) }
        if (update.getOrNull() == 1) {
            state = State.PUBLISHED
            return
        }

        // A lost provider reply can leave an already published file. Only a positive read
        // of this exact row may recover the commit or authorize cleanup after a failed update.
        state = State.UNKNOWN
        val lookup = providerCall { readState() }
        state = lookup.getOrDefault(State.UNKNOWN)
        val published = state == State.PUBLISHED
        diagnostics.record(
            level = if (published) DiagnosticLevel.WARN else DiagnosticLevel.ERROR,
            stage = DiagnosticStage.STORAGE,
            event = "storage.mediastore.publish_checked",
            opId = opId,
            errorKind = when {
                published -> null
                update.exceptionOrNull() is SecurityException -> DiagnosticErrorKind.STORAGE_PERMISSION
                else -> DiagnosticErrorKind.IO_SOURCE
            },
            fields = buildMap {
                put("mediaId", uri.lastPathSegment.orEmpty())
                put("state", state.name)
                update.onSuccess { put("updatedRows", it.toString()) }
                update.onFailure { put("updateError", it.javaClass.simpleName) }
                lookup.onFailure { put("queryError", it.javaClass.simpleName) }
            },
        )
        if (published) return
        val failure = update.exceptionOrNull()
            ?: IOException("MediaStore publication unconfirmed: rows=${update.getOrNull()}, state=$state")
        lookup.exceptionOrNull()?.takeUnless { it === failure }?.let { failure.addSuppressed(it) }
        throw failure
    }

    fun discardIfPending() {
        if (state != State.PENDING) return
        // The row can become public between verification and abort. Recheck in the delete itself.
        val deletion = runCatching { resolver.delete(uri, "$IS_PENDING = ?", arrayOf(FLAG_PENDING.toString())) }
        if (deletion.getOrNull() == 1) return
        diagnostics.record(
            level = if (deletion.getOrNull() == 0) DiagnosticLevel.DEBUG else DiagnosticLevel.WARN,
            stage = DiagnosticStage.STORAGE,
            event = "storage.mediastore.discard_unconfirmed",
            opId = opId,
            fields = buildMap {
                put("mediaId", uri.lastPathSegment.orEmpty())
                deletion.onSuccess { put("deletedRows", it.toString()) }
                deletion.onFailure { put("errorType", it.javaClass.simpleName) }
            },
        )
    }

    private fun readState(): State {
        val cursor = resolver.query(uri, arrayOf(IS_PENDING), null, null, null) ?: return State.UNKNOWN
        cursor.use {
            if (!it.moveToFirst()) return State.MISSING
            val column = it.getColumnIndex(IS_PENDING)
            if (it.count != 1 || column < 0 || it.getType(column) != Cursor.FIELD_TYPE_INTEGER) return State.UNKNOWN
            return when (it.getLong(column)) {
                FLAG_PUBLISHED.toLong() -> State.PUBLISHED
                FLAG_PENDING.toLong() -> State.PENDING
                else -> State.UNKNOWN
            }
        }
    }

    private inline fun <T> providerCall(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (err: CancellationException) {
        throw err
    } catch (err: Exception) {
        Result.failure(err)
    }

    companion object {
        const val FLAG_PENDING = 1
        private const val FLAG_PUBLISHED = 0
    }
}
