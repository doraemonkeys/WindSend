package com.doraemon.windsend.share

import android.content.Intent
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.lifecycleScope
import com.doraemon.windsend.MainActivity
import com.doraemon.windsend.R
import com.doraemon.windsend.WindSendApplication
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.platform.ProvideAppLocale
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.runtime.AppGraph
import com.doraemon.windsend.transfer.TransferForegroundService
import com.doraemon.windsend.transfer.TransferHandle
import com.doraemon.windsend.transfer.TransferOutcome
import com.doraemon.windsend.ui.theme.ThemePreference
import com.doraemon.windsend.ui.theme.WindSendTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Lightweight translucent Activity handling Android `ACTION_SEND` and `ACTION_SEND_MULTIPLE`.
 *
 * High-frequency UX contract:
 * - Waits for async `DeviceRepository` hydration (~2-5 ms on cold start) so a cold share never
 *   falsely reports zero paired devices.
 * - Single configured device -> sends immediately with zero extra taps.
 * - Multiple devices -> shows an instant Material 3 picker bottom sheet overlaying the calling app.
 * - Fast transfers complete with a crisp Toast and drop straight back into the calling app; large
 *   file transfers can also be moved to the background (retaining `content://` grants via
 *   [TransferForegroundService]) so users are never stuck waiting on a translucent sheet.
 */
class ShareReceiverActivity : ComponentActivity() {
    private lateinit var graph: AppGraph
    private var shareOpId: String = ""
    private var sendAttemptCount: Int = 0
    private var payload: SharedPayload = SharedPayload.Empty
    private val sheetState = mutableStateOf<ShareSheetState>(ShareSheetState.LoadingDevices)
    private val sheetVisible = mutableStateOf(true)
    private var dismissRequested: Boolean = false
    private var allDevices: List<DeviceProfile> = emptyList()
    private var activeSendJob: Job? = null
    // Observable state so the "Background" button appears immediately without a Compose race.
    private val activeTransferHandle = mutableStateOf<TransferHandle?>(null)
    private var activeSendingDevice: DeviceProfile? = null
    private var handedOffToBackground: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        suppressActivityOpenTransition()
        enableEdgeToEdge()

        graph = (application as WindSendApplication).appGraph
        shareOpId = graph.diagnostics.nextOperationId()
        payload = ShareIntentParser.parse(intent)

        if (payload == SharedPayload.Empty) {
            graph.diagnostics.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.SHARE,
                event = "share.intent.empty",
                opId = shareOpId,
                fields = mapOf("action" to (intent?.action ?: "null")),
            )
            Toast.makeText(this, getString(R.string.share_empty_payload), Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val directTargetDeviceId = ShareIntentParser.extractDirectShareDeviceId(intent)
        val fileCount = (payload as? SharedPayload.Files)?.uris?.size ?: 0
        val hasText = payload is SharedPayload.TextOnly ||
            (payload as? SharedPayload.Files)?.companionText != null
        graph.diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.SHARE,
            event = "share.intent.received",
            opId = shareOpId,
            fields = mapOf(
                "fileCount" to fileCount.toString(),
                "hasText" to hasText.toString(),
                "directShare" to (directTargetDeviceId != null).toString(),
            ),
        )

        // Fast path on warm process: resolve already-hydrated devices synchronously before
        // setContent so high-frequency shares never flash a 1-frame LoadingDevices bar.
        val currentStore = graph.deviceStoreState.value
        if (currentStore is DeviceStoreState.Ready) {
            applyReadyDevices(currentStore.devices, directTargetDeviceId)
        } else {
            lifecycleScope.launch {
                val ready = graph.deviceStoreState
                    .filterIsInstance<DeviceStoreState.Ready>()
                    .first()
                applyReadyDevices(ready.devices, directTargetDeviceId)
            }
        }

        setContent {
            val settings by graph.settings.collectAsState()
            val activeTransfers by graph.activeTransfers.collectAsState()
            val currentState = sheetState.value
            val currentTransfer = (currentState as? ShareSheetState.Sending)?.let {
                activeTransfers[it.device.id]
            }
            val canContinueInBackground = payload is SharedPayload.Files &&
                currentState is ShareSheetState.Sending &&
                activeTransferHandle.value != null
            val systemDark = isSystemInDarkTheme()
            val effectiveDark = when (settings.themePreference) {
                ThemePreference.FOLLOW_SYSTEM -> systemDark
                ThemePreference.LIGHT -> false
                ThemePreference.DARK -> true
            }

            DisposableEffect(effectiveDark) {
                val navStyle = if (effectiveDark) {
                    SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                } else {
                    SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                }
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
                    navigationBarStyle = navStyle,
                )
                onDispose {}
            }

            ProvideAppLocale(language = settings.appLanguage) {
                WindSendTheme(
                    themePreference = settings.themePreference,
                    colorSeed = settings.colorSeed,
                    useDynamicColor = settings.useDynamicColor,
                ) {
                    BackHandler {
                        if (currentState is ShareSheetState.Sending) {
                            cancelAndClose()
                        } else {
                            dismissWithAnimation()
                        }
                    }

                    ShareSheetContent(
                        visible = sheetVisible.value,
                        state = currentState,
                        payload = payload,
                        activeTransfer = currentTransfer,
                        onSelectDevice = ::startSending,
                        onRetry = ::startSending,
                        onRetryCompanionText = ::retryCompanionText,
                        onSwitchDevice = { devices ->
                            sheetState.value = ShareSheetState.SelectDevice(devices)
                        },
                        onContinueInBackground = if (canContinueInBackground) {
                            ::continueInBackgroundAndClose
                        } else {
                            null
                        },
                        onCancelTransfer = ::cancelAndClose,
                        onOpenMainApp = {
                            startActivity(
                                Intent(this, MainActivity::class.java).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                                },
                            )
                            finishImmediately()
                        },
                        onOpenDiagnostics = { opId ->
                            startActivity(MainActivity.createDiagnosticsIntent(this, opId))
                            finishImmediately()
                        },
                        onDismiss = ::dismissWithAnimation,
                    )
                }
            }
        }
    }

    private fun applyReadyDevices(devices: List<DeviceProfile>, directTargetDeviceId: String?) {
        allDevices = devices
        val directTarget = directTargetDeviceId?.let { targetId ->
            devices.firstOrNull { it.id == targetId }
        }
        if (directTarget != null) {
            startSending(directTarget)
            return
        }
        if (directTargetDeviceId != null) {
            graph.diagnostics.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.SHARE,
                event = "share.direct_target.missing",
                opId = shareOpId,
                deviceId = directTargetDeviceId,
            )
        }
        when (devices.size) {
            0 -> sheetState.value = ShareSheetState.NoDevices
            1 -> startSending(devices.first())
            else -> sheetState.value = ShareSheetState.SelectDevice(devices)
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!::graph.isInitialized) return
        // If the user presses Home or switches apps mid-upload, seamlessly transfer content://
        // read permissions to TransferForegroundService and hand off completion notifications so
        // lazy multi-file uploads never hit SecurityException or finish silently.
        if (!handoffActiveShareToBackground(reason = "share_user_leave_handoff", showToast = false)) {
            graph.transferForegroundController.onUserLeavingForeground()
        }
    }

    override fun onDestroy() {
        if (isFinishing && !handedOffToBackground) {
            activeTransferHandle.value?.cancel()
            activeSendJob?.cancel()
        }
        super.onDestroy()
    }

    private fun startSending(device: DeviceProfile) {
        if (activeSendJob?.isActive == true) return
        handedOffToBackground = false
        activeSendingDevice = device
        sheetState.value = ShareSheetState.Sending(device)
        graph.shareShortcuts.reportDeviceUsedAsync(device.id)
        val attemptIndex = sendAttemptCount++
        val attemptOpId = if (attemptIndex == 0) {
            shareOpId
        } else {
            graph.diagnostics.nextOperationId().also { retryOpId ->
                graph.diagnostics.record(
                    level = DiagnosticLevel.INFO,
                    stage = DiagnosticStage.SHARE,
                    event = "share.send.retry",
                    opId = retryOpId,
                    deviceId = device.id,
                    fields = mapOf(
                        "attempt" to (attemptIndex + 1).toString(),
                        "initialShareOpId" to shareOpId,
                    ),
                )
            }
        }

        activeSendJob = lifecycleScope.launch {
            try {
                // Keep the sheet UI non-blocking on cold start, then synchronize settings and the
                // initial network snapshot right before dialing so cold cellular Direct Share
                // never stalls on a dead 2s LAN TCP timeout or sends a fallback Build.MODEL name.
                graph.awaitTransferEnvironmentReady(
                    needsNetworkSnapshot = device.canUseRelay || device.autoSelect,
                )
                when (val content = payload) {
                    SharedPayload.Empty -> finishImmediately()

                    is SharedPayload.TextOnly -> {
                        withContext(DiagnosticOperationContext(attemptOpId)) {
                            graph.deviceOperations.sendTextToDevice(deviceId = device.id, text = content.text)
                        }
                        completeAndFinish(device)
                    }

                    is SharedPayload.Files -> {
                        val handle = graph.startFileUpload(
                            deviceId = device.id,
                            uris = content.uris,
                            emitGlobalCompletionEvent = false,
                            opId = attemptOpId,
                        )
                        activeTransferHandle.value = handle
                        val outcome = handle.awaitOutcome()
                        // Clear active transfer handle immediately once upload completes so
                        // onUserLeaveHint or "Background" during companion-text delivery cannot
                        // hand off an already-completed upload and paste companion text twice.
                        if (!handedOffToBackground) {
                            activeTransferHandle.value = null
                            activeSendingDevice = null
                        }
                        when (outcome) {
                            is TransferOutcome.Success -> {
                                val caption = content.companionText
                                val delivery = ShareCompanionTextDeliverer.deliver(
                                    deviceId = device.id,
                                    companionText = caption,
                                    opId = outcome.diagnosticOpId ?: attemptOpId,
                                    source = ShareCompanionTextDeliverer.SOURCE_FOREGROUND,
                                    diagnostics = graph.diagnostics,
                                    sendText = graph.deviceOperations::sendTextToDevice,
                                )
                                when (delivery) {
                                    CompanionTextDeliveryResult.Skipped,
                                    CompanionTextDeliveryResult.Delivered,
                                    -> completeAndFinish(device)

                                    is CompanionTextDeliveryResult.Failed -> {
                                        sheetState.value = ShareSheetState.CompanionTextFailed(
                                            device = device,
                                            companionText = caption.orEmpty(),
                                            error = delivery.error,
                                            diagnosticOpId = outcome.diagnosticOpId ?: attemptOpId,
                                        )
                                    }
                                }
                            }

                            is TransferOutcome.Cancelled -> if (!dismissRequested) finishImmediately()

                            is TransferOutcome.Failed -> {
                                sheetState.value = ShareSheetState.Failed(
                                    device = device,
                                    failure = ShareFailure.Transfer(outcome),
                                    allDevices = allDevices,
                                    diagnosticOpId = outcome.diagnosticOpId ?: attemptOpId,
                                )
                            }
                        }
                    }
                }
            } catch (_: CancellationException) {
                if (!handedOffToBackground && !dismissRequested) finishImmediately()
            } catch (err: Throwable) {
                if (!handedOffToBackground) {
                    if (err !is ProtocolException) {
                        graph.diagnostics.record(
                            level = DiagnosticLevel.ERROR,
                            stage = DiagnosticStage.SHARE,
                            event = "share.send.failed",
                            opId = attemptOpId,
                            deviceId = device.id,
                            errorKind = UserErrorMessageMapper.classifyErrorKind(err),
                            fields = mapOf(
                                "errorType" to err::class.java.simpleName,
                                "errorMessage" to (err.message ?: "no message"),
                            ),
                        )
                    }
                    sheetState.value = ShareSheetState.Failed(
                        device = device,
                        failure = ShareFailure.Error(err),
                        allDevices = allDevices,
                        diagnosticOpId = attemptOpId,
                    )
                }
            } finally {
                if (!handedOffToBackground) {
                    activeTransferHandle.value = null
                    activeSendingDevice = null
                }
            }
        }
    }

    private fun retryCompanionText(device: DeviceProfile, companionText: String) {
        if (activeSendJob?.isActive == true) return
        if (companionText.isBlank()) {
            completeAndFinish(device)
            return
        }
        handedOffToBackground = false
        activeTransferHandle.value = null
        activeSendingDevice = device
        sheetState.value = ShareSheetState.Sending(device = device, companionTextOnly = true)
        val attemptIndex = sendAttemptCount++
        val retryOpId = graph.diagnostics.nextOperationId().also { opId ->
            graph.diagnostics.record(
                level = DiagnosticLevel.INFO,
                stage = DiagnosticStage.SHARE,
                event = "share.companion_text.retry",
                opId = opId,
                deviceId = device.id,
                fields = mapOf(
                    "attempt" to (attemptIndex + 1).toString(),
                    "initialShareOpId" to shareOpId,
                ),
            )
        }

        activeSendJob = lifecycleScope.launch {
            try {
                graph.awaitTransferEnvironmentReady(
                    needsNetworkSnapshot = device.canUseRelay || device.autoSelect,
                )
                val delivery = ShareCompanionTextDeliverer.deliver(
                    deviceId = device.id,
                    companionText = companionText,
                    opId = retryOpId,
                    source = ShareCompanionTextDeliverer.SOURCE_FOREGROUND_RETRY,
                    diagnostics = graph.diagnostics,
                    sendText = graph.deviceOperations::sendTextToDevice,
                )
                when (delivery) {
                    CompanionTextDeliveryResult.Skipped,
                    CompanionTextDeliveryResult.Delivered,
                    -> completeAndFinish(device)

                    is CompanionTextDeliveryResult.Failed -> {
                        sheetState.value = ShareSheetState.CompanionTextFailed(
                            device = device,
                            companionText = companionText,
                            error = delivery.error,
                            diagnosticOpId = retryOpId,
                        )
                    }
                }
            } catch (_: CancellationException) {
                if (!handedOffToBackground && !dismissRequested) finishImmediately()
            } finally {
                if (!handedOffToBackground) {
                    activeTransferHandle.value = null
                    activeSendingDevice = null
                }
            }
        }
    }

    private fun continueInBackgroundAndClose() {
        handoffActiveShareToBackground(reason = "share_background_handoff", showToast = true)
    }

    private fun handoffActiveShareToBackground(reason: String, showToast: Boolean): Boolean {
        if (handedOffToBackground) return true
        val handle = activeTransferHandle.value ?: return false
        val device = activeSendingDevice ?: return false
        val filesPayload = payload as? SharedPayload.Files ?: return false
        if (graph.activeTransfers.value[device.id]?.transferId != handle.transferId) {
            return false
        }

        // Transfer temporary URI read permissions to TransferForegroundService BEFORE finishing
        // this Activity. If Android refuses FGS promotion, keep the sheet alive so content://
        // grants stay valid until the upload completes rather than crashing with SecurityException.
        val grantableUriStrings = TransferForegroundService.filterGrantableContentUris(filesPayload.uris)
            .map { it.toString() }
        val promoted = graph.transferForegroundController.promoteForBackgroundHandoff(
            reason = reason,
            grantedUriStrings = grantableUriStrings,
        ) {
            TransferForegroundService.retainSharedUriPermissions(this, filesPayload.uris)
        }
        if (!promoted) {
            val stillActive = graph.activeTransfers.value.containsKey(device.id)
            if (showToast && stillActive) {
                Toast.makeText(
                    applicationContext,
                    getString(R.string.share_background_handoff_failed),
                    Toast.LENGTH_SHORT,
                ).show()
            }
            return false
        }

        handedOffToBackground = true
        graph.trackBackgroundShareUpload(
            handle = handle,
            deviceId = device.id,
            deviceName = device.name,
            companionText = filesPayload.companionText,
        )
        activeTransferHandle.value = null
        activeSendJob?.cancel()
        if (showToast) {
            Toast.makeText(
                applicationContext,
                getString(R.string.share_continuing_in_background, device.name),
                Toast.LENGTH_SHORT,
            ).show()
        }
        finishImmediately()
        return true
    }

    private fun completeAndFinish(device: DeviceProfile) {
        Toast.makeText(
            applicationContext,
            getString(R.string.share_sent_to, device.name),
            Toast.LENGTH_SHORT,
        ).show()
        finishImmediately()
    }

    private fun cancelAndClose() {
        handedOffToBackground = false
        activeTransferHandle.value?.cancel()
        activeSendJob?.cancel()
        dismissWithAnimation()
    }

    private fun dismissWithAnimation() {
        if (dismissRequested || isFinishing) return
        dismissRequested = true
        sheetVisible.value = false
        lifecycleScope.launch {
            delay(SHARE_SHEET_EXIT_MS.toLong())
            finishImmediately()
        }
    }

    private fun finishImmediately() {
        finish()
        suppressActivityCloseTransition()
    }

    private fun suppressActivityOpenTransition() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun suppressActivityCloseTransition() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
