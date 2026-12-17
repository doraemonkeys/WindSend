package com.doraemon.windsend.transfer

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.protocol.transfer.DownloadPlan
import com.doraemon.windsend.protocol.transfer.DownloadResult
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import kotlinx.coroutines.CancellationException

// Only the original plan can rule out a clipboard action. An explicit copy always has a result.
sealed interface DownloadPublication {
    val failed: Boolean
    val traceName: String

    data object NotApplicable : DownloadPublication {
        override val failed = false
        override val traceName = "NOT_APPLICABLE"
    }

    val copySkippedOrFailed get() = this is DownloadClipboardResult && !copied
}

enum class DownloadClipboardResult : DownloadPublication {
    TEXT,
    FILE,
    NEWER_CLIP,
    UNVERIFIED_CLIP,
    SOURCE_UNAVAILABLE,
    CONTENT_READ_FAILED,
    WRITE_FAILED;

    val copied get() = this == TEXT || this == FILE
    override val traceName get() = name
    override val failed get() = when (this) {
        SOURCE_UNAVAILABLE, CONTENT_READ_FAILED, WRITE_FAILED -> true
        TEXT, FILE, NEWER_CLIP, UNVERIFIED_CLIP -> false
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
): DownloadPublication {
    if (!plan.isStandaloneFile || result.fileCount != 1) return DownloadPublication.NotApplicable

    val item = result.savedItems.singleOrNull()
    var failure: Exception? = null
    val outcome = try {
        if (item == null) DownloadClipboardResult.SOURCE_UNAVAILABLE else publish(item, requestedAtMillis)
    } catch (err: CancellationException) {
        throw err
    } catch (err: Exception) {
        // Storage has committed. A revoked URI or clipboard denial must not trigger a retry.
        failure = err
        DownloadClipboardResult.WRITE_FAILED
    }
    diagnostics.record(
        level = if (outcome.failed) DiagnosticLevel.WARN else DiagnosticLevel.INFO,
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
