package com.doraemon.windsend.transfer

import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.history.TransferHistoryRecorder
import com.doraemon.windsend.protocol.PathType
import com.doraemon.windsend.protocol.RouteTransferInfo
import com.doraemon.windsend.protocol.device.DeviceActionExecutor
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.device.DeviceProfileStore
import com.doraemon.windsend.protocol.device.DeviceRuntimeRegistry
import com.doraemon.windsend.protocol.device.VerifiedLanEndpoint
import com.doraemon.windsend.protocol.discovery.DeviceDiscoveryService
import com.doraemon.windsend.protocol.transfer.DownloadDestinationFactory
import com.doraemon.windsend.protocol.transfer.DownloadPlan
import com.doraemon.windsend.protocol.transfer.FileDownloader
import com.doraemon.windsend.protocol.transfer.FileUploader
import com.doraemon.windsend.protocol.transfer.SessionConnector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow

internal const val TRANSFER_TEST_SECRET_HEX =
    "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"

internal fun sampleProfile(id: String, name: String): DeviceProfile {
    return DeviceProfile(
        id = id,
        name = name,
        ip = "127.0.0.1",
        secretKeyHex = TRANSFER_TEST_SECRET_HEX,
        trustedCertificatePem = "-----BEGIN CERTIFICATE-----\nFAKE\n-----END CERTIFICATE-----",
        autoSelect = false,
    )
}

internal fun singleDownloadPlan(remotePath: String, size: Long): DownloadPlan =
    DownloadPlan.fromServerItems(listOf(RouteTransferInfo(remotePath, size, PathType.FILE)))

internal fun createCoordinator(
    scope: CoroutineScope,
    profiles: Map<String, DeviceProfile> = emptyMap(),
    devices: MutableStateFlow<DeviceStoreState> = MutableStateFlow(DeviceStoreState.Ready(profiles.values.toList())),
    connector: SessionConnector,
    destinationFactoryProvider: () -> DownloadDestinationFactory = { error("Unexpected download destination") },
    downloadClipboard: DownloadClipboard = DownloadClipboard { _, _ -> DownloadClipboardResult.WRITE_FAILED },
    awaitEnvironmentReady: suspend (DeviceProfile) -> Unit = {},
    onTransferLifecycleChanged: () -> Unit = {},
    diagnostics: DiagnosticRecorder = DiagnosticRecorder(),
    onCompletionEvent: (TransferCompletionEvent) -> Unit = {},
    historyRecorder: TransferHistoryRecorder = TransferHistoryRecorder.NoOp,
    registry: ActiveTransferRegistry = ActiveTransferRegistry(),
): TransferCoordinator {
    val discovery = object : DeviceDiscoveryService {
        override suspend fun discover(localDeviceName: String, port: Int, probeTimeoutMs: Int) =
            error("unused")

        override suspend fun pairAt(endpoint: DeviceEndpoint, localDeviceName: String, timeoutMs: Int) =
            error("unused")

        override suspend fun findServer(
            profile: DeviceProfile,
            localDeviceName: String,
            probeTimeoutMs: Int,
        ): VerifiedLanEndpoint? = null
    }
    val store = object : DeviceProfileStore {
        override fun findById(deviceId: String) = (devices.value as? DeviceStoreState.Ready)?.findById(deviceId)
        override suspend fun updateById(deviceId: String, transform: (DeviceProfile) -> DeviceProfile?) =
            error("Unexpected discovery")
    }
    val executor = DeviceActionExecutor(discovery, DeviceRuntimeRegistry(), diagnostics, store)
    return TransferCoordinator(
        scope = scope,
        actionExecutor = executor,
        uploader = FileUploader(diagnostics = diagnostics),
        downloader = FileDownloader(diagnostics = diagnostics),
        destinationFactoryProvider = destinationFactoryProvider,
        devices = devices,
        localDeviceNameProvider = { "Pixel-Unit" },
        connectorFactory = { _, _, _ -> connector },
        downloadClipboard = downloadClipboard,
        awaitEnvironmentReady = awaitEnvironmentReady,
        onTransferLifecycleChanged = onTransferLifecycleChanged,
        diagnostics = diagnostics,
        onCompletionEvent = onCompletionEvent,
        historyRecorder = historyRecorder,
        registry = registry,
    )
}
