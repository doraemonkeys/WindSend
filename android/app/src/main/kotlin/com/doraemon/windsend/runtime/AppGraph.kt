package com.doraemon.windsend.runtime

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import com.doraemon.windsend.BuildConfig
import com.doraemon.windsend.data.DeviceRepository
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.data.awaitSettled
import com.doraemon.windsend.diagnostics.CrashDiagnosticHandler
import com.doraemon.windsend.diagnostics.CrashMarker
import com.doraemon.windsend.diagnostics.CrashMarkerStore
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticEvent
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticRedactor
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
import com.doraemon.windsend.platform.AppLanguage
import com.doraemon.windsend.platform.AppLocaleManager
import com.doraemon.windsend.platform.NetworkRouting
import com.doraemon.windsend.platform.ProcessForegroundTracker
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.protocol.client.WindSendClient
import com.doraemon.windsend.protocol.device.DeviceActionExecutor
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.device.DeviceRuntimeRegistry
import com.doraemon.windsend.protocol.discovery.LanDiscoveryService
import com.doraemon.windsend.protocol.discovery.NioLanTcpProber
import com.doraemon.windsend.protocol.relay.RelayConnector
import com.doraemon.windsend.protocol.tls.JvmTlsSocketConnector
import com.doraemon.windsend.protocol.transfer.FileDownloader
import com.doraemon.windsend.protocol.transfer.FileUploader
import com.doraemon.windsend.protocol.transport.TcpDialer
import com.doraemon.windsend.protocol.transport.TcpRoutes
import com.doraemon.windsend.share.AndroidShareShortcutPublisher
import com.doraemon.windsend.share.BackgroundShareTracker
import com.doraemon.windsend.share.ShareShortcutPublisher
import com.doraemon.windsend.sync.ClipboardSyncController
import com.doraemon.windsend.sync.ClipboardSyncStore
import com.doraemon.windsend.transfer.ActiveTransferRegistry
import com.doraemon.windsend.transfer.ActiveTransferState
import com.doraemon.windsend.transfer.TransferCoordinator
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.transfer.TransferForegroundController
import com.doraemon.windsend.transfer.TransferForegroundService
import com.doraemon.windsend.transfer.TransferHandle
import com.doraemon.windsend.transfer.TransferId
import com.doraemon.windsend.transfer.TransferNotificationManager
import com.doraemon.windsend.transfer.TransferPhase
import com.doraemon.windsend.transfer.TransferStartKind
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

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
    appCreateMonotonicMs: Long,
    val foregroundTracker: ProcessForegroundTracker,
) {
    private val firstFrameRecorded = AtomicBoolean(false)
    private val startupReady = CompletableDeferred<Unit>()

    private val diagnosticsDir = File(applicationContext.filesDir, DIAGNOSTICS_DIR)
    private val exportDir = File(applicationContext.cacheDir, DIAGNOSTICS_EXPORT_DIR)
    private val spoolDir = File(applicationContext.cacheDir, TRANSFER_SPOOL_DIR)
    private val historyPayloadsDir = File(applicationContext.filesDir, HISTORY_PAYLOADS_DIR)
    private val devicesFile = File(applicationContext.filesDir, DEVICES_FILE)

    val crashMarkerStore: CrashMarkerStore = CrashMarkerStore(
        markerFile = File(diagnosticsDir, CRASH_MARKER_FILE),
    )

    val diagnostics: DiagnosticRecorder = DiagnosticRecorder(
        fileSink = RollingJsonlSink(directory = diagnosticsDir),
        initialMinLevel = if (BuildConfig.DEBUG) DiagnosticLevel.DEBUG else DiagnosticLevel.INFO,
        onCleared = crashMarkerStore::clear,
    )

    // Guard fire-and-forget background coroutines so non-fatal exceptions record structured
    // diagnostics instead of terminating the whole app via Thread.defaultUncaughtExceptionHandler.
    private val backgroundExceptionHandler = CoroutineExceptionHandler { context, throwable ->
        if (throwable is VirtualMachineError || throwable is LinkageError) {
            Thread.getDefaultUncaughtExceptionHandler()
                ?.uncaughtException(Thread.currentThread(), throwable)
            return@CoroutineExceptionHandler
        }
        val rootCause = CrashDiagnosticHandler.findRootCause(throwable)
        val fields = LinkedHashMap<String, String>(6).apply {
            put("threadName", Thread.currentThread().name)
            put("exceptionType", throwable::class.java.name)
            put("exceptionMessage", throwable.message ?: "no message")
            if (rootCause !== throwable) {
                put("rootCauseType", rootCause::class.java.name)
                put("rootCauseMessage", rootCause.message ?: "no message")
            }
            put(
                DiagnosticRedactor.STACK_TRACE_FIELD_KEY,
                CrashDiagnosticHandler.formatBoundedStackTrace(throwable),
            )
        }
        diagnostics.record(
            level = DiagnosticLevel.ERROR,
            stage = DiagnosticStage.CRASH,
            event = "app.background_coroutine_failed",
            opId = context[DiagnosticOperationContext]?.opId,
            errorKind = DiagnosticErrorKind.UNKNOWN,
            fields = fields,
        )
    }
    private val backgroundScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + backgroundExceptionHandler,
    )

    // A shortcut may leave while the peer is still deciding between text and files.
    // Its main-thread continuation must outlive the window after a background handoff.
    internal val shortcutScope = CoroutineScope(backgroundScope.coroutineContext + Dispatchers.Main.immediate)

    private val _pendingCrashNotice = MutableStateFlow<CrashMarker?>(null)
    val pendingCrashNotice: StateFlow<CrashMarker?> = _pendingCrashNotice.asStateFlow()

    private val routing = NetworkRouting(diagnostics)
    private val networkMonitor = AndroidNetworkMonitor(applicationContext, diagnostics, routing, backgroundScope)
    val settingsStore: AppSettingsStore = AppSettingsStore(
        applicationContext = applicationContext,
        backgroundScope = backgroundScope,
        diagnostics = diagnostics,
        onHistoryRetentionTightened = ::scheduleHistoryRetentionCleanupAsync,
        onVpnRoutingChanged = routing::updatePolicy,
    )
    val settings: StateFlow<AppUiSettings> = settingsStore.settings

    internal val launches = ActivityLaunchTracker(diagnostics, appCreateMonotonicMs, SystemClock::elapsedRealtime)
    val startupMetrics = launches.metrics

    val deviceRepository: DeviceRepository = DeviceRepository(
        storageFile = devicesFile,
        diagnostics = diagnostics,
    )
    val deviceStoreState: StateFlow<DeviceStoreState> = deviceRepository.state

    internal val transferRegistry = ActiveTransferRegistry()
    val activeTransfers = transferRegistry.activeTransfers

    val transferForegroundController: TransferForegroundController = TransferForegroundController(
        scope = backgroundScope,
        foregroundState = foregroundTracker,
        diagnostics = diagnostics,
        startForegroundService = { sessionId, candidates ->
            TransferForegroundService.requestStart(applicationContext, sessionId, candidates)
        },
        currentSession = transferRegistry::foregroundSession,
    )

    // A text-only shortcut shouldn't construct the file engines just to track cancellation.
    internal fun registerClipboardRequest(device: DeviceProfile, direction: TransferDirection, job: Job, opId: String) =
        transferRegistry.registerRequest(
            ActiveTransferState(
                TransferId(UUID.randomUUID().toString()), device.id, device.name, direction,
                TransferPhase.PREPARING, TransferStartKind.CLIPBOARD_REQUEST,
            ),
            job,
        ) {
            runCatching(transferForegroundController::onTransferLifecycleChanged).onFailure { error ->
                diagnostics.record(
                    level = DiagnosticLevel.WARN, stage = DiagnosticStage.TRANSFER, opId = opId,
                    event = "shortcut.release.failed", fields = mapOf("errorType" to error.javaClass.simpleName),
                )
            }
        }

    internal val completions = CompletionRouter(
        isMainActivityResumed = { foregroundTracker.isMainActivityResumed },
        postBackgroundNotification = { completion ->
            val current = settings.value
            try {
                // The Application can still have system resources when the Activity uses an app locale.
                val context = if (current.appLanguage == AppLanguage.FOLLOW_SYSTEM) applicationContext else {
                    applicationContext.createConfigurationContext(
                        AppLocaleManager.localizedConfiguration(applicationContext.resources.configuration, current.appLanguage),
                    )
                }
                when (completion) {
                    is AppCompletion.Files -> TransferNotificationManager.postCompletionNotification(
                        context, completion.event.outcome, current.fileSaveTreeUri, current.imageSaveTreeUri,
                    )
                    is AppCompletion.Clipboard -> TransferNotificationManager.postClipboardNotification(context, completion)
                }
            } catch (error: RuntimeException) {
                diagnostics.record(
                    level = DiagnosticLevel.WARN,
                    stage = DiagnosticStage.UI,
                    event = "completion.notification.failed",
                    opId = (completion as? AppCompletion.Clipboard)?.opId,
                    fields = mapOf("errorType" to error.javaClass.simpleName),
                )
                false
            }
        },
    )

    internal fun reportClipboardCompletion(result: AppCompletion.Clipboard) {
        backgroundScope.launch { completions.route(result) }
    }

    val clipboardBridge: AndroidClipboardBridge by lazy {
        AndroidClipboardBridge(applicationContext, diagnostics = diagnostics)
    }
    val runtimeRegistry: DeviceRuntimeRegistry by lazy { DeviceRuntimeRegistry() }
    private val tcpRoutes by lazy { TcpRoutes(routing) }
    private val tcpDialer by lazy { TcpDialer(tcpRoutes, diagnostics) }
    val tlsConnector: JvmTlsSocketConnector by lazy { JvmTlsSocketConnector(tcpDialer = tcpDialer) }
    val relayConnector: RelayConnector by lazy {
        RelayConnector(
            tlsUpgrader = tlsConnector,
            onKdfCacheUpdated = { profile, cache ->
                backgroundScope.launch { deviceRepository.saveRelayKdfCache(profile, cache) }
            },
            tcpDialer = tcpDialer,
            diagnostics = diagnostics,
        )
    }
    val client: WindSendClient by lazy {
        WindSendClient(
            connectionFactory = tlsConnector,
            diagnostics = diagnostics,
            relayConnector = relayConnector,
            runtimeRegistry = runtimeRegistry,
            networkEnvironment = routing,
            onDirectFallbackToRelay = { profile ->
                deviceOperations.scheduleBackgroundLanRediscovery(profile)
            },
        )
    }
    val discoveryService: LanDiscoveryService by lazy {
        LanDiscoveryService(
            client = client,
            tcpProber = NioLanTcpProber(routes = tcpRoutes),
            diagnostics = diagnostics,
        )
    }
    val actionExecutor: DeviceActionExecutor by lazy {
        DeviceActionExecutor(
            discoveryService = discoveryService,
            profiles = deviceRepository,
            runtimeRegistry = runtimeRegistry,
            diagnostics = diagnostics,
            networkEnvironment = routing,
        )
    }
    private val uploadResolverDelegate = lazy {
        ContentUriUploadResolver(
            context = applicationContext,
            spoolRootDir = spoolDir,
            diagnostics = diagnostics,
        )
    }
    val uploadResolver: ContentUriUploadResolver by uploadResolverDelegate
    private val downloadStorageDelegate = lazy {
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
    val downloadStorageStore: DownloadStorageStore by downloadStorageDelegate
    val fileUploader: FileUploader by lazy { FileUploader(diagnostics = diagnostics) }
    val fileDownloader: FileDownloader by lazy { FileDownloader(diagnostics = diagnostics) }
    val shareShortcuts: ShareShortcutPublisher by lazy {
        AndroidShareShortcutPublisher(
            context = applicationContext,
            scope = backgroundScope,
            diagnostics = diagnostics,
        )
    }
    private val historyDatabaseFile: File
        get() = applicationContext.getDatabasePath(SqliteTransferHistoryStore.DATABASE_NAME)
    private val transferHistoryDelegate = lazy {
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
    val transferHistory: TransferHistoryRepository by transferHistoryDelegate
    private val transferCoordinatorDelegate = lazy {
        TransferCoordinator(
            scope = backgroundScope,
            actionExecutor = actionExecutor,
            uploader = fileUploader,
            downloader = fileDownloader,
            destinationFactoryProvider = downloadStorageStore::createBatchDestinationFactory,
            devices = deviceStoreState,
            localDeviceNameProvider = { settings.value.localDeviceName },
            connectorFactory = { profile, localName, preferDirectFirst ->
                client.sessionConnector(
                    profile = profile,
                    localDeviceName = localName,
                    preferDirectFirst = preferDirectFirst,
                )
            },
            downloadClipboard = clipboardBridge,
            awaitEnvironmentReady = { profile ->
                awaitTransferEnvironmentReady(needsNetworkSnapshot = profile.canUseRelay || profile.autoSelect)
            },
            registry = transferRegistry,
            onTransferLifecycleChanged = transferForegroundController::onTransferLifecycleChanged,
            diagnostics = diagnostics,
            onCompletionEvent = { completions.route(AppCompletion.Files(it)) },
            historyRecorder = transferHistory,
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
    private val deviceOperationsDelegate = lazy {
        DeviceOperations(
            backgroundScope = backgroundScope,
            settingsStore = settingsStore,
            deviceRepository = deviceRepository,
            runtimeRegistry = runtimeRegistry,
            clipboardBridge = clipboardBridge,
            client = client,
            discoveryService = discoveryService,
            actionExecutor = actionExecutor,
            uploadResolver = uploadResolverDelegate,
            clipboardReceiver = ClipboardReceiver(clipboardBridge, transferHistoryDelegate, diagnostics) { name, bytes ->
                val saved = downloadStorageStore.saveClipboardImage(name, bytes)
                RemoteClip.File(saved.uri.toString(), saved.mimeType, saved.displayName, saved.sizeBytes)
            },
            transferCoordinator = transferCoordinatorDelegate,
            shareShortcuts = shareShortcuts,
            historyRecorder = transferHistoryDelegate,
            awaitTransferEnvironmentReady = ::awaitTransferEnvironmentReady,
            onDeviceUpdated = { updated ->
                if (clipboardSyncStoreDelegate.isInitialized()) {
                    clipboardSyncStore.updateDeviceIfActive(updated)
                }
            },
            onDeviceDeleted = { deviceId ->
                transferRegistry.cancelDevice(deviceId)
                if (clipboardSyncStoreDelegate.isInitialized()) {
                    clipboardSyncStore.closeForDevice(deviceId)
                }
            },
        )
    }
    val deviceOperations: DeviceOperations by deviceOperationsDelegate

    // Only a visible paired Home benefits from warming the action graph. No clipboard read,
    // disk access, network probe or readiness gate is part of this preparation.
    internal fun prepareHomeActions() {
        if (deviceOperationsDelegate.isInitialized()) return
        backgroundScope.launch {
            val start = SystemClock.elapsedRealtime()
            deviceOperationsDelegate.value
            diagnostics.record(
                level = DiagnosticLevel.DEBUG,
                stage = DiagnosticStage.STARTUP,
                event = "home.actions.prepared",
                durationMs = SystemClock.elapsedRealtime() - start,
            )
        }
    }

    val lanPrewarmCoordinator: LanPrewarmCoordinator by lazy {
        LanPrewarmCoordinator(
            scope = backgroundScope,
            diagnostics = diagnostics,
            networkEnvironment = routing,
            runtimeRegistry = runtimeRegistry,
            isAppForeground = { foregroundTracker.isAnyActivityForeground },
            isTransferActive = { activeTransfers.value.isNotEmpty() },
            resolvePrimaryDevice = {
                val devices = (deviceStoreState.value as? DeviceStoreState.Ready)?.devices.orEmpty()
                // Prewarming never reads the clipboard. Keep manual actions fast with pull sync disabled.
                settings.value.pullSyncTarget.resolve(devices) ?: devices.firstOrNull()
            },
            directPing = { profile, endpoint, timeoutMs ->
                client.probeDirect(
                    profile = profile,
                    localDeviceName = settings.value.localDeviceName,
                    endpoint = endpoint,
                    timeoutMs = timeoutMs,
                )
            },
            backgroundRediscover = { profile ->
                actionExecutor.tryBackgroundRediscovery(
                    profile = profile,
                    localDeviceName = settings.value.localDeviceName,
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
            networkMonitor.register()
        }
        backgroundScope.launch {
            devicesHydration.join()
            settingsHydration.join()
            networkRegistration.join()
            startupReady.complete(Unit)
        }
    }

    fun onFirstMainFrame() {
        if (!firstFrameRecorded.compareAndSet(false, true)) return
        backgroundScope.launch {
            startupReady.await()
            (deviceStoreState.value as? DeviceStoreState.Ready)?.let { shareShortcuts.syncDevicesAsync(it.devices) }
            uploadResolver.cleanupOrphanedSpoolFiles()
            diagnosticExportManager.cleanupStaleExports()
            checkPendingCrashMarker()
            lanPrewarmCoordinator.triggerIfEligible(reason = "first_frame")
        }
    }

    fun acknowledgeCrashNotice() {
        _pendingCrashNotice.value = null
    }

    /**
     * Enforces newly tightened retention limits off the main thread without creating an empty
     * SQLite database when the user has never recorded transfer history yet.
     */
    private fun scheduleHistoryRetentionCleanupAsync() {
        backgroundScope.launch {
            if (!transferHistoryDelegate.isInitialized() && !historyDatabaseFile.isFile) {
                return@launch
            }
            transferHistory.runPolicyChangeCleanup()
        }
    }

    private fun checkPendingCrashMarker() {
        val marker = crashMarkerStore.consume() ?: return
        _pendingCrashNotice.value = marker
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.STARTUP,
            event = "crash.previous_detected",
            fields = mapOf(
                "crashTsEpochMs" to marker.tsEpochMs.toString(),
                "exceptionType" to marker.exceptionType,
            ),
        )
    }

    val isUiHydrated: Boolean
        get() = settingsStore.isHydrated && deviceStoreState.value is DeviceStoreState.Settled

    /**
     * Suspends strictly on local UI hydration (settings + paired devices JSON), never waiting on
     * ConnectivityManager registration, so the bounded cold-start splash gate never blocks on IPC.
     */
    suspend fun awaitUiHydrated() {
        settingsStore.awaitHydrated()
        deviceStoreState.awaitSettled()
    }

    fun retryDeviceLoad(): Job = backgroundScope.launch {
        deviceRepository.hydrate()
        (deviceStoreState.value as? DeviceStoreState.Ready)?.let { shareShortcuts.syncDevicesAsync(it.devices) }
    }

    /**
     * Ensures settings (custom localDeviceName / save directories) and, when routing may consult
     * LAN transport availability, the initial network snapshot have hydrated before dialing.
     * Warm processes hit a completed deferred with zero suspension overhead.
     */
    suspend fun awaitTransferEnvironmentReady(needsNetworkSnapshot: Boolean) {
        settingsStore.awaitHydrated()
        if (needsNetworkSnapshot) {
            routing.awaitInitialSnapshot()
        }
    }

    fun onMainForegroundResumed() {
        if (!firstFrameRecorded.get()) return
        backgroundScope.launch {
            startupReady.await()
            lanPrewarmCoordinator.triggerIfEligible(reason = "resume")
        }
    }

    fun startFileUpload(
        deviceId: String,
        uris: List<Uri>,
        operation: DiagnosticOperationContext? = null,
        uriAccess: HistoryUriAccess = HistoryUriAccess.TEMPORARY,
    ): TransferHandle {
        return transferCoordinator.startUpload(
            deviceId = deviceId,
            resolveBatch = { uploadResolver.resolveFiles(uris = uris, uriAccess = uriAccess) },
            startKind = TransferStartKind.FILE_UPLOAD,
            operation = operation,
            sourceUriStrings = uris.map(Uri::toString),
        )
    }

    internal fun startShareUpload(deviceId: String, uris: List<Uri>, operation: DiagnosticOperationContext): TransferHandle {
        // ShareSession delivers the caption and its combined result, including after handoff.
        val upload = transferCoordinator.startOwnedUpload(
            deviceId, { uploadResolver.resolveFiles(uris) }, operation = operation,
            sourceUriStrings = uris.map(Uri::toString),
        )
        check(upload.claimCompletion())
        return upload.handle
    }

    fun startFolderUpload(
        deviceId: String,
        treeUri: Uri,
        operation: DiagnosticOperationContext? = null,
    ): TransferHandle {
        return transferCoordinator.startUpload(
            deviceId = deviceId,
            resolveBatch = { uploadResolver.resolveFolder(treeUri) },
            startKind = TransferStartKind.FOLDER_UPLOAD,
            operation = operation,
            sourceUriStrings = listOf(treeUri.toString()),
        )
    }

    private val backgroundShareTracker: BackgroundShareTracker by lazy {
        BackgroundShareTracker(
            applicationContext = applicationContext,
            scope = backgroundScope,
            diagnostics = diagnostics,
            settingsProvider = { settings.value },
            sendCompanionText = { deviceId, text -> deviceOperations.sendTextToDevice(deviceId, text) },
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
        backgroundShareTracker.track(
            handle = handle,
            deviceId = deviceId,
            deviceName = deviceName,
            companionText = companionText,
        )
    }

    fun acquireClipboardSync(deviceId: String): ClipboardSyncController? {
        return clipboardSyncStore.acquire(deviceId)
    }

    fun releaseClipboardSync(deviceId: String) {
        if (clipboardSyncStoreDelegate.isInitialized()) {
            clipboardSyncStore.release(deviceId)
        }
    }

    fun releaseAllClipboardSyncs() {
        if (clipboardSyncStoreDelegate.isInitialized()) {
            clipboardSyncStore.releaseAll()
        }
    }

    private val diagnosticExportManager: DiagnosticExportManager by lazy {
        DiagnosticExportManager(
            exportDir = exportDir,
            diagnostics = diagnostics,
            startupMetricsProvider = { startupMetrics.value },
            deviceNamesByIdProvider = {
                (deviceStoreState.value as? DeviceStoreState.Ready)?.devices.orEmpty().associate { it.id to it.name }
            },
        )
    }

    suspend fun exportDiagnosticBundle(): File = diagnosticExportManager.exportFullBundle()

    suspend fun exportFilteredDiagnosticBundle(
        events: List<DiagnosticEvent>,
        filterSummary: String,
        deviceNamesById: Map<String, String>,
    ): File = diagnosticExportManager.exportFilteredBundle(
        events = events,
        filterSummary = filterSummary,
        deviceNamesById = deviceNamesById,
    )

    companion object {
        private const val DEVICES_FILE = "devices.json"
        private const val DIAGNOSTICS_DIR = "diagnostics"
        private const val CRASH_MARKER_FILE = "last-crash.marker"
        private const val DIAGNOSTICS_EXPORT_DIR = "diagnostics-export"
        private const val TRANSFER_SPOOL_DIR = "transfer-spool"
        private const val HISTORY_PAYLOADS_DIR = "history-payloads"
    }
}
