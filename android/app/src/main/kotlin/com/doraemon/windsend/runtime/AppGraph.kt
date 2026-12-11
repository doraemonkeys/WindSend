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
import com.doraemon.windsend.history.HistoryRetentionPolicy
import com.doraemon.windsend.history.HistoryTextSpillStore
import com.doraemon.windsend.history.HistoryUriAccess
import com.doraemon.windsend.history.SqliteTransferHistoryStore
import com.doraemon.windsend.history.TransferHistoryRepository
import com.doraemon.windsend.io.ContentUriUploadResolver
import com.doraemon.windsend.io.DownloadStorageStore
import com.doraemon.windsend.io.SaveDirectoryConfig
import com.doraemon.windsend.platform.AndroidClipboardBridge
import com.doraemon.windsend.platform.AndroidNetworkMonitor
import com.doraemon.windsend.platform.ClipboardBridge
import com.doraemon.windsend.platform.ProcessForegroundTracker
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.client.WindSendClient
import com.doraemon.windsend.protocol.device.DeviceActionExecutor
import com.doraemon.windsend.protocol.device.DeviceRuntimeRegistry
import com.doraemon.windsend.protocol.discovery.LanDiscoveryService
import com.doraemon.windsend.protocol.relay.RelayConnector
import com.doraemon.windsend.protocol.tls.JvmTlsSocketConnector
import com.doraemon.windsend.protocol.transfer.FileDownloader
import com.doraemon.windsend.protocol.transfer.FileUploader
import com.doraemon.windsend.share.AndroidShareShortcutPublisher
import com.doraemon.windsend.share.ShareShortcutPublisher
import com.doraemon.windsend.sync.ClipboardSyncController
import com.doraemon.windsend.sync.ClipboardSyncStore
import com.doraemon.windsend.transfer.ActiveTransferState
import com.doraemon.windsend.transfer.TransferCompletionEvent
import com.doraemon.windsend.transfer.TransferCompletionRouter
import com.doraemon.windsend.transfer.TransferCoordinator
import com.doraemon.windsend.transfer.TransferForegroundController
import com.doraemon.windsend.transfer.TransferForegroundService
import com.doraemon.windsend.transfer.TransferHandle
import com.doraemon.windsend.transfer.TransferNotificationManager
import com.doraemon.windsend.transfer.TransferOutcome
import com.doraemon.windsend.transfer.TransferStartKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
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
 * Cold-start contract:
 * - Only UI hydration essentials ([diagnostics], [settingsStore], [deviceRepository],
 *   [networkMonitor], and lightweight transfer state holders) are instantiated eagerly.
 * - Heavy protocol, TLS, crypto, storage, and transfer engines initialize lazily off the
 *   cold-start critical path so Frame 1 never pays unnecessary classloading or `SecureRandom` setup.
 */
class AppGraph(
    private val applicationContext: Context,
    private val appCreateMonotonicNanos: Long,
    val foregroundTracker: ProcessForegroundTracker,
) {
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val firstFrameRecorded = AtomicBoolean(false)
    private val startupReady = CompletableDeferred<Unit>()

    private val diagnosticsDir = File(applicationContext.filesDir, DIAGNOSTICS_DIR)
    private val exportDir = File(applicationContext.cacheDir, DIAGNOSTICS_EXPORT_DIR)
    private val spoolDir = File(applicationContext.cacheDir, TRANSFER_SPOOL_DIR)
    private val historyPayloadsDir = File(applicationContext.filesDir, HISTORY_PAYLOADS_DIR)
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

    val networkMonitor: AndroidNetworkMonitor = AndroidNetworkMonitor(applicationContext, diagnostics)

    private val activeTransfersStore = MutableStateFlow<Map<String, ActiveTransferState>>(emptyMap())
    val activeTransfers: StateFlow<Map<String, ActiveTransferState>> = activeTransfersStore.asStateFlow()

    val transferForegroundController: TransferForegroundController = TransferForegroundController(
        scope = backgroundScope,
        foregroundState = foregroundTracker,
        diagnostics = diagnostics,
        startForegroundService = {
            TransferForegroundService.syncRunningState(applicationContext, hasActiveTransfers = true)
        },
        stopForegroundService = {
            TransferForegroundService.syncRunningState(applicationContext, hasActiveTransfers = false)
        },
    )
    val transferCompletionRouter: TransferCompletionRouter = TransferCompletionRouter(
        isMainActivityResumed = { foregroundTracker.isMainActivityResumed },
        postBackgroundNotification = { outcome ->
            val current = settings.value
            TransferNotificationManager.postCompletionNotification(
                context = applicationContext,
                outcome = outcome,
                fileSaveTreeUri = current.fileSaveTreeUri,
                imageSaveTreeUri = current.imageSaveTreeUri,
            )
        },
    )
    val pendingForegroundTransferCompletions: StateFlow<List<TransferCompletionEvent>> =
        transferCompletionRouter.pendingForegroundEvents

    val clipboardBridge: ClipboardBridge by lazy { AndroidClipboardBridge(applicationContext) }
    val runtimeRegistry: DeviceRuntimeRegistry by lazy { DeviceRuntimeRegistry() }
    val tlsConnector: JvmTlsSocketConnector by lazy { JvmTlsSocketConnector() }
    val relayConnector: RelayConnector by lazy {
        RelayConnector(
            tlsUpgrader = tlsConnector,
            diagnostics = diagnostics,
        )
    }
    val client: WindSendClient by lazy {
        WindSendClient(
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
    }
    val discoveryService: LanDiscoveryService by lazy {
        LanDiscoveryService(
            client = client,
            diagnostics = diagnostics,
        )
    }
    val actionExecutor: DeviceActionExecutor by lazy {
        DeviceActionExecutor(
            discoveryService = discoveryService,
            runtimeRegistry = runtimeRegistry,
            diagnostics = diagnostics,
            networkEnvironment = networkMonitor,
        )
    }
    val uploadResolver: ContentUriUploadResolver by lazy {
        ContentUriUploadResolver(
            context = applicationContext,
            spoolRootDir = spoolDir,
            diagnostics = diagnostics,
        )
    }
    val downloadStorageStore: DownloadStorageStore by lazy {
        DownloadStorageStore(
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
    }
    val fileUploader: FileUploader by lazy { FileUploader(diagnostics = diagnostics) }
    val fileDownloader: FileDownloader by lazy { FileDownloader(diagnostics = diagnostics) }
    val shareShortcuts: ShareShortcutPublisher by lazy {
        AndroidShareShortcutPublisher(
            context = applicationContext,
            scope = backgroundScope,
            diagnostics = diagnostics,
        )
    }
    val transferHistory: TransferHistoryRepository by lazy {
        TransferHistoryRepository(
            store = SqliteTransferHistoryStore(
                context = applicationContext,
                diagnostics = diagnostics,
            ),
            spillStore = HistoryTextSpillStore(
                spillDir = historyPayloadsDir,
            ),
            scope = backgroundScope,
            retentionPolicyProvider = {
                val current = settings.value
                HistoryRetentionPolicy(
                    maxDays = current.historyMaxDays,
                    maxCount = current.historyMaxCount,
                )
            },
            diagnostics = diagnostics,
        )
    }
    private val transferCoordinatorDelegate = lazy {
        TransferCoordinator(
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
            awaitEnvironmentReady = { profile ->
                awaitTransferEnvironmentReady(needsNetworkSnapshot = profile.canUseRelay || profile.autoSelect)
            },
            executionObserver = transferForegroundController,
            diagnostics = diagnostics,
            onCompletionEvent = transferCompletionRouter::route,
            historyRecorder = transferHistory,
            activeTransfersStore = activeTransfersStore,
        )
    }
    val transferCoordinator: TransferCoordinator by transferCoordinatorDelegate
    private val clipboardSyncStoreDelegate = lazy {
        ClipboardSyncStore(
            scope = backgroundScope,
            clipboardBridge = clipboardBridge,
            client = client,
            actionExecutor = actionExecutor,
            resolveDevice = { deviceId -> deviceRepository.findById(deviceId) },
            onIpDiscovered = { profile, newIp ->
                deviceRepository.updateById(profile.id) { it.withUpdatedIp(newIp) } ?: profile.withUpdatedIp(newIp)
            },
            localDeviceNameProvider = { settings.value.localDeviceName },
            awaitTransferEnvironmentReady = ::awaitTransferEnvironmentReady,
            saveImageHandler = { fileName, pngBytes ->
                downloadStorageStore.saveClipboardImage(
                    rawFileName = fileName,
                    pngBytes = pngBytes,
                )
            },
            historyRecorder = transferHistory,
            diagnostics = diagnostics,
        )
    }
    val clipboardSyncStore: ClipboardSyncStore by clipboardSyncStoreDelegate
    val deviceOperations: DeviceOperations by lazy {
        DeviceOperations(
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
            shareShortcuts = shareShortcuts,
            historyRecorder = transferHistory,
            awaitTransferEnvironmentReady = ::awaitTransferEnvironmentReady,
            onDeviceUpdated = { updated ->
                if (clipboardSyncStoreDelegate.isInitialized()) {
                    clipboardSyncStore.updateDeviceIfActive(updated)
                }
            },
            onDeviceDeleted = { deviceId ->
                if (clipboardSyncStoreDelegate.isInitialized()) {
                    clipboardSyncStore.closeForDevice(deviceId)
                }
            },
        )
    }
    val lanPrewarmCoordinator: LanPrewarmCoordinator by lazy {
        LanPrewarmCoordinator(
            scope = backgroundScope,
            diagnostics = diagnostics,
            networkEnvironment = networkMonitor,
            runtimeRegistry = runtimeRegistry,
            isAppForeground = { foregroundTracker.isAnyActivityForeground },
            isTransferActive = { activeTransfers.value.isNotEmpty() },
            resolvePrimaryDevice = {
                val devices = deviceRepository.currentDevices()
                settings.value.resolvePullSyncTarget(devices) ?: devices.firstOrNull()
            },
            directPing = { profile, endpoint, timeoutMs ->
                client.ping(
                    profile = profile,
                    localDeviceName = settings.value.localDeviceName,
                    endpointOverride = endpoint,
                    timeoutMs = timeoutMs,
                    emitDiagnostics = false,
                )
            },
            backgroundRediscover = { profile ->
                actionExecutor.tryBackgroundRediscovery(
                    profile = profile,
                    localDeviceName = settings.value.localDeviceName,
                    onIpDiscovered = { stale, newIp ->
                        deviceRepository.updateById(stale.id) { it.withUpdatedIp(newIp) } ?: stale.withUpdatedIp(newIp)
                    },
                )
            },
        )
    }

    init {
        // Hydrate devices.json concurrently on its own coroutine so Home cards and cold
        // ShareReceiverActivity never wait behind SharedPreferences XML reads or ConnectivityManager
        // Binder IPCs.
        val devicesHydration = backgroundScope.launch {
            deviceRepository.hydrate()
        }
        val settingsHydration = backgroundScope.launch {
            settingsStore.hydrate()
        }
        val networkRegistration = backgroundScope.launch {
            networkMonitor.registerAsync()
        }
        backgroundScope.launch {
            devicesHydration.join()
            settingsHydration.join()
            networkRegistration.join()
            startupReady.complete(Unit)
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
        backgroundScope.launch {
            startupReady.await()
            shareShortcuts.syncDevicesAsync(deviceRepository.currentDevices())
            uploadResolver.cleanupOrphanedSpoolFiles()
            cleanupStaleDiagnosticExports()
            lanPrewarmCoordinator.triggerIfEligible(reason = "first_frame")
        }
    }

    val isUiHydrated: Boolean
        get() = settingsStore.isHydrated && deviceRepository.isHydrated

    /**
     * Suspends strictly on local UI hydration (settings + paired devices JSON), never waiting on
     * ConnectivityManager registration, so the bounded cold-start splash gate never blocks on IPC.
     */
    suspend fun awaitUiHydrated() {
        settingsStore.awaitHydrated()
        deviceRepository.awaitHydrated()
    }

    /**
     * Ensures settings (custom localDeviceName / save directories) and, when routing may consult
     * LAN transport availability, the initial network snapshot have hydrated before dialing.
     * Warm processes hit a completed deferred with zero suspension overhead.
     */
    suspend fun awaitTransferEnvironmentReady(needsNetworkSnapshot: Boolean) {
        settingsStore.awaitHydrated()
        if (needsNetworkSnapshot) {
            networkMonitor.awaitInitialSnapshot()
        }
    }

    fun onMainForegroundResumed() {
        if (!firstFrameRecorded.get()) return
        backgroundScope.launch {
            startupReady.await()
            lanPrewarmCoordinator.triggerIfEligible(reason = "resume")
        }
    }

    fun acknowledgeForegroundTransferCompletion(transferId: String) {
        transferCompletionRouter.acknowledge(transferId)
    }

    fun startFileUpload(
        deviceId: String,
        uris: List<Uri>,
        emitGlobalCompletionEvent: Boolean = true,
        opId: String? = null,
        uriAccess: HistoryUriAccess = HistoryUriAccess.TEMPORARY,
    ): TransferHandle {
        return transferCoordinator.startUpload(
            deviceId = deviceId,
            resolveBatch = { uploadResolver.resolveFiles(uris = uris, uriAccess = uriAccess) },
            startKind = TransferStartKind.FILE_UPLOAD,
            emitGlobalCompletionEvent = emitGlobalCompletionEvent,
            opId = opId,
        )
    }

    fun startFolderUpload(
        deviceId: String,
        treeUri: Uri,
        emitGlobalCompletionEvent: Boolean = true,
        opId: String? = null,
    ): TransferHandle {
        return transferCoordinator.startUpload(
            deviceId = deviceId,
            resolveBatch = { uploadResolver.resolveFolder(treeUri) },
            startKind = TransferStartKind.FOLDER_UPLOAD,
            emitGlobalCompletionEvent = emitGlobalCompletionEvent,
            opId = opId,
        )
    }

    /**
     * Watches a share upload handed off to background from `ShareReceiverActivity` so completion
     * delivers companion text plus a completion notification (falling back to a concise Toast when
     * notifications are disabled).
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
                    val current = settings.value
                    val notified = TransferNotificationManager.postCompletionNotification(
                        context = applicationContext,
                        outcome = outcome,
                        fileSaveTreeUri = current.fileSaveTreeUri,
                        imageSaveTreeUri = current.imageSaveTreeUri,
                    )
                    diagnostics.record(
                        level = DiagnosticLevel.INFO,
                        stage = DiagnosticStage.SHARE,
                        event = "share.background_handoff.complete",
                        opId = outcome.diagnosticOpId,
                        deviceId = deviceId,
                        fields = mapOf(
                            "notified" to notified.toString(),
                            "hadCompanionText" to (!companionText.isNullOrBlank()).toString(),
                        ),
                    )
                    if (!notified) {
                        withContext(Dispatchers.Main.immediate) {
                            Toast.makeText(
                                applicationContext,
                                applicationContext.getString(R.string.share_sent_to, deviceName),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }
                }

                is TransferOutcome.Failed -> {
                    val current = settings.value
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
                        withContext(Dispatchers.Main.immediate) {
                            Toast.makeText(
                                applicationContext,
                                applicationContext.getString(R.string.share_failed_toast, deviceName, localizedError),
                                Toast.LENGTH_LONG,
                            ).show()
                        }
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

    fun cancelDeviceTransfer(deviceId: String) {
        if (transferCoordinatorDelegate.isInitialized()) {
            transferCoordinator.cancelDeviceTransfer(deviceId)
        }
    }

    fun cancelAllTransfers() {
        if (transferCoordinatorDelegate.isInitialized()) {
            transferCoordinator.cancelAllTransfers()
        }
    }

    fun acquireClipboardSync(deviceId: String): ClipboardSyncController? {
        return clipboardSyncStore.acquire(deviceId)
    }

    fun releaseClipboardSync(deviceId: String) {
        if (clipboardSyncStoreDelegate.isInitialized()) {
            clipboardSyncStore.release(deviceId)
        }
    }

    suspend fun exportDiagnosticBundle(): File = withContext(Dispatchers.IO) {
        val fileName = "$DIAGNOSTICS_EXPORT_PREFIX${System.currentTimeMillis()}$DIAGNOSTICS_EXPORT_SUFFIX"
        val target = File(exportDir, fileName)
        val written = diagnostics.writeExportBundle(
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
        val removed = pruneDiagnosticExports(exportDir = exportDir, keepFile = written)
        if (removed > 0) {
            diagnostics.record(
                level = DiagnosticLevel.DEBUG,
                stage = DiagnosticStage.STORAGE,
                event = "diagnostics.export.pruned",
                fields = mapOf("removedCount" to removed.toString()),
            )
        }
        written
    }

    private fun cleanupStaleDiagnosticExports() {
        val removed = pruneDiagnosticExports(
            exportDir = exportDir,
            keepFile = null,
            maxRetainedFiles = MAX_EXPORT_BUNDLE_FILES,
            nowEpochMs = System.currentTimeMillis(),
            maxAgeMs = DIAGNOSTICS_EXPORT_MAX_AGE_MS,
        )
        if (removed > 0) {
            diagnostics.record(
                level = DiagnosticLevel.DEBUG,
                stage = DiagnosticStage.STORAGE,
                event = "diagnostics.export.stale_cleaned",
                fields = mapOf("removedCount" to removed.toString()),
            )
        }
    }

    companion object {
        private const val DEVICES_FILE = "devices.json"
        private const val DIAGNOSTICS_DIR = "diagnostics"
        private const val DIAGNOSTICS_EXPORT_DIR = "diagnostics-export"
        private const val TRANSFER_SPOOL_DIR = "transfer-spool"
        private const val HISTORY_PAYLOADS_DIR = "history-payloads"
        internal const val DIAGNOSTICS_EXPORT_PREFIX = "windsend-diagnostics-"
        internal const val DIAGNOSTICS_EXPORT_SUFFIX = ".txt"
        internal const val MAX_EXPORT_BUNDLE_FILES = 3
        internal const val DIAGNOSTICS_EXPORT_MAX_AGE_MS = 24L * 60L * 60L * 1000L

        /**
         * Keeps `cacheDir/diagnostics-export/` bounded to [maxRetainedFiles] newest bundles (and
         * optionally drops bundles older than [maxAgeMs]) while always preserving [keepFile] so an
         * active share-sheet URI remains readable.
         */
        internal fun pruneDiagnosticExports(
            exportDir: File,
            keepFile: File?,
            maxRetainedFiles: Int = MAX_EXPORT_BUNDLE_FILES,
            nowEpochMs: Long? = null,
            maxAgeMs: Long? = null,
        ): Int {
            val candidates = exportDir.listFiles()?.filter { file ->
                file.isFile &&
                    file.name.startsWith(DIAGNOSTICS_EXPORT_PREFIX) &&
                    file.name.endsWith(DIAGNOSTICS_EXPORT_SUFFIX)
            } ?: return 0

            val keepPath = keepFile?.absolutePath
            val ordered = candidates.sortedWith(
                compareByDescending<File> { it.lastModified() }.thenByDescending { it.name },
            )
            var retained = 0
            var removed = 0
            for (file in ordered) {
                val isKeepTarget = keepPath != null && file.absolutePath == keepPath
                val isExpired = nowEpochMs != null &&
                    maxAgeMs != null &&
                    (nowEpochMs - file.lastModified()) > maxAgeMs
                val keep = isKeepTarget || (!isExpired && retained < maxRetainedFiles)
                if (keep) {
                    retained++
                } else if (runCatching { file.delete() }.getOrDefault(false)) {
                    removed++
                }
            }
            return removed
        }
    }
}
