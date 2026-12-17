package com.doraemon.windsend.backup

import android.content.ContentResolver
import android.provider.DocumentsContract
import androidx.core.net.toUri
import com.doraemon.windsend.BuildConfig
import com.doraemon.windsend.data.DeviceRepository
import com.doraemon.windsend.data.DeviceRestoreBase
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.data.awaitSettled
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.runtime.AppSettingsStore
import com.doraemon.windsend.runtime.AppUiSettings
import com.doraemon.windsend.runtime.PortableSettings
import com.doraemon.windsend.runtime.SettingsRestoreResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

internal sealed interface RestoreResult {
    data object Applied : RestoreResult
    class RefreshFailed(
        val deviceRefreshError: Throwable? = null,
        val localeRefreshError: Throwable? = null,
    ) : RestoreResult {
        init {
            require(deviceRefreshError != null || localeRefreshError != null)
        }
    }

    class PartialCommit(
        val cause: Throwable,
        val deviceRefreshError: Throwable? = null,
    ) : RestoreResult
}

internal interface BackupDocumentStore {
    fun openInput(uri: String): InputStream
    fun openOutput(uri: String): OutputStream
    fun deleteBestEffort(uri: String) = Unit
}

internal interface BackupDeviceStore {
    suspend fun awaitReadyDevices(): List<DeviceProfile>
    suspend fun restore(base: DeviceRestoreBase, devices: List<DeviceProfile>): List<DeviceProfile>
}

internal interface BackupSettingsStore {
    suspend fun awaitCurrentSettings(): AppUiSettings
    suspend fun restore(snapshot: PortableSettings): SettingsRestoreResult
}

internal class AndroidBackupDocumentStore(
    private val resolver: ContentResolver,
) : BackupDocumentStore {
    override fun openInput(uri: String): InputStream {
        val parsed = uri.toUri()
        require(parsed.scheme == ContentResolver.SCHEME_CONTENT)
        return resolver.openInputStream(parsed) ?: throw IOException("Unable to open backup input stream")
    }

    override fun openOutput(uri: String): OutputStream {
        val parsed = uri.toUri()
        require(parsed.scheme == ContentResolver.SCHEME_CONTENT)
        return resolver.openOutputStream(parsed, "wt") ?: throw IOException("Unable to open backup output stream")
    }

    override fun deleteBestEffort(uri: String) {
        val parsed = uri.toUri()
        if (parsed.scheme != ContentResolver.SCHEME_CONTENT) return
        runCatching { DocumentsContract.deleteDocument(resolver, parsed) }
    }
}

internal class BackupService(
    private val documents: BackupDocumentStore,
    private val devices: BackupDeviceStore,
    private val preferences: BackupSettingsStore,
    private val onDevicesRestored: (updated: List<DeviceProfile>, allDevices: List<DeviceProfile>) -> Unit,
    private val cryptoDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val appVersion: String = BuildConfig.VERSION_NAME,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    constructor(
        resolver: ContentResolver,
        deviceRepository: DeviceRepository,
        settingsStore: AppSettingsStore,
        onDevicesRestored: (updated: List<DeviceProfile>, allDevices: List<DeviceProfile>) -> Unit,
    ) : this(
        documents = AndroidBackupDocumentStore(resolver),
        devices = object : BackupDeviceStore {
            override suspend fun awaitReadyDevices(): List<DeviceProfile> {
                val settled = deviceRepository.state.awaitSettled()
                check(settled is DeviceStoreState.Ready) { "Paired devices are unavailable" }
                return settled.devices
            }

            override suspend fun restore(base: DeviceRestoreBase, devices: List<DeviceProfile>): List<DeviceProfile> =
                deviceRepository.restore(base, devices)
        },
        preferences = object : BackupSettingsStore {
            override suspend fun awaitCurrentSettings(): AppUiSettings {
                settingsStore.awaitHydrated()
                return settingsStore.settings.value
            }

            override suspend fun restore(snapshot: PortableSettings): SettingsRestoreResult =
                settingsStore.restore(snapshot)
        },
        onDevicesRestored = onDevicesRestored,
    )

    suspend fun prepare(includeDevices: Boolean, includeSettings: Boolean, password: CharArray?): ByteArray {
        val current = preferences.awaitCurrentSettings()
        val profiles = if (includeDevices) {
            // The relay can regenerate its derived keys. Export only the user-provided secret.
            devices.awaitReadyDevices().map { it.copy(relayKdfSaltB64 = null, relayKdfSecretB64 = null) }
        } else {
            emptyList()
        }
        val contents = BackupContents(
            createdAtMillis = nowMillis(),
            source = current.localDeviceName,
            appVersion = appVersion,
            devices = profiles,
            settings = if (includeSettings) {
                PortableSettings.from(current, includePullSyncTarget = includeDevices)
            } else {
                null
            },
        )
        return withContext(cryptoDispatcher) { BackupArchive.encode(contents, password) }
    }

    fun write(uri: String, bytes: ByteArray) {
        documents.openOutput(uri).use { it.write(bytes) }
    }

    fun read(uri: String): BackupArchive = documents.openInput(uri).use { BackupArchive.read(it) }

    fun deleteDocumentBestEffort(uri: String) = documents.deleteBestEffort(uri)

    suspend fun restore(plan: RestorePlan): RestoreResult {
        require(plan.canApply)
        return withContext(NonCancellable) {
            var devicesCommitted = false
            var settingsCommitted = false
            var deviceRefreshError: Throwable? = null
            try {
                if (plan.hasDeviceChanges) {
                    val committedDevices = devices.restore(plan.base, plan.devices)
                    devicesCommitted = true
                    val updatedIds = plan.updated.mapTo(HashSet(plan.updated.size)) { it.id }
                    val committedUpdated = committedDevices.filter { it.id in updatedIds }
                    // Refresh runtime caches, active sync, and share shortcuts immediately after
                    // committing devices so a subsequent settings failure never leaves them stale.
                    deviceRefreshError = runPostCommitHook { onDevicesRestored(committedUpdated, committedDevices) }
                }
                val localeError = plan.settings?.let { snapshot ->
                    val outcome = preferences.restore(snapshot)
                    settingsCommitted = true
                    outcome.localeRefreshError
                }
                if (deviceRefreshError != null || localeError != null) {
                    RestoreResult.RefreshFailed(
                        deviceRefreshError = deviceRefreshError,
                        localeRefreshError = localeError,
                    )
                } else {
                    RestoreResult.Applied
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                when {
                    !devicesCommitted && !settingsCommitted -> throw failure
                    devicesCommitted && plan.settings != null && !settingsCommitted -> {
                        RestoreResult.PartialCommit(failure, deviceRefreshError)
                    }
                    else -> RestoreResult.RefreshFailed(deviceRefreshError = deviceRefreshError, localeRefreshError = failure)
                }
            }
        }
    }

    private inline fun runPostCommitHook(block: () -> Unit): Throwable? = try {
        block()
        null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        error
    }
}
