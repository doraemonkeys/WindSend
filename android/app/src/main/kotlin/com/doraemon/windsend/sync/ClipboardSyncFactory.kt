package com.doraemon.windsend.sync

import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.history.TransferHistoryRecorder
import com.doraemon.windsend.io.SavedMediaHandle
import com.doraemon.windsend.platform.ClipboardBridge
import com.doraemon.windsend.protocol.client.WindSendClient
import com.doraemon.windsend.protocol.device.DeviceActionExecutor
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.sync.ClipboardSyncTransportConnector
import kotlinx.coroutines.CoroutineScope

internal class ClipboardSyncFactory(
    private val scope: CoroutineScope,
    private val clipboardBridge: ClipboardBridge,
    private val client: WindSendClient,
    private val actionExecutor: DeviceActionExecutor,
    private val resolveDevice: (String) -> DeviceProfile?,
    private val localDeviceNameProvider: () -> String,
    private val awaitTransferEnvironmentReady: suspend (needsNetworkSnapshot: Boolean) -> Unit,
    private val saveImageHandler: suspend (fileName: String, pngBytes: ByteArray) -> SavedMediaHandle?,
    private val historyRecorder: TransferHistoryRecorder,
    private val diagnostics: DiagnosticRecorder,
) {
    fun create(initialProfile: DeviceProfile, page: ClipboardSyncPage): ClipboardSyncController {
        val adapter = AndroidClipboardSyncAdapter(clipboardBridge)
        return ClipboardSyncController(
            initialDevice = initialProfile,
            page = page,
            parentScope = scope,
            localAdapter = adapter,
            transportConnectorFactory = { buildTransportConnector(initialProfile.id) },
            historyRecorder = historyRecorder,
            saveImageHandler = saveImageHandler,
            diagnostics = diagnostics,
        )
    }

    private fun buildTransportConnector(deviceId: String): ClipboardSyncTransportConnector {
        return ClipboardSyncTransportConnector {
            val latest = resolveDevice(deviceId)
            awaitTransferEnvironmentReady(latest == null || latest.canUseRelay || latest.autoSelect)
            val localName = localDeviceNameProvider()
            actionExecutor.execute(
                deviceId = deviceId,
                actionName = "subscribeClipboard",
                localDeviceName = localName,
            ) { profile ->
                client.openClipboardSyncTransport(
                    profile = profile,
                    localDeviceName = localName,
                )
            }
        }
    }
}
