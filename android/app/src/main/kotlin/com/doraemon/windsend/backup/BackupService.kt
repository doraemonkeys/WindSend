package com.doraemon.windsend.backup

import android.content.ContentResolver
import android.net.Uri
import com.doraemon.windsend.BuildConfig
import com.doraemon.windsend.data.DeviceRepository
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.data.awaitSettled
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.runtime.AppSettingsStore
import com.doraemon.windsend.runtime.PortableSettings
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.IOException

internal sealed interface RestoreResult {
    data object Applied : RestoreResult
    class RefreshFailed(val cause: Exception) : RestoreResult
}

internal class BackupService(
    private val resolver: ContentResolver,
    private val devices: DeviceRepository,
    private val preferences: AppSettingsStore,
    private val onRestored: (List<DeviceProfile>) -> Unit,
) {
    suspend fun prepare(includeDevices: Boolean, includeSettings: Boolean, password: CharArray?): ByteArray {
        preferences.awaitHydrated()
        val current = preferences.settings.value
        val profiles = if (includeDevices) {
            check(devices.state.awaitSettled() is DeviceStoreState.Ready)
            // The relay can regenerate its derived keys. Export only the user-provided secret.
            devices.currentDevices().map { it.copy(relayKdfSaltB64 = null, relayKdfSecretB64 = null) }
        } else {
            emptyList()
        }
        val contents = BackupContents(
            createdAtMillis = System.currentTimeMillis(),
            source = current.localDeviceName,
            appVersion = BuildConfig.VERSION_NAME,
            devices = profiles,
            settings = if (includeSettings) PortableSettings.from(current) else null,
        )
        return BackupArchive.encode(contents, password)
    }

    fun write(uri: Uri, bytes: ByteArray) {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
        val output = resolver.openOutputStream(uri, "wt") ?: throw IOException()
        output.use { it.write(bytes) }
    }

    fun read(uri: Uri): BackupArchive {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
        val input = resolver.openInputStream(uri) ?: throw IOException()
        return input.use { BackupArchive.read(it) }
    }

    suspend fun restore(plan: RestorePlan): RestoreResult {
        require(plan.canApply)
        return withContext(NonCancellable) {
            // Android can refuse a locale or shortcut refresh after the atomic file commit.
            // A retry would now be a second import, so report that distinction to the user.
            var committed = false
            try {
                preferences.restore(plan.settings) { snapshot ->
                    devices.restore(plan.original, plan.devices, snapshot)
                    committed = true
                }
                if (plan.added > 0 || plan.updated.isNotEmpty()) onRestored(plan.updated)
                RestoreResult.Applied
            } catch (failure: Exception) {
                if (!committed) throw failure
                RestoreResult.RefreshFailed(failure)
            }
        }
    }
}
