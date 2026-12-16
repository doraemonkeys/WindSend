package com.doraemon.windsend.transfer

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.protocol.transfer.DownloadPlan
import com.doraemon.windsend.protocol.transfer.DownloadResult
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import kotlinx.coroutines.CancellationException

enum class DownloadClipboardResult {
    NOT_APPLICABLE,
    TEXT,
    FILE,
    NEWER_CLIP,
    UNVERIFIED_CLIP,
    FAILED;

    val copied get() = this == TEXT || this == FILE

    val copySkippedOrFailed: Boolean
        get() = when (this) {
            NEWER_CLIP, UNVERIFIED_CLIP, FAILED -> true
            NOT_APPLICABLE, TEXT, FILE -> false
        }
}

fun interface DownloadClipboard {
    suspend fun publish(item: SavedDownloadItem, requestedAtMillis: Long): DownloadClipboardResult
}

// A folder containing one file is still a folder, even if no empty directories were created.
internal val DownloadPlan.isStandaloneFile: Boolean
    get() = directories.isEmpty() && files.singleOrNull()?.relativeParentDir?.isEmpty() == true

internal suspend fun DownloadClipboard.publishIfStandalone(
    plan: DownloadPlan,
    result: DownloadResult,
    requestedAtMillis: Long,
    diagnostics: DiagnosticRecorder,
    opId: String,
    deviceId: String,
): DownloadClipboardResult {
    if (!plan.isStandaloneFile || result.fileCount != 1) return DownloadClipboardResult.NOT_APPLICABLE

    val item = result.savedItems.singleOrNull()
    var failure: Exception? = null
    val outcome = try {
        if (item == null) DownloadClipboardResult.FAILED else publish(item, requestedAtMillis)
    } catch (err: CancellationException) {
        throw err
    } catch (err: Exception) {
        // Storage has committed. A revoked URI or clipboard denial must not trigger a retry.
        failure = err
        DownloadClipboardResult.FAILED
    }
    diagnostics.record(
        level = if (outcome == DownloadClipboardResult.FAILED) DiagnosticLevel.WARN else DiagnosticLevel.INFO,
        stage = DiagnosticStage.CLIPBOARD,
        event = "clipboard.download.publish",
        opId = opId,
        deviceId = deviceId,
        fields = buildMap {
            put("outcome", outcome.name)
            put("bytes", result.totalBytes.toString())
            item?.let { put("mime", it.mimeType) }
            failure?.let { put("errorType", it.javaClass.simpleName) }
        },
    )
    return outcome
}
