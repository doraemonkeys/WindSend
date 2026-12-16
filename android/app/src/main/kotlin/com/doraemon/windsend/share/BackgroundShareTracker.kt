package com.doraemon.windsend.share

import android.content.Context
import android.widget.Toast
import com.doraemon.windsend.R
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.feedback.NotificationPostResult
import com.doraemon.windsend.platform.OperationFailure
import com.doraemon.windsend.platform.UserErrorMessage
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.transfer.TransferCompletionEvent
import com.doraemon.windsend.transfer.TransferHandle
import com.doraemon.windsend.transfer.TransferOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Watches share uploads handed off to background from [ShareReceiverActivity] so completion
 * delivers companion text plus a completion notification (falling back to a concise Toast when
 * notifications are disabled).
 */
internal class BackgroundShareTracker(
    private val applicationContext: Context,
    private val scope: CoroutineScope,
    private val diagnostics: DiagnosticRecorder,
    private val postNotification: (event: TransferCompletionEvent, companionFailure: UserErrorMessage?) -> NotificationPostResult,
    private val sendCompanionText: suspend (deviceId: String, text: String) -> Unit,
) {
    fun track(
        handle: TransferHandle,
        deviceId: String,
        deviceName: String,
        companionText: String?,
    ) {
        scope.launch {
            when (val outcome = handle.awaitOutcome()) {
                is TransferOutcome.Success -> {
                    val hadCompanionText = !companionText.isNullOrBlank()
                    val delivery = ShareCompanionTextDeliverer.deliver(
                        deviceId = deviceId,
                        companionText = companionText,
                        opId = outcome.diagnosticOpId,
                        source = ShareCompanionTextDeliverer.SOURCE_BACKGROUND_HANDOFF,
                        diagnostics = diagnostics,
                        sendText = sendCompanionText,
                    )
                    val companionFailure = (delivery as? CompanionTextDeliveryResult.Failed)?.let { failed ->
                        UserErrorMessageMapper.describeFailure(OperationFailure.from(failed.error))
                    }
                    val notification = postNotification(TransferCompletionEvent(handle.transferId, outcome), companionFailure)
                    diagnostics.record(
                        level = if (companionFailure != null) DiagnosticLevel.WARN else DiagnosticLevel.INFO,
                        stage = DiagnosticStage.SHARE,
                        event = "share.background_handoff.complete",
                        opId = outcome.diagnosticOpId,
                        deviceId = deviceId,
                        errorKind = (delivery as? CompanionTextDeliveryResult.Failed)?.errorKind,
                        fields = mapOf(
                            "notificationResult" to notification.name,
                            "hadCompanionText" to hadCompanionText.toString(),
                            "companionTextDelivered" to (delivery !is CompanionTextDeliveryResult.Failed).toString(),
                        ),
                    )
                    if (notification != NotificationPostResult.POSTED) {
                        if (companionFailure != null) {
                            showToast(
                                applicationContext.getString(
                                    R.string.share_companion_text_toast,
                                    deviceName,
                                    companionFailure.resolve(applicationContext.resources),
                                ),
                                Toast.LENGTH_LONG,
                            )
                        } else {
                            showToast(
                                applicationContext.getString(R.string.share_sent_to, deviceName),
                                Toast.LENGTH_SHORT,
                            )
                        }
                    }
                }

                is TransferOutcome.Failed -> {
                    val notification = postNotification(TransferCompletionEvent(handle.transferId, outcome), null)
                    diagnostics.record(
                        level = DiagnosticLevel.WARN,
                        stage = DiagnosticStage.SHARE,
                        event = "share.background_handoff.failed",
                        opId = outcome.diagnosticOpId,
                        deviceId = deviceId,
                        errorKind = outcome.errorKind,
                        fields = mapOf(
                            "notificationResult" to notification.name,
                            "failureKind" to outcome.failureKind.name,
                        ),
                    )
                    if (notification != NotificationPostResult.POSTED) {
                        showToast(
                            applicationContext.getString(
                                R.string.share_failed_toast, deviceName,
                                UserErrorMessageMapper.formatTransferFailure(applicationContext.resources, outcome),
                            ),
                            Toast.LENGTH_LONG,
                        )
                    }
                }

                is TransferOutcome.Cancelled -> {
                    diagnostics.record(
                        level = DiagnosticLevel.INFO,
                        stage = DiagnosticStage.SHARE,
                        event = "share.background_handoff.cancelled",
                        opId = outcome.diagnosticOpId,
                        deviceId = deviceId,
                    )
                }
            }
        }
    }

    private suspend fun showToast(message: String, duration: Int) {
        withContext(Dispatchers.Main.immediate) {
            Toast.makeText(applicationContext, message, duration).show()
        }
    }
}
