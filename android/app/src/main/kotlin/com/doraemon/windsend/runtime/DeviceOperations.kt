package com.doraemon.windsend.runtime

import androidx.core.net.toUri
import com.doraemon.windsend.data.DeviceNameResolver
import com.doraemon.windsend.data.DeviceRepository
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.data.awaitSettled
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.history.HistoryUriAccess
import com.doraemon.windsend.history.TransferHistoryRecorder
import com.doraemon.windsend.io.ContentUriUploadResolver
import com.doraemon.windsend.io.DownloadStorageStore
import com.doraemon.windsend.io.SavedMediaHandle
import com.doraemon.windsend.platform.ClipboardBridge
import com.doraemon.windsend.platform.LocalClipboardContent
import com.doraemon.windsend.protocol.SetRelayServerRequest
import com.doraemon.windsend.protocol.client.CopyPayload
import com.doraemon.windsend.protocol.client.MatchOutcome
import com.doraemon.windsend.protocol.client.SyncClipboardInput
import com.doraemon.windsend.protocol.client.SyncClipboardPayload
import com.doraemon.windsend.protocol.client.WindSendClient
import com.doraemon.windsend.protocol.device.DeviceActionExecutor
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.device.DeviceRuntimeRegistry
import com.doraemon.windsend.protocol.discovery.LanDiscoveryService
import com.doraemon.windsend.protocol.relay.RelayKdfCache
import com.doraemon.windsend.protocol.relay.RelayPingResult
import com.doraemon.windsend.protocol.transfer.DownloadPlan
import com.doraemon.windsend.share.ShareShortcutPublisher
import com.doraemon.windsend.transfer.TransferCoordinator
import com.doraemon.windsend.transfer.TransferStartKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.coroutines.coroutineContext

sealed interface CopyActionResult {
    data class TextCopied(
        val text: String,
        val copiedToClipboard: Boolean = true,
    ) : CopyActionResult

    data class ImageSaved(
        val saved: SavedMediaHandle,
        val copiedToClipboard: Boolean,
    ) : CopyActionResult

    data class DownloadStarted(
        val fileCount: Int,
        val directoryCount: Int,
        val totalBytes: Long,
    ) : CopyActionResult
}

sealed interface PushActionResult {
    data object EmptyClipboard : PushActionResult

    data class TextPushed(val charCount: Int) : PushActionResult

    data class TransferStarted(
        val isImage: Boolean,
        val itemCount: Int,
    ) : PushActionResult
}

enum class SyncSentKind {
    EMPTY,
    TEXT,
    IMAGE,
}

sealed interface SyncActionResult {
    data class TextReceived(
        val sentKind: SyncSentKind,
        val receivedText: String,
        val copiedToClipboard: Boolean = true,
    ) : SyncActionResult

    data class ImageReceived(
        val sentKind: SyncSentKind,
        val saved: SavedMediaHandle,
        val copiedToClipboard: Boolean,
    ) : SyncActionResult
}

/**
 * Coordinates device CRUD, pairing, clipboard operations, relay testing/push, and background LAN
 * IP healing, keeping [AppGraph] strictly a lightweight DI root.
 */
class DeviceOperations(
    private val backgroundScope: CoroutineScope,
    private val settingsStore: AppSettingsStore,
    private val deviceRepository: DeviceRepository,
    private val runtimeRegistry: DeviceRuntimeRegistry,
    private val clipboardBridge: ClipboardBridge,
    private val client: WindSendClient,
    private val discoveryService: LanDiscoveryService,
    private val actionExecutor: DeviceActionExecutor,
    uploadResolver: Lazy<ContentUriUploadResolver>,
    downloadStorageStore: Lazy<DownloadStorageStore>,
    transferCoordinator: Lazy<TransferCoordinator>,
    historyRecorder: Lazy<TransferHistoryRecorder>,
    private val shareShortcuts: ShareShortcutPublisher = ShareShortcutPublisher.NoOp,
    private val awaitTransferEnvironmentReady: suspend (needsNetworkSnapshot: Boolean) -> Unit = {},
    private val onDeviceUpdated: (DeviceProfile) -> Unit = {},
    private val onDeviceDeleted: (String) -> Unit = {},
) {
    // A text request should reach the peer before paying for file engines or history storage.
    private val uploadResolver by uploadResolver
    private val downloadStorageStore by downloadStorageStore
    private val transferCoordinator by transferCoordinator
    private val historyRecorder by historyRecorder

    private val localDeviceName: String
        get() = settingsStore.settings.value.localDeviceName

    suspend fun discoverDevice(): MatchOutcome {
        return discoveryService.discover(localDeviceName = localDeviceName)
    }

    suspend fun pairDeviceAt(endpoint: DeviceEndpoint): MatchOutcome {
        return discoveryService.pairAt(
            endpoint = endpoint,
            localDeviceName = localDeviceName,
        )
    }

    fun createProfileFromMatch(
        outcome: MatchOutcome,
        autoSelect: Boolean,
        customName: String? = null,
        updateExistingDevice: DeviceProfile? = null,
    ): DeviceProfile {
        if (updateExistingDevice != null) {
            val resolvedName = customName?.trim()?.takeIf { it.isNotEmpty() } ?: updateExistingDevice.name
            return updateExistingDevice.copy(
                name = resolvedName,
                ip = outcome.endpoint.host,
                port = outcome.endpoint.port,
                secretKeyHex = outcome.secretKeyHex,
                trustedCertificatePem = outcome.caCertificatePem,
                autoSelect = autoSelect,
            )
        }
        val existingNames = deviceRepository.currentDevices().map { it.name }
        val resolvedName = customName?.trim()?.takeIf { it.isNotEmpty() }
            ?: DeviceNameResolver.nextAvailableName(outcome.deviceName, existingNames)
        return DeviceProfile(
            id = UUID.randomUUID().toString(),
            name = resolvedName,
            ip = outcome.endpoint.host,
            port = outcome.endpoint.port,
            secretKeyHex = outcome.secretKeyHex,
            trustedCertificatePem = outcome.caCertificatePem,
            autoSelect = autoSelect,
        )
    }

    suspend fun saveDevice(profile: DeviceProfile): DeviceProfile {
        val saved = deviceRepository.upsert(profile)
        // Reset cached direct/relay reachability so newly edited host/port/relay settings apply immediately.
        runtimeRegistry.resetDevice(saved.id)
        onDeviceUpdated(saved)
        shareShortcuts.syncDevicesAsync(deviceRepository.currentDevices())
        return saved
    }

    /**
     * Application-scoped fire-and-forget persistence helpers so leaving a screen or closing a
     * dialog immediately after a save/toggle/reorder/delete never cancels disk writes.
     */
    fun saveDeviceAsync(profile: DeviceProfile) {
        backgroundScope.launch {
            saveDevice(profile)
        }
    }

    fun updateDeviceAsync(
        deviceId: String,
        transform: (DeviceProfile) -> DeviceProfile,
    ) {
        backgroundScope.launch {
            val updated = deviceRepository.updateById(deviceId, transform) ?: return@launch
            runtimeRegistry.resetDevice(updated.id)
            onDeviceUpdated(updated)
            shareShortcuts.syncDevicesAsync(deviceRepository.currentDevices())
        }
    }

    suspend fun reorderDevices(orderedIds: List<String>) {
        val reordered = deviceRepository.reorder(orderedIds)
        shareShortcuts.syncDevicesAsync(reordered)
    }

    fun reorderDevicesAsync(orderedIds: List<String>) {
        backgroundScope.launch {
            reorderDevices(orderedIds)
        }
    }

    suspend fun deleteDevice(deviceId: String) {
        onDeviceDeleted(deviceId)
        transferCoordinator.cancelDeviceTransfer(deviceId)
        deviceRepository.delete(deviceId)
        runtimeRegistry.remove(deviceId)
        settingsStore.onDeviceDeleted(deviceId)
        shareShortcuts.syncDevicesAsync(deviceRepository.currentDevices())
    }

    fun deleteDeviceAsync(deviceId: String) {
        backgroundScope.launch {
            deleteDevice(deviceId)
        }
    }

    fun toggleDeviceExpanded(deviceId: String, expanded: Boolean) {
        backgroundScope.launch {
            deviceRepository.updateById(deviceId) { it.copy(unfolded = expanded) }
        }
    }

    suspend fun persistRelayKdfCache(deviceId: String, cache: RelayKdfCache) {
        deviceRepository.updateById(deviceId) { it.withRelayKdfCache(cache) }
    }

    fun scheduleBackgroundLanRediscovery(profile: DeviceProfile) {
        backgroundScope.launch {
            actionExecutor.tryBackgroundRediscovery(
                profile = profile,
                localDeviceName = localDeviceName,
                onIpDiscovered = { stale, newIp ->
                    deviceRepository.updateById(stale.id) { it.withUpdatedIp(newIp) } ?: stale.withUpdatedIp(newIp)
                },
            )
        }
    }

    suspend fun testRelayConnection(
        host: String,
        port: Int,
        secretKey: String?,
        cachedKdf: RelayKdfCache?,
    ): RelayPingResult {
        val endpoint = DeviceEndpoint.create(host, port)
        return client.pingRelay(
            relayEndpoint = endpoint,
            relaySecretKey = secretKey,
            cachedKdf = cachedKdf,
        )
    }

    /**
     * Pushes [draftProfile]'s relay settings to the desktop peer via `setRelayServer`.
     *
     * Temporarily clears `onlyUseRelay` when a direct LAN endpoint exists so initial relay
     * configuration can be pushed over LAN even if the user already toggled "Force relay".
     */
    suspend fun pushRelayConfigToDevice(draftProfile: DeviceProfile) {
        awaitTransferEnvironmentReady(draftProfile.canUseRelay || draftProfile.autoSelect)
        val localName = localDeviceName
        val request = SetRelayServerRequest(
            relayServerAddress = draftProfile.relayServerAddress.trim(),
            relaySecretKey = draftProfile.relaySecretKey,
            enableRelay = draftProfile.enableRelay,
        )
        val pushProfile = if (draftProfile.hasDirectEndpoint) {
            draftProfile.copy(onlyUseRelay = false)
        } else {
            draftProfile
        }
        actionExecutor.execute(
            deviceId = draftProfile.id,
            actionName = "setRelayServer",
            localDeviceName = localName,
            resolveProfile = { pushProfile },
            onIpDiscovered = { profile, newIp ->
                deviceRepository.updateById(profile.id) { it.withUpdatedIp(newIp) }
                profile.withUpdatedIp(newIp)
            },
        ) { target ->
            client.setRelayServer(
                profile = target,
                request = request,
                localDeviceName = localName,
            )
        }
    }

    suspend fun pingDevice(deviceId: String) {
        awaitEnvironmentForDevice(deviceId)
        val localName = localDeviceName
        actionExecutor.execute(
            deviceId = deviceId,
            actionName = "ping",
            localDeviceName = localName,
            resolveProfile = { deviceRepository.findById(deviceId) },
            onIpDiscovered = ::persistDiscoveredIp,
        ) { profile ->
            client.ping(profile = profile, localDeviceName = localName)
        }
    }

    suspend fun copyFromDevice(deviceId: String): CopyActionResult {
        awaitEnvironmentForDevice(deviceId)
        val localName = localDeviceName
        val opId = currentDiagnosticOpId()
        var peerDeviceName = deviceRepository.findById(deviceId)?.name ?: deviceId
        val payload = actionExecutor.execute(
            deviceId = deviceId,
            actionName = "copy",
            localDeviceName = localName,
            resolveProfile = { deviceRepository.findById(deviceId) },
            onIpDiscovered = ::persistDiscoveredIp,
        ) { profile ->
            peerDeviceName = profile.name
            client.copy(profile = profile, localDeviceName = localName)
        }

        return when (payload) {
            is CopyPayload.Text -> {
                // Record to Transfer History even if Android's ~1 MiB Binder limit rejects setPrimaryClip,
                // because HistoryTextSpillStore persists multi-megabyte text safely on disk.
                if (payload.text.isNotEmpty()) {
                    historyRecorder.recordTextAsync(
                        direction = HistoryDirection.INCOMING,
                        peerDeviceId = deviceId,
                        peerDeviceName = peerDeviceName,
                        text = payload.text,
                        diagnosticOpId = opId,
                    )
                }
                val copied = withContext(Dispatchers.Main.immediate) {
                    clipboardBridge.writeText("WindSend", payload.text, opId)
                }
                CopyActionResult.TextCopied(text = payload.text, copiedToClipboard = copied)
            }

            is CopyPayload.Image -> {
                val saved = downloadStorageStore.saveClipboardImage(
                    rawFileName = payload.fileName,
                    pngBytes = payload.pngBytes,
                )
                val copiedToClipboard = runCatching {
                    clipboardBridge.writeImageBytes(
                        fileName = saved.displayName,
                        bytes = payload.pngBytes,
                        mimeType = saved.mimeType,
                    ) != null
                }.getOrDefault(false)
                historyRecorder.recordClipboardImageAsync(
                    direction = HistoryDirection.INCOMING,
                    peerDeviceId = deviceId,
                    peerDeviceName = peerDeviceName,
                    fileName = saved.displayName,
                    sizeBytes = saved.sizeBytes,
                    mimeType = saved.mimeType,
                    locationUri = saved.uri.toString(),
                    uriAccess = HistoryUriAccess.PERSISTENT,
                    diagnosticOpId = opId,
                )
                CopyActionResult.ImageSaved(saved = saved, copiedToClipboard = copiedToClipboard)
            }

            is CopyPayload.Files -> {
                val plan = DownloadPlan.fromServerItems(payload.items)
                transferCoordinator.startDownload(
                    deviceId = deviceId,
                    items = payload.items,
                    emitGlobalCompletionEvent = true,
                    operation = opId?.let { DiagnosticOperationContext(it) },
                )
                CopyActionResult.DownloadStarted(
                    fileCount = plan.totalFiles,
                    directoryCount = plan.directories.size,
                    totalBytes = plan.totalBytes,
                )
            }
        }
    }

    suspend fun sendTextToDevice(deviceId: String, text: String) {
        awaitEnvironmentForDevice(deviceId)
        val localName = localDeviceName
        val opId = currentDiagnosticOpId()
        var peerDeviceName = deviceRepository.findById(deviceId)?.name ?: deviceId
        actionExecutor.execute(
            deviceId = deviceId,
            actionName = "pasteText",
            localDeviceName = localName,
            resolveProfile = { deviceRepository.findById(deviceId) },
            onIpDiscovered = ::persistDiscoveredIp,
        ) { profile ->
            peerDeviceName = profile.name
            client.pasteText(profile = profile, text = text, localDeviceName = localName)
        }
        if (text.isNotEmpty()) {
            historyRecorder.recordTextAsync(
                direction = HistoryDirection.OUTGOING,
                peerDeviceId = deviceId,
                peerDeviceName = peerDeviceName,
                text = text,
                diagnosticOpId = opId,
            )
        }
    }

    /**
     * One-way push from local Android clipboard to [deviceId].
     *
     * Uses `pasteText` for plain text and zero-copy `pasteFile` for clipboard images or file URIs
     * (never `syncClipboard`, which swaps and wastes bandwidth PNG-encoding the desktop clipboard).
     */
    suspend fun pushClipboardToDevice(deviceId: String): PushActionResult {
        val content = withContext(Dispatchers.Main.immediate) {
            clipboardBridge.readContent()
        }
        return when (content) {
            LocalClipboardContent.Empty -> PushActionResult.EmptyClipboard

            is LocalClipboardContent.Text -> {
                sendTextToDevice(deviceId = deviceId, text = content.text)
                PushActionResult.TextPushed(charCount = content.text.length)
            }

            is LocalClipboardContent.Image -> {
                transferCoordinator.startUpload(
                    deviceId = deviceId,
                    resolveBatch = {
                        uploadResolver.resolveClipboardImage(
                            uri = content.uri,
                            mimeType = content.mimeType,
                            transcodeFallback = {
                                clipboardBridge.readImagePayload(content.uri, content.mimeType).bytes
                            },
                        )
                    },
                    startKind = TransferStartKind.CLIPBOARD_IMAGE,
                    emitGlobalCompletionEvent = true,
                    operation = coroutineContext[DiagnosticOperationContext],
                    retainedUriStrings = listOf(content.uri.toString()),
                )
                PushActionResult.TransferStarted(isImage = true, itemCount = 1)
            }

            is LocalClipboardContent.Files -> {
                transferCoordinator.startUpload(
                    deviceId = deviceId,
                    resolveBatch = { uploadResolver.resolveFiles(content.uris) },
                    startKind = TransferStartKind.FILE_UPLOAD,
                    emitGlobalCompletionEvent = true,
                    operation = coroutineContext[DiagnosticOperationContext],
                    retainedUriStrings = content.uris.map { it.toString() },
                )
                PushActionResult.TransferStarted(isImage = false, itemCount = content.uris.size)
            }
        }
    }

    /**
     * Bidirectional clipboard swap (`RouteAction.SYNC_TEXT`) supporting both text and images in
     * either direction.
     */
    suspend fun syncClipboardWithDevice(deviceId: String): SyncActionResult {
        val localContent = withContext(Dispatchers.Main.immediate) {
            clipboardBridge.readContent()
        }
        var sentImageMeta: SentImageHistoryMeta? = null
        val (sentKind, syncInput, sentText) = when (localContent) {
            is LocalClipboardContent.Image -> {
                val encoded = clipboardBridge.readImagePayload(localContent.uri, localContent.mimeType)
                sentImageMeta = SentImageHistoryMeta(
                    fileName = "clipboard_image.${encoded.fileExtension}",
                    mimeType = encoded.mimeType,
                    sizeBytes = encoded.bytes.size.toLong(),
                    locationUri = localContent.uri.toString(),
                )
                Triple(SyncSentKind.IMAGE, SyncClipboardInput.Image(encoded.bytes), null)
            }

            is LocalClipboardContent.Text -> {
                Triple(SyncSentKind.TEXT, SyncClipboardInput.Text(localContent.text), localContent.text)
            }

            LocalClipboardContent.Empty, is LocalClipboardContent.Files -> {
                Triple(SyncSentKind.EMPTY, SyncClipboardInput.Text(""), "")
            }
        }

        awaitEnvironmentForDevice(deviceId)
        val localName = localDeviceName
        val opId = currentDiagnosticOpId()
        var peerDeviceName = deviceRepository.findById(deviceId)?.name ?: deviceId
        val swapped = actionExecutor.execute(
            deviceId = deviceId,
            actionName = "syncClipboard",
            localDeviceName = localName,
            resolveProfile = { deviceRepository.findById(deviceId) },
            onIpDiscovered = ::persistDiscoveredIp,
        ) { profile ->
            peerDeviceName = profile.name
            client.syncClipboard(
                profile = profile,
                input = syncInput,
                localDeviceName = localName,
            )
        }

        if (sentKind == SyncSentKind.TEXT && !sentText.isNullOrEmpty()) {
            historyRecorder.recordTextAsync(
                direction = HistoryDirection.OUTGOING,
                peerDeviceId = deviceId,
                peerDeviceName = peerDeviceName,
                text = sentText,
                diagnosticOpId = opId,
            )
        } else if (sentKind == SyncSentKind.IMAGE && sentImageMeta != null) {
            historyRecorder.recordClipboardImageAsync(
                direction = HistoryDirection.OUTGOING,
                peerDeviceId = deviceId,
                peerDeviceName = peerDeviceName,
                fileName = sentImageMeta.fileName,
                sizeBytes = sentImageMeta.sizeBytes,
                mimeType = sentImageMeta.mimeType,
                locationUri = sentImageMeta.locationUri,
                uriAccess = HistoryUriAccess.TEMPORARY,
                diagnosticOpId = opId,
            )
        }

        return when (swapped) {
            is SyncClipboardPayload.Text -> {
                var copiedToClipboard = true
                if (swapped.text.isNotEmpty() && swapped.text != sentText) {
                    historyRecorder.recordTextAsync(
                        direction = HistoryDirection.INCOMING,
                        peerDeviceId = deviceId,
                        peerDeviceName = peerDeviceName,
                        text = swapped.text,
                        diagnosticOpId = opId,
                    )
                    copiedToClipboard = withContext(Dispatchers.Main.immediate) {
                        clipboardBridge.writeText("WindSend", swapped.text, opId)
                    }
                }
                SyncActionResult.TextReceived(
                    sentKind = sentKind,
                    receivedText = swapped.text,
                    copiedToClipboard = copiedToClipboard,
                )
            }

            is SyncClipboardPayload.Image -> {
                if (swapped.pngBytes.isEmpty()) {
                    SyncActionResult.TextReceived(sentKind = sentKind, receivedText = "")
                } else {
                    val saved = downloadStorageStore.saveClipboardImage(
                        rawFileName = swapped.fileName,
                        pngBytes = swapped.pngBytes,
                    )
                    val copiedToClipboard = runCatching {
                        clipboardBridge.writeImageBytes(
                            fileName = saved.displayName,
                            bytes = swapped.pngBytes,
                            mimeType = saved.mimeType,
                        ) != null
                    }.getOrDefault(false)
                    historyRecorder.recordClipboardImageAsync(
                        direction = HistoryDirection.INCOMING,
                        peerDeviceId = deviceId,
                        peerDeviceName = peerDeviceName,
                        fileName = saved.displayName,
                        sizeBytes = saved.sizeBytes,
                        mimeType = saved.mimeType,
                        locationUri = saved.uri.toString(),
                        uriAccess = HistoryUriAccess.PERSISTENT,
                        diagnosticOpId = opId,
                    )
                    SyncActionResult.ImageReceived(
                        sentKind = sentKind,
                        saved = saved,
                        copiedToClipboard = copiedToClipboard,
                    )
                }
            }
        }
    }

    private suspend fun awaitEnvironmentForDevice(deviceId: String) {
        val devices = deviceRepository.state.awaitSettled()
        check(devices is DeviceStoreState.Ready) { "Paired devices are unavailable" }
        val profile = devices.findById(deviceId) ?: return
        awaitTransferEnvironmentReady(profile.canUseRelay || profile.autoSelect)
    }

    private suspend fun persistDiscoveredIp(profile: DeviceProfile, newIp: String): DeviceProfile {
        return deviceRepository.updateById(profile.id) { it.withUpdatedIp(newIp) } ?: profile.withUpdatedIp(newIp)
    }

    private data class SentImageHistoryMeta(
        val fileName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val locationUri: String,
    )
}
