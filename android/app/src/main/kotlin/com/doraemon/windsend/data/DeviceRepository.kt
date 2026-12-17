package com.doraemon.windsend.data

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.device.DeviceProfileStore
import com.doraemon.windsend.protocol.relay.RelayKdfCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption

sealed interface DeviceStoreState {
    data object Loading : DeviceStoreState

    sealed interface Settled : DeviceStoreState
    data object Failed : Settled
    data class Ready(val devices: List<DeviceProfile>) : Settled {
        fun findById(id: String): DeviceProfile? = devices.firstOrNull { it.id == id }
    }
}

internal sealed interface DeviceRestoreBase {
    data class Reviewed(val devices: List<DeviceProfile>) : DeviceRestoreBase
    data object ReplaceUnreadable : DeviceRestoreBase
}

// Only wait on a cold read. An empty Ready snapshot is authoritative, a failed read never is.
suspend fun StateFlow<DeviceStoreState>.awaitSettled(): DeviceStoreState.Settled =
    value as? DeviceStoreState.Settled ?: filterIsInstance<DeviceStoreState.Settled>().first()

class DeviceRepository(
    private val storageFile: File,
    private val diagnostics: DiagnosticRecorder,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : DeviceProfileStore {
    private val mutationMutex = Mutex()
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        prettyPrint = false
    }

    private val _state = MutableStateFlow<DeviceStoreState>(DeviceStoreState.Loading)
    val state: StateFlow<DeviceStoreState> = _state.asStateFlow()

    fun currentDevices(): List<DeviceProfile> = checkNotNull((_state.value as? DeviceStoreState.Ready)?.devices) {
        "Paired devices are unavailable"
    }

    override fun findById(deviceId: String): DeviceProfile? =
        (_state.value as? DeviceStoreState.Ready)?.findById(deviceId)

    suspend fun hydrate() {
        mutationMutex.withLock {
            if (_state.value !is DeviceStoreState.Ready) loadLocked()
        }
    }

    suspend fun upsert(profile: DeviceProfile): DeviceProfile {
        return mutationMutex.withLock {
            val base = ensureHydratedLocked()
            val index = base.indexOfFirst { it.id == profile.id }
            val updated = if (index >= 0) {
                base.toMutableList().apply { set(index, profile) }
            } else {
                base + profile
            }
            _state.value = DeviceStoreState.Ready(updated)
            persistToDisk(updated)
            profile
        }
    }

    override suspend fun updateById(
        deviceId: String,
        transform: (DeviceProfile) -> DeviceProfile?,
    ): DeviceProfile? {
        return mutationMutex.withLock {
            val base = ensureHydratedLocked()
            val index = base.indexOfFirst { it.id == deviceId }
            if (index < 0) return@withLock null
            val nextProfile = transform(base[index]) ?: return@withLock null
            if (nextProfile === base[index]) return@withLock nextProfile
            val updated = base.toMutableList().apply { set(index, nextProfile) }
            _state.value = DeviceStoreState.Ready(updated)
            persistToDisk(updated)
            nextProfile
        }
    }

    suspend fun saveRelayKdfCache(source: DeviceProfile, cache: RelayKdfCache) {
        updateById(source.id) { current ->
            // The relay settings or salt may have changed while this connection was in flight.
            val unchanged = current.relayServerAddress == source.relayServerAddress &&
                current.relaySecretKey != null && current.relaySecretKey == source.relaySecretKey &&
                current.relayKdfCache == source.relayKdfCache
            if (unchanged) current.withRelayKdfCache(cache) else current
        }
    }

    suspend fun reorder(orderedIds: List<String>): List<DeviceProfile> {
        return mutationMutex.withLock {
            val base = ensureHydratedLocked()
            if (base.size <= 1) return@withLock base
            val byId = base.associateBy { it.id }
            val reordered = ArrayList<DeviceProfile>(base.size)
            val seen = HashSet<String>(base.size)
            for (id in orderedIds) {
                val device = byId[id] ?: continue
                if (seen.add(id)) {
                    reordered.add(device)
                }
            }
            for (device in base) {
                if (seen.add(device.id)) {
                    reordered.add(device)
                }
            }
            if (reordered == base) return@withLock base
            _state.value = DeviceStoreState.Ready(reordered)
            persistToDisk(reordered)
            reordered
        }
    }

    suspend fun delete(deviceId: String): Boolean {
        return mutationMutex.withLock {
            val base = ensureHydratedLocked()
            val updated = base.filterNot { it.id == deviceId }
            if (updated.size == base.size) return@withLock false
            _state.value = DeviceStoreState.Ready(updated)
            persistToDisk(updated)
            true
        }
    }

    internal suspend fun restore(base: DeviceRestoreBase, devices: List<DeviceProfile>): List<DeviceProfile> {
        return mutationMutex.withLock {
            if (_state.value == DeviceStoreState.Loading) loadLocked()
            val nextDevices = when (base) {
                DeviceRestoreBase.ReplaceUnreadable -> {
                    // Only overwrite blindly when local storage is still unreadable; if a reload
                    // succeeded in the meantime, require the user to review the real device list.
                    if (_state.value !is DeviceStoreState.Failed) throw DevicesChanged()
                    devices
                }

                is DeviceRestoreBase.Reviewed -> {
                    val current = (_state.value as? DeviceStoreState.Ready)?.devices ?: throw DevicesChanged()
                    // Background relay KDF caching is ephemeral and must not invalidate a review.
                    if (current.map { it.withoutRuntimeCache() } != base.devices.map { it.withoutRuntimeCache() }) {
                        throw DevicesChanged()
                    }
                    carryForwardRelayCaches(current, devices)
                }
            }
            // Restore is explicit and low-frequency: finish durable disk commit before publishing.
            withContext(NonCancellable + ioDispatcher) {
                try {
                    writeToDiskOrThrow(nextDevices, sync = true)
                    _state.value = DeviceStoreState.Ready(nextDevices)
                    nextDevices
                } catch (err: Exception) {
                    recordSaveFailure(err)
                    throw err
                }
            }
        }
    }

    private suspend fun ensureHydratedLocked(): List<DeviceProfile> {
        if (_state.value == DeviceStoreState.Loading) loadLocked()
        // Saving over an unreadable file would silently erase all the other pairings.
        return currentDevices()
    }

    private suspend fun loadLocked() {
        _state.value = DeviceStoreState.Loading
        _state.value = try {
            val loaded = withContext(ioDispatcher) {
                if (Files.notExists(storageFile.toPath())) emptyList()
                else json.decodeFromString<List<DeviceProfile>>(storageFile.readText(StandardCharsets.UTF_8))
            }
            diagnostics.record(
                level = DiagnosticLevel.INFO,
                stage = DiagnosticStage.STORAGE,
                event = "devices.hydrated",
                fields = mapOf("count" to loaded.size.toString()),
            )
            DeviceStoreState.Ready(loaded)
        } catch (cancelled: CancellationException) {
            _state.value = DeviceStoreState.Failed
            throw cancelled
        } catch (err: Exception) {
            // Decoder messages can include JSON fragments containing pairing secrets.
            diagnostics.record(
                level = DiagnosticLevel.ERROR,
                stage = DiagnosticStage.STORAGE,
                event = "devices.load.failed",
                errorKind = DiagnosticErrorKind.IO_SOURCE,
                fields = mapOf("errorType" to err::class.java.simpleName),
            )
            DeviceStoreState.Failed
        }
    }

    private suspend fun persistToDisk(devices: List<DeviceProfile>) = withContext(NonCancellable + ioDispatcher) {
        runCatching {
            writeToDiskOrThrow(devices, sync = false)
        }.onFailure(::recordSaveFailure)
    }

    private fun writeToDiskOrThrow(devices: List<DeviceProfile>, sync: Boolean) {
        storageFile.parentFile?.mkdirs()
        val tmpFile = File(storageFile.parentFile, "${storageFile.name}.tmp")
        val serialized = json.encodeToString(devices)
        try {
            tmpFile.outputStream().use { out ->
                out.write(serialized.toByteArray(StandardCharsets.UTF_8))
                if (sync) out.fd.sync()
            }
            runCatching {
                Files.move(
                    tmpFile.toPath(),
                    storageFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            }.recoverCatching {
                Files.move(
                    tmpFile.toPath(),
                    storageFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }.getOrThrow()
        } finally {
            if (tmpFile.isFile) tmpFile.delete()
        }
    }

    private fun recordSaveFailure(err: Throwable) {
        diagnostics.record(
            level = DiagnosticLevel.ERROR,
            stage = DiagnosticStage.STORAGE,
            event = "devices.save.failed",
            errorKind = DiagnosticErrorKind.IO_SOURCE,
            fields = mapOf(
                "errorType" to err::class.java.simpleName,
                "error" to (err.message ?: err::class.java.simpleName),
            ),
        )
    }

    private fun DeviceProfile.withoutRuntimeCache(): DeviceProfile =
        copy(relayKdfSaltB64 = null, relayKdfSecretB64 = null)

    private fun carryForwardRelayCaches(
        current: List<DeviceProfile>,
        candidates: List<DeviceProfile>,
    ): List<DeviceProfile> {
        val currentById = current.associateBy { it.id }
        return candidates.map { candidate ->
            val existing = currentById[candidate.id]
            val cache = existing?.relayKdfCache
            // Always prefer the freshest runtime KDF cache when relay credentials still match.
            if (cache != null &&
                existing.relayServerAddress == candidate.relayServerAddress &&
                existing.relaySecretKey == candidate.relaySecretKey
            ) {
                candidate.withRelayKdfCache(cache)
            } else {
                candidate
            }
        }
    }
}

internal class DevicesChanged : Exception()
