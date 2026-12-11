package com.doraemon.windsend.share

import android.content.Context
import android.widget.Toast
import com.doraemon.windsend.R
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.runtime.AppUiSettings
import com.doraemon.windsend.transfer.TransferHandle
import com.doraemon.windsend.transfer.TransferNotificationManager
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
    private val settingsProvider: () -> AppUiSettings,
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
                    val companionErrorText = (delivery as? CompanionTextDeliveryResult.Failed)?.let { failed ->
                        UserErrorMessageMapper.formatThrowable(
                            resources = applicationContext.resources,
                            err = failed.error,
                        )
                    }
                    val current = settingsProvider()
                    val notified = TransferNotificationManager.postCompletionNotification(
                        context = applicationContext,
                        outcome = outcome,
                        fileSaveTreeUri = current.fileSaveTreeUri,
                        imageSaveTreeUri = current.imageSaveTreeUri,
                        companionTextError = companionErrorText,
                    )
                    diagnostics.record(
                        level = if (companionErrorText != null) DiagnosticLevel.WARN else DiagnosticLevel.INFO,
                        stage = DiagnosticStage.SHARE,
                        event = "share.background_handoff.complete",
                        opId = outcome.diagnosticOpId,
                        deviceId = deviceId,
                        errorKind = (delivery as? CompanionTextDeliveryResult.Failed)?.errorKind,
                        fields = mapOf(
                            "notified" to notified.toString(),
                            "hadCompanionText" to hadCompanionText.toString(),
                            "companionTextDelivered" to (delivery !is CompanionTextDeliveryResult.Failed).toString(),
                        ),
                    )
                    if (!notified) {
                        if (companionErrorText != null) {
                            showToast(
                                applicationContext.getString(
                                    R.string.share_companion_text_failed_toast,
                                    deviceName,
                                    companionErrorText,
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
                    val current = settingsProvider()
                    val notified = TransferNotificationManager.postCompletionNotification(
                        context = applicationContext,
                        outcome = outcome,
                        fileSaveTreeUri = current.fileSaveTreeUri,
                        imageSaveTreeUri = current.imageSaveTreeUri,
                    )
                    val localizedError = UserErrorMessageMapper.formatTransferFailure(
                        resources = applicationContext.resources,
                        outcome = outcome,
                    )
                    diagnostics.record(
                        level = DiagnosticLevel.WARN,
                        stage = DiagnosticStage.SHARE,
                        event = "share.background_handoff.failed",
                        opId = outcome.diagnosticOpId,
                        deviceId = deviceId,
                        errorKind = outcome.errorKind,
                        fields = mapOf(
                            "notified" to notified.toString(),
                            "failureKind" to outcome.failureKind.name,
                            "detail" to (outcome.detailMessage ?: "none"),
                        ),
                    )
                    if (!notified) {
                        showToast(
                            applicationContext.getString(R.string.share_failed_toast, deviceName, localizedError),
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
