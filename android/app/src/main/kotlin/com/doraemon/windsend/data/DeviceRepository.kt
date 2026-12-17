package com.doraemon.windsend.data

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.device.DeviceProfileStore
import com.doraemon.windsend.protocol.relay.RelayKdfCache
import com.doraemon.windsend.runtime.PortableSettings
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
import java.io.File

sealed interface DeviceStoreState {
    data object Loading : DeviceStoreState

    sealed interface Settled : DeviceStoreState
    data object Failed : Settled
    data class Ready(val devices: List<DeviceProfile>) : Settled {
        fun findById(id: String): DeviceProfile? = devices.firstOrNull { it.id == id }
    }
}

// Only wait on a cold read. An empty Ready snapshot is authoritative, a failed read never is.
suspend fun StateFlow<DeviceStoreState>.awaitSettled(): DeviceStoreState.Settled =
    value as? DeviceStoreState.Settled ?: filterIsInstance<DeviceStoreState.Settled>().first()

class DeviceRepository internal constructor(
    private val configuration: ConfigurationFile,
    private val diagnostics: DiagnosticRecorder,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : DeviceProfileStore {
    constructor(storageFile: File, diagnostics: DiagnosticRecorder, ioDispatcher: CoroutineDispatcher = Dispatchers.IO) :
        this(ConfigurationFile(storageFile), diagnostics, ioDispatcher)

    private val mutationMutex = Mutex()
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
            commitLocked(updated)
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
            commitLocked(updated)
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
            commitLocked(reordered)
            reordered
        }
    }

    suspend fun delete(deviceId: String): Boolean {
        return mutationMutex.withLock {
            val base = ensureHydratedLocked()
            val updated = base.filterNot { it.id == deviceId }
            if (updated.size == base.size) return@withLock false
            commitLocked(updated)
            true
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
                configuration.read().devices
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

    internal suspend fun restore(
        expected: List<DeviceProfile>,
        devices: List<DeviceProfile>,
        settings: PortableSettings?,
    ) {
        mutationMutex.withLock {
            // Never apply overwrite decisions to a different list from the one the user reviewed.
            if (ensureHydratedLocked() != expected) throw DevicesChanged()
            commitLocked(devices, settings)
        }
    }

    private suspend fun commitLocked(devices: List<DeviceProfile>, settings: PortableSettings? = null) {
        withContext(NonCancellable + ioDispatcher) {
            try {
                configuration.update { it.copy(devices = devices, settings = settings ?: it.settings) }
                _state.value = DeviceStoreState.Ready(devices)
            } catch (err: Exception) {
                diagnostics.record(
                    level = DiagnosticLevel.ERROR,
                    stage = DiagnosticStage.STORAGE,
                    event = "devices.save.failed",
                    errorKind = DiagnosticErrorKind.IO_SOURCE,
                    fields = mapOf("errorType" to err::class.java.simpleName),
                )
                throw err
            }
        }
    }
}

internal class DevicesChanged : Exception()
