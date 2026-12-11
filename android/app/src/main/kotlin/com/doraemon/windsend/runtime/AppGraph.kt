package com.doraemon.windsend.runtime

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.widget.Toast
import androidx.core.net.toUri
import com.doraemon.windsend.BuildConfig
import com.doraemon.windsend.R
import com.doraemon.windsend.data.DeviceRepository
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.RollingJsonlSink
import com.doraemon.windsend.io.ContentUriUploadResolver
import com.doraemon.windsend.io.DownloadStorageStore
import com.doraemon.windsend.io.SaveDirectoryConfig
import com.doraemon.windsend.platform.AndroidClipboardBridge
import com.doraemon.windsend.platform.AndroidNetworkMonitor
import com.doraemon.windsend.platform.ClipboardBridge
import com.doraemon.windsend.protocol.client.WindSendClient
import com.doraemon.windsend.protocol.device.DeviceActionExecutor
import com.doraemon.windsend.protocol.device.DeviceRuntimeRegistry
import com.doraemon.windsend.protocol.discovery.LanDiscoveryService
import com.doraemon.windsend.protocol.relay.RelayConnector
import com.doraemon.windsend.protocol.tls.JvmTlsSocketConnector
import com.doraemon.windsend.protocol.transfer.FileDownloader
import com.doraemon.windsend.protocol.transfer.FileUploader
import com.doraemon.windsend.transfer.ActiveTransferState
import com.doraemon.windsend.transfer.TransferCompletionEvent
import com.doraemon.windsend.transfer.TransferCoordinator
import com.doraemon.windsend.transfer.TransferExecutionObserver
import com.doraemon.windsend.transfer.TransferForegroundService
import com.doraemon.windsend.transfer.TransferHandle
import com.doraemon.windsend.transfer.TransferOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class StartupMetrics(
    val firstFrameMillis: Long? = null,
)

/**
 * Lightweight composition root created in `Application.onCreate()`.
 *
 * All disk I/O and ConnectivityManager registration stay strictly off the main thread so cold
 * start to first frame remains unobstructed. Feature logic lives in [AppSettingsStore],
 * [DeviceOperations], and [TransferCoordinator].
 */
class AppGraph(
    private val applicationContext: Context,
    private val appCreateMonotonicNanos: Long,
) {
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val firstFrameRecorded = AtomicBoolean(false)

    private val diagnosticsDir = File(applicationContext.filesDir, DIAGNOSTICS_DIR)
    private val exportDir = File(applicationContext.cacheDir, DIAGNOSTICS_EXPORT_DIR)
    private val spoolDir = File(applicationContext.cacheDir, TRANSFER_SPOOL_DIR)
    private val devicesFile = File(applicationContext.filesDir, DEVICES_FILE)

    val diagnostics: DiagnosticRecorder = DiagnosticRecorder(
        fileSink = RollingJsonlSink(directory = diagnosticsDir),
        initialMinLevel = if (BuildConfig.DEBUG) DiagnosticLevel.DEBUG else DiagnosticLevel.INFO,
    )

    val settingsStore: AppSettingsStore = AppSettingsStore(
        applicationContext = applicationContext,
        backgroundScope = backgroundScope,
        diagnostics = diagnostics,
    )
    val settings: StateFlow<AppUiSettings> = settingsStore.settings

    private val _startupMetrics = MutableStateFlow(StartupMetrics())
    val startupMetrics: StateFlow<StartupMetrics> = _startupMetrics.asStateFlow()

    val deviceRepository: DeviceRepository = DeviceRepository(
        storageFile = devicesFile,
        diagnostics = diagnostics,
    )
    val deviceStoreState: StateFlow<DeviceStoreState> = deviceRepository.state

    val clipboardBridge: ClipboardBridge = AndroidClipboardBridge(applicationContext)
    val networkMonitor: AndroidNetworkMonitor = AndroidNetworkMonitor(applicationContext, diagnostics)
    val runtimeRegistry: DeviceRuntimeRegistry = DeviceRuntimeRegistry()
    val tlsConnector: JvmTlsSocketConnector = JvmTlsSocketConnector()
    val relayConnector: RelayConnector = RelayConnector(
        tlsUpgrader = tlsConnector,
        diagnostics = diagnostics,
    )
    val client: WindSendClient = WindSendClient(
        connectionFactory = tlsConnector,
        diagnostics = diagnostics,
        relayConnector = relayConnector,
        runtimeRegistry = runtimeRegistry,
        networkEnvironment = networkMonitor,
        onRelayKdfCacheUpdated = { profile, cache ->
            deviceRepository.updateById(profile.id) { it.withRelayKdfCache(cache) }
        },
        onDirectFallbackToRelay = { profile ->
            deviceOperations.scheduleBackgroundLanRediscovery(profile)
        },
    )
    val discoveryService: LanDiscoveryService = LanDiscoveryService(
        client = client,
        diagnostics = diagnostics,
    )
    val actionExecutor: DeviceActionExecutor = DeviceActionExecutor(
        discoveryService = discoveryService,
        runtimeRegistry = runtimeRegistry,
        diagnostics = diagnostics,
        networkEnvironment = networkMonitor,
    )
    val uploadResolver: ContentUriUploadResolver = ContentUriUploadResolver(
        context = applicationContext,
        spoolRootDir = spoolDir,
        diagnostics = diagnostics,
    )
    val downloadStorageStore: DownloadStorageStore = DownloadStorageStore(
        context = applicationContext,
        diagnostics = diagnostics,
        configProvider = {
            val current = settings.value
            SaveDirectoryConfig(
                fileTreeUri = current.fileSaveTreeUri,
                imageTreeUri = current.imageSaveTreeUri,
            )
        },
    )
    val fileUploader: FileUploader = FileUploader(diagnostics = diagnostics)
    val fileDownloader: FileDownloader = FileDownloader(diagnostics = diagnostics)
    val transferCoordinator: TransferCoordinator = TransferCoordinator(
        scope = backgroundScope,
        actionExecutor = actionExecutor,
        uploader = fileUploader,
        downloader = fileDownloader,
        destinationFactoryProvider = downloadStorageStore::createBatchDestinationFactory,
        resolveProfile = { deviceId -> deviceRepository.findById(deviceId) },
        onIpDiscovered = { profile, newIp ->
            deviceRepository.updateById(profile.id) { it.withUpdatedIp(newIp) } ?: profile.withUpdatedIp(newIp)
        },
        localDeviceNameProvider = { settings.value.localDeviceName },
        connectorFactory = { profile, localName, preferDirectFirst ->
            client.sessionConnector(
                profile = profile,
                localDeviceName = localName,
                preferDirectFirst = preferDirectFirst,
            )
        },
        onSingleImageDownloaded = { saved ->
            if (saved.sizeBytes > ClipboardBridge.DEFAULT_MAX_CLIPBOARD_MIRROR_BYTES) {
                false
            } else {
                clipboardBridge.writeImageFromUri(
                    sourceUri = saved.locationUri.toUri(),
                    fileName = saved.displayName,
                    mimeType = saved.mimeType,
                ) != null
            }
        },
        executionObserver = TransferExecutionObserver { hasActive ->
            TransferForegroundService.syncRunningState(applicationContext, hasActive)
        },
    )
    val deviceOperations: DeviceOperations = DeviceOperations(
        backgroundScope = backgroundScope,
        settingsStore = settingsStore,
        deviceRepository = deviceRepository,
        runtimeRegistry = runtimeRegistry,
        clipboardBridge = clipboardBridge,
        client = client,
        discoveryService = discoveryService,
        actionExecutor = actionExecutor,
        uploadResolver = uploadResolver,
        downloadStorageStore = downloadStorageStore,
        transferCoordinator = transferCoordinator,
    )

    val activeTransfers: StateFlow<Map<String, ActiveTransferState>> = transferCoordinator.activeTransfers
    val transferCompletions: SharedFlow<TransferCompletionEvent> = transferCoordinator.completionEvents

    init {
        settingsStore.hydrateAsync()
        backgroundScope.launch {
            networkMonitor.registerAsync()
            deviceRepository.hydrate()
        }
    }

    fun recordFirstFrameDrawn() {
        if (!firstFrameRecorded.compareAndSet(false, true)) return
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(
            (SystemClock.elapsedRealtimeNanos() - appCreateMonotonicNanos).coerceAtLeast(0L),
        )
        _startupMetrics.value = StartupMetrics(firstFrameMillis = elapsedMs)
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.STARTUP,
            event = "first_frame.drawn",
            durationMs = elapsedMs,
            fields = mapOf(
                "sdkInt" to Build.VERSION.SDK_INT.toString(),
                "model" to Build.MODEL,
            ),
        )
    }

    fun startFileUpload(
        deviceId: String,
        uris: List<Uri>,
        emitGlobalCompletionEvent: Boolean = true,
    ): TransferHandle {
        return transferCoordinator.startUpload(
            deviceId = deviceId,
            resolveBatch = { uploadResolver.resolveFiles(uris) },
            emitGlobalCompletionEvent = emitGlobalCompletionEvent,
        )
    }

    fun startFolderUpload(
        deviceId: String,
        treeUri: Uri,
        emitGlobalCompletionEvent: Boolean = true,
    ): TransferHandle {
        return transferCoordinator.startUpload(
            deviceId = deviceId,
            resolveBatch = { uploadResolver.resolveFolder(treeUri) },
            emitGlobalCompletionEvent = emitGlobalCompletionEvent,
        )
    }

    /**
     * Watches a share upload handed off to background from `ShareReceiverActivity` so completion
     * still delivers a concise Toast and companion text even after the share sheet finishes.
     */
    fun trackBackgroundShareUpload(
        handle: TransferHandle,
        deviceId: String,
        deviceName: String,
        companionText: String?,
    ) {
        backgroundScope.launch {
            when (val outcome = handle.awaitOutcome()) {
                is TransferOutcome.Success -> {
                    if (!companionText.isNullOrBlank()) {
                        runCatching { deviceOperations.sendTextToDevice(deviceId, companionText) }
                    }
                    withContext(Dispatchers.Main.immediate) {
                        Toast.makeText(
                            applicationContext,
                            applicationContext.getString(R.string.share_sent_to, deviceName),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }

                is TransferOutcome.Failed -> {
                    withContext(Dispatchers.Main.immediate) {
                        Toast.makeText(
                            applicationContext,
                            applicationContext.getString(R.string.share_failed_toast, deviceName, outcome.errorMessage),
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }

                is TransferOutcome.Cancelled -> Unit
            }
        }
    }

    fun cancelDeviceTransfer(deviceId: String) = transferCoordinator.cancelDeviceTransfer(deviceId)

    fun cancelAllTransfers() = transferCoordinator.cancelAllTransfers()

    suspend fun exportDiagnosticBundle(): File = withContext(Dispatchers.IO) {
        val fileName = "windsend-diagnostics-${System.currentTimeMillis()}.txt"
        val target = File(exportDir, fileName)
        diagnostics.writeExportBundle(
            targetFile = target,
            metadata = mapOf(
                "applicationId" to BuildConfig.APPLICATION_ID,
                "versionName" to BuildConfig.VERSION_NAME,
                "versionCode" to BuildConfig.VERSION_CODE.toString(),
                "androidSdk" to Build.VERSION.SDK_INT.toString(),
                "deviceModel" to "${Build.MANUFACTURER} ${Build.MODEL}",
                "firstFrameMs" to (_startupMetrics.value.firstFrameMillis?.toString() ?: "pending"),
                "configuredDevices" to deviceRepository.currentDevices().size.toString(),
            ),
        )
    }

    companion object {
        private const val DEVICES_FILE = "devices.json"
        private const val DIAGNOSTICS_DIR = "diagnostics"
        private const val DIAGNOSTICS_EXPORT_DIR = "diagnostics-export"
        private const val TRANSFER_SPOOL_DIR = "transfer-spool"
    }
}
