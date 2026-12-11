package com.doraemon.windsend.share

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.platform.UserErrorMessageMapper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

internal sealed interface CompanionTextDeliveryResult {
    data object Skipped : CompanionTextDeliveryResult

    data object Delivered : CompanionTextDeliveryResult

    data class Failed(
        val error: Throwable,
        val errorKind: DiagnosticErrorKind,
    ) : CompanionTextDeliveryResult
}

/**
 * Shared delivery helper for `ACTION_SEND` / `ACTION_SEND_MULTIPLE` companion text across both
 * foreground [ShareReceiverActivity] and [BackgroundShareTracker].
 *
 * Keeps structured concurrency intact (never swallowing [CancellationException]), propagates the
 * parent share's `opId` into downstream transport logs, and emits a privacy-safe diagnostic trace
 * on failure without ever logging raw text content.
 */
internal object ShareCompanionTextDeliverer {
    const val SOURCE_FOREGROUND: String = "foreground"
    const val SOURCE_FOREGROUND_RETRY: String = "foreground_retry"
    const val SOURCE_BACKGROUND_HANDOFF: String = "background_handoff"

    suspend fun deliver(
        deviceId: String,
        companionText: String?,
        opId: String?,
        source: String,
        diagnostics: DiagnosticRecorder,
        sendText: suspend (deviceId: String, text: String) -> Unit,
    ): CompanionTextDeliveryResult {
        if (companionText.isNullOrBlank()) {
            return CompanionTextDeliveryResult.Skipped
        }
        val cleanOpId = opId?.takeIf { it.isNotBlank() }
        return try {
            if (cleanOpId != null) {
                withContext(DiagnosticOperationContext(cleanOpId)) {
                    sendText(deviceId, companionText)
                }
            } else {
                sendText(deviceId, companionText)
            }
            CompanionTextDeliveryResult.Delivered
        } catch (err: CancellationException) {
            throw err
        } catch (err: Throwable) {
            val errorKind = UserErrorMessageMapper.classifyErrorKind(err)
            diagnostics.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.SHARE,
                event = "share.companion_text.failed",
                opId = cleanOpId,
                deviceId = deviceId,
                errorKind = errorKind,
                fields = mapOf(
                    "source" to source,
                    "textLength" to companionText.length.toString(),
                    "errorType" to err::class.java.simpleName,
                    "errorMessage" to (err.message ?: "no message"),
                ),
            )
            CompanionTextDeliveryResult.Failed(
                error = err,
                errorKind = errorKind,
            )
        }
    }
}
