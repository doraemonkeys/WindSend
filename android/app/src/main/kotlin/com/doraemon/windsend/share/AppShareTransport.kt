package com.doraemon.windsend.share

import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.runtime.AppGraph
import com.doraemon.windsend.transfer.CompletionDestination
import com.doraemon.windsend.transfer.TransferHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class AppShareTransport(private val graph: AppGraph) : ShareTransport {
    override fun reportDeviceUsed(deviceId: String) = graph.shareShortcuts.reportDeviceUsedAsync(deviceId)

    override suspend fun awaitReady(device: DeviceProfile) {
        // Only a route that could change with network availability should wait for the first snapshot.
        graph.awaitTransferEnvironmentReady(needsNetworkSnapshot = device.canUseRelay || device.autoSelect)
    }

    override suspend fun sendText(deviceId: String, text: String) = withContext(Dispatchers.IO) {
        // Keep the continuation between TLS setup and the write off the first Compose frame.
        // Switching dispatchers preserves the session's cancellation and operation ID.
        graph.deviceOperations.sendTextToDevice(deviceId, text)
    }

    override fun upload(deviceId: String, files: SharedPayload.Files, operation: DiagnosticOperationContext): TransferHandle =
        graph.startFileUpload(
            deviceId = deviceId,
            uris = files.uris,
            completion = CompletionDestination.CALLER,
            operation = operation,
        )
}
