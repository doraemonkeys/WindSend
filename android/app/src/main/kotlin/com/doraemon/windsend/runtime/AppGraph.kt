package com.doraemon.windsend.runtime

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.core.content.edit
import androidx.core.net.toUri
import com.doraemon.windsend.BuildConfig
import com.doraemon.windsend.data.DeviceRepository
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.RollingJsonlSink
import com.doraemon.windsend.io.ContentUriUploadResolver
import com.doraemon.windsend.io.DownloadStorageStore
import com.doraemon.windsend.io.SaveDirectoryConfig
import com.doraemon.windsend.io.SavedMediaHandle
import com.doraemon.windsend.platform.AndroidClipboardBridge
import com.doraemon.windsend.platform.ClipboardBridge
import com.doraemon.windsend.platform.LocalClipboardContent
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
import com.doraemon.windsend.protocol.tls.JvmTlsSocketConnector
import com.doraemon.windsend.protocol.transfer.DownloadPlan
import com.doraemon.windsend.protocol.transfer.FileDownloader
import com.doraemon.windsend.protocol.transfer.FileUploader
import com.doraemon.windsend.transfer.ActiveTransferState
import com.doraemon.windsend.transfer.TransferCompletionEvent
import com.doraemon.windsend.transfer.TransferCoordinator
import com.doraemon.windsend.transfer.TransferHandle
import com.doraemon.windsend.ui.theme.AppColorSeed
import com.doraemon.windsend.ui.theme.ThemePreference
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
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class StartupMetrics(
    val firstFrameMillis: Long? = null,
)

sealed interface CopyActionResult {
    data class TextCopied(val text: String) : CopyActionResult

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
    ) : SyncActionResult

    data class ImageReceived(
        val sentKind: SyncSentKind,
        val saved: SavedMediaHandle,
        val copiedToClipboard: Boolean,
    ) : SyncActionResult
}

/**
 * Lightweight dependency graph created in `Application.onCreate()`.
 *
 * All disk I/O (preference hydration, device JSON loading, rolling JSONL sink, export bundles)
 * stays strictly off the main thread so cold start to first frame remains unobstructed.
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

    private val defaultLocalDeviceName: String = Build.MODEL
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: AppUiSettings.DEFAULT_LOCAL_DEVICE_NAME

    private val settingsStore = SettingsHydrationStore(
        initial = AppUiSettings(
            diagnosticMinLevel = diagnostics.minLevel,
            localDeviceName = defaultLocalDeviceName,
        ),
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
    val runtimeRegistry: DeviceRuntimeRegistry = DeviceRuntimeRegistry()
    val tlsConnector: JvmTlsSocketConnector = JvmTlsSocketConnector()
    val client: WindSendClient = WindSendClient(
        connectionFactory = tlsConnector,
        diagnostics = diagnostics,
    )
    val discoveryService: LanDiscoveryService = LanDiscoveryService(
        client = client,
        diagnostics = diagnostics,
    )
    val actionExecutor: DeviceActionExecutor = DeviceActionExecutor(
        discoveryService = discoveryService,
        runtimeRegistry = runtimeRegistry,
        diagnostics = diagnostics,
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
        connectorFactory = { profile, localName ->
            client.directSessionConnector(profile = profile, localDeviceName = localName)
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
    )
    val activeTransfers: StateFlow<Map<String, ActiveTransferState>> = transferCoordinator.activeTransfers
    val transferCompletions: SharedFlow<TransferCompletionEvent> = transferCoordinator.completionEvents

    init {
        hydrateSettingsAsync()
        backgroundScope.launch {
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

    fun updateThemePreference(preference: ThemePreference) {
        settingsStore.mutate(SettingField.THEME_PREFERENCE) { it.copy(themePreference = preference) }
        persistSettingAsync(KEY_THEME_PREF, preference.name)
    }

    fun updateColorSeed(seed: AppColorSeed) {
        settingsStore.mutate(SettingField.COLOR_SEED) { it.copy(colorSeed = seed) }
        persistSettingAsync(KEY_COLOR_SEED, seed.name)
    }

    fun updateUseDynamicColor(enabled: Boolean) {
        settingsStore.mutate(SettingField.USE_DYNAMIC_COLOR) { it.copy(useDynamicColor = enabled) }
        persistSettingAsync(KEY_DYNAMIC_COLOR, enabled.toString())
    }

    fun updateDiagnosticMinLevel(level: DiagnosticLevel) {
        diagnostics.minLevel = level
        settingsStore.mutate(SettingField.DIAGNOSTIC_MIN_LEVEL) { it.copy(diagnosticMinLevel = level) }
        persistSettingAsync(KEY_LOG_LEVEL, level.name)
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.UI,
            event = "diagnostics.level.changed",
            fields = mapOf("minLevel" to level.name),
        )
    }

    fun updateLocalDeviceName(rawName: String) {
        val sanitized = rawName.trim().ifEmpty { defaultLocalDeviceName }
        settingsStore.mutate(SettingField.LOCAL_DEVICE_NAME) { it.copy(localDeviceName = sanitized) }
        persistSettingAsync(KEY_LOCAL_DEVICE_NAME, sanitized)
    }

    fun updateFileSaveTreeUri(treeUri: Uri?) {
        val previous = settings.value.fileSaveTreeUri
        val next = treeUri?.toString()
        if (treeUri != null) {
            takePersistableTreePermission(treeUri)
        }
        settingsStore.mutate(SettingField.FILE_SAVE_TREE_URI) { it.copy(fileSaveTreeUri = next) }
        persistNullableSettingAsync(KEY_FILE_SAVE_TREE_URI, next)
        releaseOldTreePermissionIfUnused(previous, keepUris = setOfNotNull(next, settings.value.imageSaveTreeUri))
    }

    fun updateImageSaveTreeUri(treeUri: Uri?) {
        val previous = settings.value.imageSaveTreeUri
        val next = treeUri?.toString()
        if (treeUri != null) {
            takePersistableTreePermission(treeUri)
        }
        settingsStore.mutate(SettingField.IMAGE_SAVE_TREE_URI) { it.copy(imageSaveTreeUri = next) }
        persistNullableSettingAsync(KEY_IMAGE_SAVE_TREE_URI, next)
        releaseOldTreePermissionIfUnused(previous, keepUris = setOfNotNull(next, settings.value.fileSaveTreeUri))
    }

    suspend fun discoverDevice(): MatchOutcome {
        return discoveryService.discover(localDeviceName = settings.value.localDeviceName)
    }

    suspend fun pairDeviceAt(endpoint: DeviceEndpoint): MatchOutcome {
        return discoveryService.pairAt(
            endpoint = endpoint,
            localDeviceName = settings.value.localDeviceName,
        )
    }

    suspend fun saveDevice(profile: DeviceProfile): DeviceProfile {
        return deviceRepository.upsert(profile)
    }

    fun createProfileFromMatch(outcome: MatchOutcome, autoSelect: Boolean): DeviceProfile {
        return DeviceProfile(
            id = UUID.randomUUID().toString(),
            name = outcome.deviceName,
            ip = outcome.endpoint.host,
            port = outcome.endpoint.port,
            secretKeyHex = outcome.secretKeyHex,
            trustedCertificatePem = outcome.caCertificatePem,
            autoSelect = autoSelect,
        )
    }

    suspend fun deleteDevice(deviceId: String) {
        transferCoordinator.cancelDeviceTransfer(deviceId)
        deviceRepository.delete(deviceId)
        runtimeRegistry.remove(deviceId)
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

    fun cancelDeviceTransfer(deviceId: String) {
        transferCoordinator.cancelDeviceTransfer(deviceId)
    }

    fun toggleDeviceExpanded(deviceId: String, expanded: Boolean) {
        backgroundScope.launch {
            deviceRepository.updateById(deviceId) { it.copy(unfolded = expanded) }
        }
    }

    suspend fun pingDevice(deviceId: String) {
        val localName = settings.value.localDeviceName
        actionExecutor.execute(
            deviceId = deviceId,
            actionName = "ping",
            localDeviceName = localName,
            resolveProfile = { deviceRepository.findById(deviceId) },
            onIpDiscovered = { profile, newIp ->
                deviceRepository.updateById(profile.id) { it.withUpdatedIp(newIp) } ?: profile.withUpdatedIp(newIp)
            },
        ) { profile ->
            client.ping(profile = profile, localDeviceName = localName)
        }
    }

    suspend fun copyFromDevice(deviceId: String): CopyActionResult {
        val localName = settings.value.localDeviceName
        val payload = actionExecutor.execute(
            deviceId = deviceId,
            actionName = "copy",
            localDeviceName = localName,
            resolveProfile = { deviceRepository.findById(deviceId) },
            onIpDiscovered = { profile, newIp ->
                deviceRepository.updateById(profile.id) { it.withUpdatedIp(newIp) } ?: profile.withUpdatedIp(newIp)
            },
        ) { profile ->
            client.copy(profile = profile, localDeviceName = localName)
        }

        return when (payload) {
            is CopyPayload.Text -> {
                withContext(Dispatchers.Main.immediate) {
                    clipboardBridge.writeText("WindSend", payload.text)
                }
                CopyActionResult.TextCopied(payload.text)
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
                CopyActionResult.ImageSaved(saved = saved, copiedToClipboard = copiedToClipboard)
            }

            is CopyPayload.Files -> {
                val plan = DownloadPlan.fromServerItems(payload.items)
                transferCoordinator.startDownload(
                    deviceId = deviceId,
                    items = payload.items,
                    emitGlobalCompletionEvent = true,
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
        val localName = settings.value.localDeviceName
        actionExecutor.execute(
            deviceId = deviceId,
            actionName = "pasteText",
            localDeviceName = localName,
            resolveProfile = { deviceRepository.findById(deviceId) },
            onIpDiscovered = { profile, newIp ->
                deviceRepository.updateById(profile.id) { it.withUpdatedIp(newIp) } ?: profile.withUpdatedIp(newIp)
            },
        ) { profile ->
            client.pasteText(profile = profile, text = text, localDeviceName = localName)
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
                    emitGlobalCompletionEvent = true,
                )
                PushActionResult.TransferStarted(isImage = true, itemCount = 1)
            }

            is LocalClipboardContent.Files -> {
                transferCoordinator.startUpload(
                    deviceId = deviceId,
                    resolveBatch = { uploadResolver.resolveFiles(content.uris) },
                    emitGlobalCompletionEvent = true,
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
        val (sentKind, syncInput, sentText) = when (localContent) {
            is LocalClipboardContent.Image -> {
                val encoded = clipboardBridge.readImagePayload(localContent.uri, localContent.mimeType)
                Triple(SyncSentKind.IMAGE, SyncClipboardInput.Image(encoded.bytes), null)
            }

            is LocalClipboardContent.Text -> {
                Triple(SyncSentKind.TEXT, SyncClipboardInput.Text(localContent.text), localContent.text)
            }

            LocalClipboardContent.Empty, is LocalClipboardContent.Files -> {
                Triple(SyncSentKind.EMPTY, SyncClipboardInput.Text(""), "")
            }
        }

        val localName = settings.value.localDeviceName
        val swapped = actionExecutor.execute(
            deviceId = deviceId,
            actionName = "syncClipboard",
            localDeviceName = localName,
            resolveProfile = { deviceRepository.findById(deviceId) },
            onIpDiscovered = { profile, newIp ->
                deviceRepository.updateById(profile.id) { it.withUpdatedIp(newIp) } ?: profile.withUpdatedIp(newIp)
            },
        ) { profile ->
            client.syncClipboard(
                profile = profile,
                input = syncInput,
                localDeviceName = localName,
            )
        }

        return when (swapped) {
            is SyncClipboardPayload.Text -> {
                if (swapped.text.isNotEmpty() && swapped.text != sentText) {
                    withContext(Dispatchers.Main.immediate) {
                        clipboardBridge.writeText("WindSend", swapped.text)
                    }
                }
                SyncActionResult.TextReceived(sentKind = sentKind, receivedText = swapped.text)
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
                    SyncActionResult.ImageReceived(
                        sentKind = sentKind,
                        saved = saved,
                        copiedToClipboard = copiedToClipboard,
                    )
                }
            }
        }
    }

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

    private fun takePersistableTreePermission(treeUri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching {
            applicationContext.contentResolver.takePersistableUriPermission(treeUri, flags)
        }
    }

    private fun releaseOldTreePermissionIfUnused(previousUriString: String?, keepUris: Set<String>) {
        if (previousUriString.isNullOrBlank() || previousUriString in keepUris) return
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching {
            applicationContext.contentResolver.releasePersistableUriPermission(previousUriString.toUri(), flags)
        }
    }

    private fun hydrateSettingsAsync() {
        backgroundScope.launch {
            val prefs = applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val theme = prefs.getString(KEY_THEME_PREF, null)
                ?.let { name -> ThemePreference.entries.firstOrNull { it.name == name } }
            val seed = prefs.getString(KEY_COLOR_SEED, null)
                ?.let { name -> AppColorSeed.entries.firstOrNull { it.name == name } }
            val dynamic = prefs.getString(KEY_DYNAMIC_COLOR, null)?.toBooleanStrictOrNull()
            val level = prefs.getString(KEY_LOG_LEVEL, null)
                ?.let { name -> DiagnosticLevel.entries.firstOrNull { it.name == name } }
            val localName = prefs.getString(KEY_LOCAL_DEVICE_NAME, null)
            val fileSaveTree = prefs.getString(KEY_FILE_SAVE_TREE_URI, null)
            val imageSaveTree = prefs.getString(KEY_IMAGE_SAVE_TREE_URI, null)

            val merged = settingsStore.applyHydrated(
                themePreference = theme,
                colorSeed = seed,
                useDynamicColor = dynamic,
                diagnosticMinLevel = level,
                localDeviceName = localName,
                fileSaveTreeUri = fileSaveTree,
                imageSaveTreeUri = imageSaveTree,
            )
            diagnostics.minLevel = merged.diagnosticMinLevel
        }
    }

    private fun persistSettingAsync(key: String, value: String) {
        backgroundScope.launch {
            applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit { putString(key, value) }
        }
    }

    private fun persistNullableSettingAsync(key: String, value: String?) {
        backgroundScope.launch {
            applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit {
                    if (value.isNullOrBlank()) remove(key) else putString(key, value)
                }
        }
    }

    companion object {
        private const val PREFS_NAME = "windsend_preferences"
        private const val DEVICES_FILE = "devices.json"
        private const val DIAGNOSTICS_DIR = "diagnostics"
        private const val DIAGNOSTICS_EXPORT_DIR = "diagnostics-export"
        private const val TRANSFER_SPOOL_DIR = "transfer-spool"
        private const val KEY_THEME_PREF = "theme_pref"
        private const val KEY_COLOR_SEED = "color_seed"
        private const val KEY_DYNAMIC_COLOR = "dynamic_color"
        private const val KEY_LOG_LEVEL = "diagnostic_min_level"
        private const val KEY_LOCAL_DEVICE_NAME = "local_device_name"
        private const val KEY_FILE_SAVE_TREE_URI = "file_save_tree_uri"
        private const val KEY_IMAGE_SAVE_TREE_URI = "image_save_tree_uri"
    }
}
