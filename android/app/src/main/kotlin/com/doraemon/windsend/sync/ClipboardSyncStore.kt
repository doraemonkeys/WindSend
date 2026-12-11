package com.doraemon.windsend.sync

import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.history.TransferHistoryRecorder
import com.doraemon.windsend.io.SavedMediaHandle
import com.doraemon.windsend.platform.ClipboardBridge
import com.doraemon.windsend.protocol.client.WindSendClient
import com.doraemon.windsend.protocol.device.DeviceActionExecutor
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.sync.ClipboardEchoFilter
import com.doraemon.windsend.protocol.sync.ClipboardSyncTransportConnector
import kotlinx.coroutines.CoroutineScope

/**
 * Strictly lazy in-memory store retaining active [ClipboardSyncController] instances across
 * Activity configuration changes (rotation, split-screen resize) and round-trips to
 * `DiagnosticsScreen`, while tearing them down cleanly as soon as the user navigates back to Home.
 */
class ClipboardSyncStore(
    private val scope: CoroutineScope,
    private val clipboardBridge: ClipboardBridge,
    private val client: WindSendClient,
    private val actionExecutor: DeviceActionExecutor,
    private val resolveDevice: (String) -> DeviceProfile?,
    private val onIpDiscovered: suspend (DeviceProfile, String) -> DeviceProfile,
    private val localDeviceNameProvider: () -> String,
    private val awaitTransferEnvironmentReady: suspend (needsNetworkSnapshot: Boolean) -> Unit,
    private val saveImageHandler: suspend (fileName: String, pngBytes: ByteArray) -> SavedMediaHandle?,
    private val historyRecorder: TransferHistoryRecorder,
    private val diagnostics: DiagnosticRecorder,
) {
    private val lock = Any()
    private val controllers = LinkedHashMap<String, ClipboardSyncController>()

    fun acquire(deviceId: String): ClipboardSyncController? {
        val profile = resolveDevice(deviceId) ?: return null
        val controller = synchronized(lock) {
            controllers[deviceId]?.also { existing ->
                existing.updateDevice(profile)
            } ?: createController(profile).also { created ->
                controllers[deviceId] = created
            }
        }
        controller.startIfNeeded()
        return controller
    }

    fun release(deviceId: String) {
        val removed = synchronized(lock) { controllers.remove(deviceId) }
        removed?.dispose()
    }

    fun releaseAll() {
        val removed = synchronized(lock) {
            controllers.values.toList().also { controllers.clear() }
        }
        removed.forEach { it.dispose() }
    }

    fun closeForDevice(deviceId: String) {
        release(deviceId)
    }

    fun updateDeviceIfActive(profile: DeviceProfile) {
        val existing = synchronized(lock) { controllers[profile.id] }
        existing?.updateDevice(profile)
    }

    private fun createController(initialProfile: DeviceProfile): ClipboardSyncController {
        val adapter = AndroidClipboardSyncAdapter(
            clipboardBridge = clipboardBridge,
            echoFilter = ClipboardEchoFilter(),
        )
        return ClipboardSyncController(
            initialDevice = initialProfile,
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
                resolveProfile = { resolveDevice(deviceId) },
                onIpDiscovered = onIpDiscovered,
            ) { profile ->
                client.openClipboardSyncTransport(
                    profile = profile,
                    localDeviceName = localName,
                )
            }
        }
    }
}
